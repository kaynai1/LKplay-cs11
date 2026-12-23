package com.shilapi.xcertplay.update

import org.json.JSONObject
import java.security.MessageDigest

/** CS11: one way of reaching the update APK (GitHub direct, the API asset endpoint, or a mirror). */
data class DownloadRoute(
    val id: String,
    val label: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
)

/** What a release publishes: the APK and the few fields the update row needs. */
data class UpdateRelease(
    val versionCode: Int,
    val versionName: String,
    val tag: String,
    val notes: String,
    val apkName: String,
    val sizeBytes: Long,
    val sha256: String?,
    val browserUrl: String?,
    val apiAssetUrl: String?,
)

/**
 * Pure part of the in-app updater: how a GitHub release (or the `updates/latest.json` fallback) is
 * read, which download routes exist for its APK, and in what order to try them.
 *
 * Free of Android types so the JVM tests can pin every rule. The network side lives in
 * [AppUpdateClient]; the UI side in `DiPlayActivity`.
 */
object UpdatePlanner {
    const val OWNER = "kaynai1"
    const val REPO = "LKplay-cs11"
    const val API_LATEST = "https://api.github.com/repos/$OWNER/$REPO/releases/latest"

    /**
     * Fallback metadata when the GitHub API is rate-limited or blocked. The first is jsDelivr (fast,
     * works on the 4.4 trust store with the bundled CA bundle), the second raw GitHub.
     */
    val LATEST_JSON_URLS = listOf(
        "https://cdn.jsdelivr.net/gh/$OWNER/$REPO@main/updates/latest.json",
        "https://raw.githubusercontent.com/$OWNER/$REPO/main/updates/latest.json",
    )

    /**
     * GitHub download accelerators tried ahead of / behind the direct link. Order here is only the
     * fallback order; at runtime every route is probed in parallel and the fastest one wins.
     */
    val MIRROR_PREFIXES = listOf(
        "https://gh-proxy.com/" to "gh-proxy",
        "https://ghproxy.net/" to "ghproxy.net",
        "https://ghfast.top/" to "ghfast.top",
        "https://github.moeyy.xyz/" to "moeyy",
    )

    private val VERSION_CODE_LINE = Regex("""(?im)^\s*versionCode\s*[:=]\s*(\d+)\s*$""")
    private val TRAILING_CODE = Regex("""-(\d+)$""")

    /** Reads `GET /repos/{owner}/{repo}/releases/latest`. Returns null for an API error object. */
    fun parseApiRelease(json: String): UpdateRelease? = runCatching {
        val root = JSONObject(json)
        if (root.has("message") && !root.has("tag_name")) return null
        val tag = root.optString("tag_name").trim()
        val name = root.optString("name").trim()
        val body = root.optString("body", "")
        val assets = root.optJSONArray("assets") ?: return null
        var chosen: JSONObject? = null
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val assetName = asset.optString("name", "")
            if (!assetName.endsWith(".apk", ignoreCase = true)) continue
            // The preview build with x86 libs is never the car's update.
            if (assetName.contains("x86", ignoreCase = true)) continue
            chosen = asset
            break
        }
        val asset = chosen ?: return null
        val assetName = asset.optString("name").trim()
        val versionName = tag.removePrefix("v").ifEmpty { name.removePrefix("v") }
            .ifEmpty { assetName.removeSuffix(".apk") }
        UpdateRelease(
            versionCode = parseVersionCode(body, tag.ifEmpty { assetName }),
            versionName = versionName,
            tag = tag.ifEmpty { versionName },
            notes = body.trim(),
            apkName = assetName,
            sizeBytes = asset.optLong("size", 0L),
            sha256 = parseDigest(asset.optString("digest", "")),
            browserUrl = asset.optString("browser_download_url").takeIf { it.startsWith("http") },
            apiAssetUrl = asset.optString("url").takeIf { it.startsWith("http") },
        )
    }.getOrNull()

    /** Reads the `updates/latest.json` fallback. */
    fun parseLatestJson(json: String): UpdateRelease? = runCatching {
        val root = JSONObject(json)
        val versionCode = root.optInt("versionCode", 0)
        val versionName = root.optString("versionName").trim()
        val apkName = root.optString("apk").trim()
        val url = root.optString("url").trim()
        if (versionCode <= 0 || versionName.isEmpty() || !url.startsWith("http")) return null
        UpdateRelease(
            versionCode = versionCode,
            versionName = versionName,
            tag = root.optString("tag").trim().ifEmpty { "v$versionName" },
            notes = root.optString("notes", "").trim(),
            apkName = apkName.ifEmpty { "LKplay-CS11-$versionName.apk" },
            sizeBytes = root.optLong("size", 0L),
            sha256 = root.optString("sha256", "").trim().lowercase().takeIf { it.length == 64 },
            browserUrl = url,
            apiAssetUrl = root.optString("apiUrl", "").trim().takeIf { it.startsWith("http") },
        )
    }.getOrNull()

    /**
     * The release body carries a `versionCode: 43` line because the GitHub tag alone has no numeric
     * code. Falls back to a trailing `-43` on the tag/asset name, then to 0 ("unknown").
     */
    fun parseVersionCode(body: String, fallbackName: String): Int {
        VERSION_CODE_LINE.find(body)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        TRAILING_CODE.find(fallbackName)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        return 0
    }

    private fun parseDigest(digest: String): String? {
        val value = digest.removePrefix("sha256:").trim().lowercase()
        return value.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
    }

    /** Every route that could serve the APK, in default (un-probed) order. */
    fun routesFor(release: UpdateRelease): List<DownloadRoute> {
        val routes = ArrayList<DownloadRoute>()
        release.apiAssetUrl?.let {
            routes += DownloadRoute("api", "GitHub API 线路", it, mapOf("Accept" to "application/octet-stream"))
        }
        release.browserUrl?.let { direct ->
            routes += DownloadRoute("direct", "GitHub 直连", direct)
            for ((prefix, label) in MIRROR_PREFIXES) {
                routes += DownloadRoute("mirror:$label", "$label 镜像", prefix + direct)
            }
        }
        val seen = HashSet<String>()
        return routes.filter { seen.add(it.url) }
    }

    /**
     * Orders [routes] so the fastest route that answered a probe comes first; routes that did not
     * answer (or were never probed) keep their original relative order after it as fallbacks.
     */
    fun orderRoutes(routes: List<DownloadRoute>, probeMillis: Map<String, Long>): List<DownloadRoute> {
        val probed = routes.filter { probeMillis[it.id] != null }
            .sortedBy { probeMillis[it.id] ?: Long.MAX_VALUE }
        val rest = routes.filter { probeMillis[it.id] == null }
        return probed + rest
    }

    /** True when the published release should replace the installed build. */
    fun isNewer(currentVersionCode: Int, currentVersionName: String, release: UpdateRelease): Boolean {
        if (release.versionCode > 0 && currentVersionCode > 0) return release.versionCode > currentVersionCode
        // One side has no numeric code (older releases): fall back to a name mismatch.
        return release.versionName.isNotEmpty() && release.versionName != currentVersionName.removeSuffix("-hud-test")
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val out = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xff
            out.append("0123456789abcdef"[v ushr 4])
            out.append("0123456789abcdef"[v and 0x0f])
        }
        return out.toString()
    }

    fun formatSize(bytes: Long): String = when {
        bytes <= 0L -> ""
        bytes >= 1024L * 1024L -> String.format(java.util.Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
        else -> String.format(java.util.Locale.US, "%d KB", (bytes + 512) / 1024)
    }
}
