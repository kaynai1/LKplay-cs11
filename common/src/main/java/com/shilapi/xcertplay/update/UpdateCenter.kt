package com.shilapi.xcertplay.update

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.shilapi.xcertplay.compat.WorkerThreads
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Process-wide state of the in-app update so the home page can be rebuilt (page switch, rotation,
 * returning from CarPlay) without losing a check or a download that is in flight.
 *
 * Every blocking step runs on a [WorkerThreads] thread; state changes are delivered to listeners on
 * the main thread.
 */
object UpdateCenter {
    private const val TAG = "DiPlay-Update"

    sealed class State {
        object Idle : State()
        object Checking : State()
        object UpToDate : State()
        data class Available(val release: UpdateRelease) : State()
        data class Downloading(val release: UpdateRelease, val percent: Int, val route: String) : State()
        data class Ready(val release: UpdateRelease, val file: File) : State()
        data class Failed(val message: String, val release: UpdateRelease? = null) : State()
    }

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<(State) -> Unit>()

    @Volatile
    var state: State = State.Idle
        private set

    fun addListener(listener: (State) -> Unit) {
        listeners.add(listener)
        listener(state)
    }

    fun removeListener(listener: (State) -> Unit) {
        listeners.remove(listener)
    }

    private fun publish(next: State) {
        state = next
        main.post { for (listener in listeners) listener(next) }
    }

    /** True while work is running, so taps do nothing rather than start a second one. */
    val busy: Boolean
        get() = state is State.Checking || state is State.Downloading

    /** Checks GitHub for a release newer than [currentVersionCode]. */
    fun check(context: Context, currentVersionCode: Int, currentVersionName: String) {
        if (busy) return
        val app = context.applicationContext
        publish(State.Checking)
        WorkerThreads.start("diplay-update-check") {
            val release = try {
                AppUpdateClient(app).latestRelease()
            } catch (error: Throwable) {
                Log.w(TAG, "update check failed", error)
                null
            }
            publish(
                when {
                    release == null -> State.Failed("检查更新失败，请检查网络后重试")
                    UpdatePlanner.isNewer(currentVersionCode, currentVersionName, release) ->
                        State.Available(release)
                    else -> State.UpToDate
                },
            )
        }
    }

    /**
     * Probes all routes for [release], keeps the fastest, and downloads the APK. The file is kept
     * in the app's external files directory so the package installer can read it.
     */
    fun download(context: Context, release: UpdateRelease) {
        if (busy) return
        val app = context.applicationContext
        publish(State.Downloading(release, 0, "检测线路…"))
        WorkerThreads.start("diplay-update-download") {
            try {
                val client = AppUpdateClient(app)
                val routes = UpdatePlanner.routesFor(release)
                val probed = client.probeRoutes(routes)
                val ordered = UpdatePlanner.orderRoutes(routes, probed)
                if (probed.isEmpty()) Log.i(TAG, "no route answered the probe; trying all as fallbacks")
                val destination = File(client.downloadDir(), "LKplay-CS11-update.apk")
                var lastPercent = -2
                val used = client.download(release, ordered, destination) { percent ->
                    if (percent != lastPercent) {
                        lastPercent = percent
                        publish(State.Downloading(release, percent.coerceAtLeast(0), "下载中"))
                    }
                }
                if (used != null) {
                    Log.i(TAG, "update downloaded via ${used.label} size=${destination.length()}")
                    publish(State.Ready(release, destination))
                } else {
                    publish(State.Failed("下载失败，请检查网络后重试", release))
                }
            } catch (error: Throwable) {
                Log.w(TAG, "update download failed", error)
                publish(State.Failed("下载失败：${error.message ?: error.javaClass.simpleName}", release))
            }
        }
    }

    /** Clears a finished state (after install was launched) back to the last useful state. */
    fun reset() {
        if (busy) return
        publish(State.Idle)
    }
}
