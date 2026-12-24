package com.shilapi.xcertplay.update

import android.content.Context
import android.util.Log
import com.shilapi.xcertplay.compat.WorkerThreads
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory

/**
 * Network and storage half of the in-app update: fetch the latest release description, probe the
 * download routes in parallel and keep the fastest, then stream the APK to the app's external files
 * directory and verify it.
 *
 * CS11 / API 19 notes:
 * - The head unit's own CA store predates the roots GitHub, Let's Encrypt and the mirrors use today
 *   (Android 4.4 has none of ISRG Root X1 / Sectigo R46 / GlobalSign R6), so HTTPS is done through
 *   the Conscrypt provider bundled in the APK with a modern trust store shipped as
 *   `assets/update-ca.pem`. Without it every handshake fails on the car with a certificate error.
 * - All blocking calls here run on worker threads created through [WorkerThreads] (the ROM loses
 *   the main thread group after start-up).
 */
class AppUpdateClient(private val context: Context) {

    /** Downloads land here; the package installer reads the file after the user taps "安装". */
    fun downloadDir(): File {
        val dir = context.getExternalFilesDir("updates") ?: File(context.filesDir, "updates")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    /** GET the latest release. API first, then the `latest.json` mirrors. Null when all fail. */
    fun latestRelease(): UpdateRelease? {
        val fromApi = httpGetString(UpdatePlanner.API_LATEST, mapOf("Accept" to "application/vnd.github+json"), 8_000)
        if (fromApi != null) {
            UpdatePlanner.parseApiRelease(fromApi)?.let { return it }
            Log.w(TAG, "latest release API answer was not usable")
        }
        for (url in UpdatePlanner.LATEST_JSON_URLS) {
            val text = httpGetString(url, emptyMap(), 8_000) ?: continue
            UpdatePlanner.parseLatestJson(text)?.let { return it }
        }
        return null
    }

    /**
     * Probes every route in parallel with a small ranged GET and returns route id -> milliseconds
     * until the first byte. Routes that fail or time out are simply absent from the map.
     */
    fun probeRoutes(routes: List<DownloadRoute>, timeoutMs: Int = 6_000): Map<String, Long> {
        if (routes.isEmpty()) return emptyMap()
        val latch = CountDownLatch(routes.size)
        val results = java.util.Collections.synchronizedMap(HashMap<String, Long>())
        for (route in routes) {
            WorkerThreads.startDaemon("diplay-update-probe") {
                try {
                    val elapsed = probeOne(route, timeoutMs)
                    if (elapsed != null) results[route.id] = elapsed
                } catch (error: Throwable) {
                    Log.w(TAG, "probe failed route=${route.id}: ${error.message}")
                } finally {
                    latch.countDown()
                }
            }
        }
        latch.await(routes.size * (timeoutMs / 1000 + 2).toLong(), TimeUnit.SECONDS)
        return HashMap(results)
    }

    private fun probeOne(route: DownloadRoute, timeoutMs: Int): Long? {
        val started = System.nanoTime()
        val conn = open(route.url, route.headers + mapOf("Range" to "bytes=0-2047"), timeoutMs) ?: return null
        try {
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                Log.i(TAG, "probe http=$code route=${route.id}")
                return null
            }
            val input = conn.inputStream ?: return null
            val buffer = ByteArray(2048)
            val read = input.read(buffer)
            if (read <= 0) return null
            return (System.nanoTime() - started) / 1_000_000L
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    /**
     * Downloads the APK through the first route in [orderedRoutes] that delivers the whole file.
     * [onProgress] gets 0..100 (or -1 when the size is unknown). Returns the route that succeeded.
     */
    fun download(
        release: UpdateRelease,
        orderedRoutes: List<DownloadRoute>,
        destination: File,
        onProgress: (Int) -> Unit,
    ): DownloadRoute? {
        val partial = File(destination.absolutePath + ".part")
        for (route in orderedRoutes) {
            try {
                if (downloadVia(route, release, partial, onProgress)) {
                    if (destination.exists()) destination.delete()
                    if (!partial.renameTo(destination)) {
                        partial.copyTo(destination, overwrite = true)
                        partial.delete()
                    }
                    return route
                }
            } catch (error: Throwable) {
                Log.w(TAG, "download failed route=${route.id}: ${error.message}")
            } finally {
                if (partial.exists()) partial.delete()
            }
            onProgress(0)
        }
        return null
    }

    private fun downloadVia(
        route: DownloadRoute,
        release: UpdateRelease,
        target: File,
        onProgress: (Int) -> Unit,
    ): Boolean {
        val conn = open(route.url, route.headers, 10_000, readTimeoutMs = 20_000) ?: return false
        try {
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                Log.i(TAG, "download http=$code route=${route.id}")
                return false
            }
            val total: Long = when {
                conn.contentLength > 0 -> conn.contentLength.toLong()
                release.sizeBytes > 0L -> release.sizeBytes
                else -> -1L
            }
            conn.inputStream.use { input ->
                FileOutputStream(target).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var written = 0L
                    var lastPercent = -1
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        written += read
                        val percent = if (total > 0L) ((written * 100L) / total).toInt().coerceIn(0, 100) else -1
                        if (percent != lastPercent) {
                            lastPercent = percent
                            onProgress(percent)
                        }
                    }
                    output.flush()
                    if (release.sizeBytes > 0L && written != release.sizeBytes) {
                        Log.w(TAG, "download size mismatch route=${route.id} got=$written expected=${release.sizeBytes}")
                        return false
                    }
                }
            }
            if (release.sha256 != null) {
                val actual = sha256Of(target)
                if (!actual.equals(release.sha256, ignoreCase = true)) {
                    Log.w(TAG, "download sha256 mismatch route=${route.id} got=$actual")
                    return false
                }
            }
            return true
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private fun httpGetString(url: String, headers: Map<String, String>, timeoutMs: Int): String? {
        val conn = open(url, headers, timeoutMs) ?: return null
        return try {
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                Log.i(TAG, "http=$code $url")
                return null
            }
            conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } catch (error: Throwable) {
            Log.w(TAG, "GET $url failed: ${error.message}")
            null
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private fun open(
        url: String,
        headers: Map<String, String>,
        connectTimeoutMs: Int,
        readTimeoutMs: Int = connectTimeoutMs,
    ): HttpURLConnection? {
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.instanceFollowRedirects = true
            conn.useCaches = false
            conn.setRequestProperty("User-Agent", USER_AGENT)
            for ((name, value) in headers) conn.setRequestProperty(name, value)
            if (conn is HttpsURLConnection) {
                val factory = socketFactory()
                if (factory != null) conn.sslSocketFactory = factory
                conn.hostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
            }
            conn
        } catch (error: Throwable) {
            Log.w(TAG, "cannot open $url: ${error.message}")
            null
        }
    }

    /**
     * TLS for API 19: Conscrypt (in the APK) + the CA bundle in assets. Built once; null only when
     * neither the bundle nor Conscrypt is usable, in which case the platform default is kept.
     */
    private val factoryLock = Any()
    @Volatile private var cachedFactory: SSLSocketFactory? = null
    @Volatile private var factoryBuilt = false

    private fun socketFactory(): SSLSocketFactory? {
        if (factoryBuilt) return cachedFactory
        synchronized(factoryLock) {
            if (!factoryBuilt) {
                cachedFactory = runCatching { buildSocketFactory() }
                    .onFailure { Log.w(TAG, "bundled TLS setup failed; platform default kept", it) }
                    .getOrNull()
                factoryBuilt = true
            }
        }
        return cachedFactory
    }

    private fun buildSocketFactory(): SSLSocketFactory {
        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null) }
        val factory = CertificateFactory.getInstance("X.509")
        var count = 0
        // API 19's CertificateFactory.generateCertificates() does not read a PEM bundle (it came back
        // empty on the emulator), so split the PEM blocks and decode each DER certificate ourselves.
        val pem = context.assets.open(CA_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
        val begin = "-----BEGIN CERTIFICATE-----"
        val end = "-----END CERTIFICATE-----"
        var index = 0
        while (true) {
            val start = pem.indexOf(begin, index)
            if (start < 0) break
            val stop = pem.indexOf(end, start)
            if (stop < 0) break
            val body = pem.substring(start + begin.length, stop).replace(Regex("\\s+"), "")
            val cert = runCatching {
                val der = android.util.Base64.decode(body, android.util.Base64.DEFAULT)
                factory.generateCertificate(java.io.ByteArrayInputStream(der))
            }.getOrNull()
            if (cert is X509Certificate) {
                keyStore.setCertificateEntry("ca-$count", cert)
                count++
            }
            index = stop + end.length
        }
        if (count == 0) throw IllegalStateException("no CA certificates in $CA_ASSET")
        val trustFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        trustFactory.init(keyStore)
        val provider = runCatching {
            Class.forName("org.conscrypt.Conscrypt").getMethod("newProvider").invoke(null) as java.security.Provider
        }.getOrNull()
        val sslContext = if (provider != null) SSLContext.getInstance("TLS", provider) else SSLContext.getInstance("TLS")
        sslContext.init(null, trustFactory.trustManagers, SecureRandom())
        Log.i(TAG, "update TLS ready: cas=$count conscrypt=${provider != null}")
        return sslContext.socketFactory
    }

    private fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        val sum = digest.digest()
        val out = StringBuilder(sum.size * 2)
        for (b in sum) {
            val v = b.toInt() and 0xff
            out.append("0123456789abcdef"[v ushr 4])
            out.append("0123456789abcdef"[v and 0x0f])
        }
        return out.toString()
    }

    companion object {
        private const val TAG = "DiPlay-Update"
        private const val CA_ASSET = "update-ca.pem"
        private const val USER_AGENT = "LKplay-CS11-Updater"
    }
}
