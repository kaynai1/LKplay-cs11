package com.shilapi.xcertplay

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.IBinder
import android.util.Log
import com.shilapi.xcertplay.compat.WorkerThreads
import com.shilapi.xcertplay.media.CarPlayNowPlaying
import com.shilapi.xcertplay.media.VendorClusterBridge
import dalvik.system.DexClassLoader
import java.io.File
import java.lang.reflect.Constructor
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * CS11: registers CarPlay as a music source of the head unit's own media centre (XSFMediaCenter), so the
 * car's music UI shows the iPhone's title / artist / album / cover and the wheel's media keys reach CarPlay.
 *
 * Port of the reference (EasyPlay) `LegacyEcarxMediaCenter` legacy path, which is the one that applies to
 * API 19 (`usesGkuiSdk()` is false there; the E03 / Android 10 "modern" SDK path is deliberately not
 * ported). The plumbing is the same as EasyPlay's `ReflectiveBackend`:
 *
 *  - `com.ecarx.sdk.mediacenter.MediaCenterAPI` comes from the boot classpath or from
 *    `/system/framework/ecarx.openapi.impl.jar` (loaded with a `DexClassLoader`);
 *  - `createMediaCenterAPI(bindingContext)` takes a wrapped `Context` whose `bindService` keeps the binder
 *    that `connect(callbacks)` obtains for `ecarx.xsf.MEDIA_CENTER_SERVICE` / `ecarx.xsf.mediacenter`;
 *  - our `IMusicClient` and `IMusicPlaybackInfo` implementations are dynamic proxies, because the AIDL
 *    interfaces live in the vendor's classloader rather than on our classpath;
 *  - the service calls are `registerMusic(client)`, `requestPlay(token)`,
 *    `updateCurrentSourceType(token, 6)`, `updateMusicPlaybackState(token, PlaybackInfoWrapper(info))`,
 *    `updateCurrentProgress(token, positionMs)` and `unregister(token)`.
 *
 * Everything reflective is defensive: when the vendor classes are absent (an emulator) or a call fails,
 * one line is logged and the feature stays off; CarPlay itself is never affected.
 */
internal object VendorMediaCenter {
    private const val TAG = "DiPlay-MediaCenter"
    private const val ACTION = "ecarx.xsf.MEDIA_CENTER_SERVICE"
    private const val SERVICE_PACKAGE = "ecarx.xsf.mediacenter"
    private const val SDK_CLASS = "com.ecarx.sdk.mediacenter.MediaCenterAPI"
    private const val SDK_JAR = "/system/framework/ecarx.openapi.impl.jar"
    private const val CLIENT = "com.ecarx.sdk.mediacenter.IMusicClient"
    private const val INFO = "com.ecarx.sdk.mediacenter.IMusicPlaybackInfo"
    private const val CALLBACKS = "com.ecarx.sdk.openapi.ECarXApiClient\$ConnectionCallbacks"
    private const val SERVICE = "ecarx.xsf.mediacenter.IMediaCenterSvc"
    private const val SERVICE_STUB = "ecarx.xsf.mediacenter.IMediaCenterSvc\$Stub"
    private const val TOKEN = "ecarx.xsf.mediacenter.IMediaCenterClientToken"
    private const val WIRE_INFO = "ecarx.xsf.mediacenter.IMusicPlaybackInfo"
    private const val WIRE_WRAPPER = "com.ecarx.sdk.mediacenter.PlaybackInfoWrapper"

    /** The media-centre source type the reference announces and selects for online music. */
    private const val SOURCE_ONLINE = 6

    private const val MEDIA_ACTION_NEXT = 87
    private const val MEDIA_ACTION_PREVIOUS = 88
    private const val MEDIA_ACTION_PLAY = 126
    private const val MEDIA_ACTION_PAUSE = 127

    /** How long a failed bind is left alone before another publish tries again. */
    private const val RETRY_AFTER_MILLIS = 10_000L

    data class Snapshot(
        val title: String?,
        val artist: String?,
        val album: String?,
        val playing: Boolean,
        val durationMs: Long?,
        val positionMs: Long?,
        val artworkUri: Uri?,
    ) {
        /** Same fields as the reference's `Snapshot.sameMedia`: position is sent separately. */
        fun sameMedia(other: Snapshot): Boolean =
            title == other.title && artist == other.artist && album == other.album &&
                playing == other.playing && durationMs == other.durationMs &&
                artworkUri == other.artworkUri
    }

    private fun hasMedia(snapshot: Snapshot): Boolean =
        snapshot.playing || !snapshot.title.isNullOrBlank() || !snapshot.artist.isNullOrBlank() ||
            !snapshot.album.isNullOrBlank()

    @Volatile
    private var worker: ExecutorService? = null
    @Volatile
    private var latest: Snapshot? = null
    @Volatile
    private var unsupported = false

    // Everything below is read and written on the worker thread only.
    private var appContext: Context? = null
    private var loader: ClassLoader? = null
    private var apiClass: Class<*>? = null
    private var api: Any? = null
    private var clientType: Class<*>? = null
    private var infoType: Class<*>? = null
    private var serviceType: Class<*>? = null
    private var tokenType: Class<*>? = null
    private var wireInfoType: Class<*>? = null
    private var wireInfoConstructor: Constructor<*>? = null
    private var bindingContext: OwnedBindingContext? = null
    private var clientProxy: Any? = null
    private var service: Any? = null
    private var token: Any? = null
    private var sourceClaimed = false
    private var lastPublished: Snapshot? = null
    private var currentInfo: Any? = null
    private var launchIntent: PendingIntent? = null
    private var connectRequestedAt = 0L
    private var failureLogged = false

    /** A CarPlay Now Playing update arrived; publish it (and register the source if needed). */
    fun publish(context: Context, now: CarPlayNowPlaying) {
        val app = context.applicationContext ?: context
        appContext = app
        val snapshot = Snapshot(
            title = now.title,
            artist = now.artist,
            album = now.album,
            playing = now.playing,
            durationMs = now.durationMillis,
            positionMs = now.elapsedMillis,
            artworkUri = VendorClusterBridge.mediaCenterArtworkUri(now),
        )
        latest = snapshot
        if (unsupported) return
        val executor = workerExecutor() ?: return
        executor.execute { runCatching { flush() }.onFailure { fail("publish", it) } }
    }

    /** The CarPlay session ended: drop the registration (the car falls back to its own source). */
    fun close() {
        latest = null
        if (unsupported) return
        val executor = workerExecutor() ?: return
        executor.execute {
            runCatching { if (token != null || sourceClaimed) unregister() }.onFailure { fail("unregister", it) }
            resetRegistration()
        }
    }

    private fun workerExecutor(): ExecutorService? {
        worker?.let { return it }
        synchronized(this) {
            worker?.let { return it }
            val executor = Executors.newSingleThreadExecutor { task ->
                WorkerThreads.create(task, "diplay-mediacenter").apply { isDaemon = true }
            }
            worker = executor
            return executor
        }
    }

    private fun fail(stage: String, error: Throwable) {
        if (failureLogged) return
        failureLogged = true
        Log.w(TAG, "media centre $stage failed ${error.javaClass.simpleName}: ${error.message}", error)
    }

    private fun resetRegistration() {
        token = null
        service = null
        sourceClaimed = false
        lastPublished = null
        currentInfo = null
    }

    // ---- worker-thread flow -------------------------------------------------------------------

    private fun flush() {
        val snap = latest ?: return
        val context = appContext ?: return
        if (!setup(context)) return
        if (token == null) {
            if (!connectIfNeeded(context)) return
            if (!register()) return
        }
        val tok = token ?: return
        val svc = service ?: resolveService() ?: return
        if (!sourceClaimed) {
            if (!hasMedia(snap)) return
            val requested = call(serviceType!!, svc, "requestPlay", arrayOf(tokenType!!), tok) == true
            if (!requested) {
                Log.i(TAG, "media centre requestPlay rejected title=${snap.title}")
                return
            }
            call(serviceType!!, svc, "updateCurrentSourceType", arrayOf(tokenType!!, java.lang.Integer.TYPE), tok, SOURCE_ONLINE)
            sourceClaimed = true
            Log.i(TAG, "media centre source claimed")
        }
        val last = lastPublished
        if (last != null && last.sameMedia(snap)) {
            snap.positionMs?.let { position ->
                call(serviceType!!, svc, "updateCurrentProgress", arrayOf(tokenType!!, java.lang.Long.TYPE), tok, position)
            }
            return
        }
        val accepted = pushMetadata(snap)
        if (accepted) {
            lastPublished = snap
            Log.i(
                TAG,
                "media centre metadata accepted title=${snap.title} artist=${snap.artist} playing=${snap.playing} " +
                    "artwork=${snap.artworkUri != null}",
            )
        } else {
            Log.i(TAG, "media centre metadata rejected title=${snap.title}")
        }
    }

    private fun setup(context: Context): Boolean {
        if (apiClass != null) return true
        return try {
            setupReflective(context)
        } catch (error: Throwable) {
            unsupported = true
            fail("setup", error)
            false
        }
    }

    private fun setupReflective(context: Context): Boolean {
        val cls = loadApiClass(context) ?: return false
        val classLoader = cls.classLoader ?: context.classLoader
        loader = classLoader
        clientType = Class.forName(CLIENT, true, classLoader)
        infoType = Class.forName(INFO, true, classLoader)
        val callbackType = Class.forName(CALLBACKS, true, classLoader)
        serviceType = Class.forName(SERVICE, true, classLoader)
        tokenType = Class.forName(TOKEN, true, classLoader)
        wireInfoType = Class.forName(WIRE_INFO, true, classLoader)
        wireInfoConstructor = Class.forName(WIRE_WRAPPER, true, classLoader).getConstructor(infoType)
        val owned = OwnedBindingContext(context)
        bindingContext = owned
        launchIntent = runCatching {
            context.packageManager.getLaunchIntentForPackage(context.packageName)
                ?.let { PendingIntent.getActivity(context, 0, it, 0) }
        }.getOrNull()
        clientProxy = Proxy.newProxyInstance(classLoader, arrayOf(clientType), clientHandler)
        api = cls.getMethod("createMediaCenterAPI", Context::class.java).invoke(null, owned)
        apiClass = cls
        val callback = connectionCallbacks(callbackType, classLoader)
        cls.getMethod("connect", callbackType).invoke(api, callback)
        connectRequestedAt = android.os.SystemClock.elapsedRealtime()
        Log.i(TAG, "media centre api connected requested api=${cls.name} loader=${classLoader.javaClass.simpleName}")
        return true
    }

    /** The `ECarXApiClient.ConnectionCallbacks` proxy: its two callbacks just change our state. */
    private fun connectionCallbacks(callbackType: Class<*>, classLoader: ClassLoader): Any =
        Proxy.newProxyInstance(
            classLoader,
            arrayOf(callbackType),
            InvocationHandler { proxy, method, _ ->
                when (method.name) {
                    "onConnected" -> {
                        connectionChanged(true)
                        defaultValue(method.returnType)
                    }
                    "onConnectionSuspended", "onConnectionFailed" -> {
                        connectionChanged(false)
                        defaultValue(method.returnType)
                    }
                    "toString" -> "DiPlayEcarxCallbacks"
                    "equals" -> proxy === null
                    "hashCode" -> System.identityHashCode(proxy)
                    else -> defaultValue(method.returnType)
                }
            },
        )

    /**
     * The vendor SDK class: on the boot classpath when the ROM put it there, otherwise from
     * `/system/framework/ecarx.openapi.impl.jar` (the reference's `loadApi`), or null when unavailable.
     */
    private fun loadApiClass(context: Context): Class<*>? {
        return try {
            Class.forName(SDK_CLASS)
        } catch (missing: Throwable) {
            val jar = File(SDK_JAR)
            if (!jar.isFile || !jar.canRead()) {
                if (!unsupported) {
                    unsupported = true
                    Log.i(TAG, "media centre SDK unavailable: $SDK_CLASS and $SDK_JAR are both missing")
                }
                null
            } else {
                try {
                    val dex = DexClassLoader(
                        jar.path,
                        context.getDir("ecarx-media-sdk", Context.MODE_PRIVATE).absolutePath,
                        null,
                        context.classLoader,
                    )
                    Class.forName(SDK_CLASS, true, dex)
                } catch (error: Throwable) {
                    unsupported = true
                    Log.w(TAG, "media centre SDK load failed from $SDK_JAR", error)
                    null
                }
            }
        }
    }

    /** Invokes `connect` again after the binder never arrived, with a cooldown. */
    private fun connectIfNeeded(context: Context): Boolean {
        if (bindingContext?.binder != null) return true
        val now = android.os.SystemClock.elapsedRealtime()
        if (connectRequestedAt != 0L && now - connectRequestedAt < RETRY_AFTER_MILLIS) return false
        val cls = apiClass ?: return false
        val classLoader = loader ?: return false
        val callbackType = Class.forName(CALLBACKS, true, classLoader)
        val callback = connectionCallbacks(callbackType, classLoader)
        connectRequestedAt = now
        cls.getMethod("connect", callbackType).invoke(api, callback)
        return false
    }

    /** Runs on the vendor's callback thread; hands the work back to the worker. */
    private fun connectionChanged(connected: Boolean) {
        Log.i(TAG, "media centre connection changed connected=$connected")
        if (!connected) {
            token = null
            service = null
            sourceClaimed = false
            return
        }
        val executor = worker ?: return
        executor.execute { runCatching { flush() }.onFailure { fail("connected", it) } }
    }

    private fun register(): Boolean {
        val svc = resolveService() ?: return false
        val cls = apiClass ?: return false
        val result = cls.getMethod("registerMusic", clientType!!).invoke(api, clientProxy)
        if (result == null) {
            Log.i(TAG, "media centre registerMusic returned no token")
            return false
        }
        token = result
        service = svc
        sourceClaimed = false
        lastPublished = null
        Log.i(TAG, "media centre registered source package=${appContext?.packageName}")
        return true
    }

    private fun resolveService(): Any? {
        val binder = bindingContext?.binder ?: return null
        if (!binder.isBinderAlive) return null
        val stub = Class.forName(SERVICE_STUB, true, loader)
        val iface = stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder) ?: return null
        return iface
    }

    private fun unregister() {
        val tok = token ?: return
        val svc = service ?: return
        val result = call(serviceType!!, svc, "unregister", arrayOf(tokenType!!), tok)
        Log.i(TAG, "media centre unregistered accepted=${result == true}")
    }

    private fun pushMetadata(snap: Snapshot): Boolean {
        val type = infoType ?: return false
        val classLoader = loader ?: return false
        val handler = InvocationHandler { proxy, method, args ->
            try {
                when (method.name) {
                    "toString" -> "DiPlayMediaInfo"
                    "equals" -> proxy === (args?.getOrNull(0))
                    "hashCode" -> System.identityHashCode(proxy)
                    else -> infoValue(method, snap)
                }
            } catch (error: Throwable) {
                // A throw here would cross into the vendor's binder thread and can take the process down.
                fail("info.${method.name}", error)
                defaultValue(method.returnType)
            }
        }
        val info = Proxy.newProxyInstance(classLoader, arrayOf(type), handler)
        currentInfo = info
        try {
            val wire = wireInfoConstructor!!.newInstance(info)
            val result = call(
                serviceType!!,
                service!!,
                "updateMusicPlaybackState",
                arrayOf(tokenType!!, wireInfoType!!),
                token,
                wire,
            )
            val accepted = result == true
            if (accepted && snap.positionMs != null) {
                call(
                    serviceType!!,
                    service!!,
                    "updateCurrentProgress",
                    arrayOf(tokenType!!, java.lang.Long.TYPE),
                    token,
                    snap.positionMs,
                )
            }
            return accepted
        } finally {
            currentInfo = null
        }
    }

    private val clientHandler = InvocationHandler { proxy, method, args ->
        try {
            when (method.name) {
                "toString" -> "DiPlayEcarxMediaProxy"
                "equals" -> proxy === (args?.getOrNull(0))
                "hashCode" -> System.identityHashCode(proxy)
                else -> clientValue(method)
            }
        } catch (error: Throwable) {
            fail("client.${method.name}", error)
            if (method.returnType == Void.TYPE) null else defaultValue(method.returnType)
        }
    }

    private fun clientValue(method: Method): Any? {
        val result: Any? = when (method.name) {
            "getCurrentSourceType" -> SOURCE_ONLINE
            "getMediaSourceTypeList" -> intArrayOf(SOURCE_ONLINE)
            "getCurrentProgress" -> latest?.positionMs ?: 0L
            "getMusicPlaybackInfo" -> currentInfo
            "getPlaylist" -> emptyList<Any>()
            "onPlay" -> mediaAction(MEDIA_ACTION_PLAY)
            "onPause" -> mediaAction(MEDIA_ACTION_PAUSE)
            "onNext" -> mediaAction(MEDIA_ACTION_NEXT)
            "onPrevious" -> mediaAction(MEDIA_ACTION_PREVIOUS)
            else -> defaultValue(method.returnType)
        }
        return if (method.returnType == Void.TYPE) null else result
    }

    private fun mediaAction(action: Int): Boolean =
        runCatching { CarPlayMediaKeys.onCarMediaCenterAction(action) }.getOrDefault(false)

    private fun infoValue(method: Method, snap: Snapshot): Any? = when (method.name) {
        "getTitle" -> snap.title ?: ""
        "getArtist" -> snap.artist ?: ""
        "getAlbum" -> snap.album ?: ""
        "getPlaybackStatus" -> if (snap.playing) 1 else 0
        "getDuration" -> snap.durationMs ?: 0L
        "getArtwork" -> snap.artworkUri
        "getSourceType" -> SOURCE_ONLINE
        "getPlayingItemPositionInQueue" -> -1
        "getLaunchIntent" -> launchIntent
        else -> defaultValue(method.returnType)
    }

    private fun call(owner: Class<*>, target: Any, name: String, types: Array<Class<*>>, vararg args: Any?): Any? {
        val method = owner.getMethod(name, *types)
        return method.invoke(target, *args)
    }

    private fun defaultValue(type: Class<*>): Any? = when (type) {
        java.lang.Boolean.TYPE -> false
        java.lang.Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        java.lang.Short.TYPE -> 0.toShort()
        java.lang.Byte.TYPE -> 0.toByte()
        java.lang.Character.TYPE -> '\u0000'
        java.lang.Float.TYPE -> 0f
        java.lang.Double.TYPE -> 0.0
        else -> null
    }

    /**
     * The reference's `OwnedBindingContext`: the SDK binds through this wrapper, and the wrapper keeps
     * the `IBinder` the service handed over so the `IMediaCenterSvc` stub can be resolved from it.
     */
    private class OwnedBindingContext(base: Context) : ContextWrapper(base) {
        @Volatile
        var binder: IBinder? = null
        private val connections = HashMap<ServiceConnection, ServiceConnection>()
        private var closed = false

        override fun bindService(intent: Intent, conn: ServiceConnection, flags: Int): Boolean {
            if (closed) return false
            val wrapper = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    binder = service
                    conn.onServiceConnected(name, service)
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    conn.onServiceDisconnected(name)
                }
            }
            val bound = super.bindService(intent, wrapper, flags)
            if (bound) connections[conn] = wrapper
            return bound
        }

        override fun unbindService(conn: ServiceConnection) {
            val wrapper = connections.remove(conn)
            if (wrapper != null) runCatching { super.unbindService(wrapper) }
        }

        fun close() {
            closed = true
            connections.values.toList().forEach { runCatching { super.unbindService(it) } }
            connections.clear()
            binder = null
        }
    }
}
