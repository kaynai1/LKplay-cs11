package com.shilapi.xcertplay.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** CS11: the in-app updater's release parsing, route selection and version comparison. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class UpdatePlannerTest {
    private val apiJson = """
        {
          "tag_name": "v0.2.23-cs11",
          "name": "LKplay CS11 0.2.23",
          "body": "versionCode: 43\n修复若干问题\n下载线路自动选择",
          "assets": [
            {"name": "LKplay-CS11-0.2.23-cs11-x86.apk", "size": 1, "url": "https://api.github.com/x86", "browser_download_url": "https://github.com/x86.apk"},
            {"name": "LKplay-CS11-0.2.23-cs11.apk", "size": 11000000, "url": "https://api.github.com/repos/kaynai1/LKplay-cs11/releases/assets/7",
             "browser_download_url": "https://github.com/kaynai1/LKplay-cs11/releases/download/v0.2.23-cs11/LKplay-CS11-0.2.23-cs11.apk",
             "digest": "sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"}
          ]
        }
    """.trimIndent()

    @Test
    fun apiReleaseCarriesVersionCodeNotesAndApkAsset() {
        val release = UpdatePlanner.parseApiRelease(apiJson)
        assertNotNull(release)
        release!!
        assertEquals(43, release.versionCode)
        assertEquals("0.2.23-cs11", release.versionName)
        assertEquals("LKplay-CS11-0.2.23-cs11.apk", release.apkName)
        assertEquals(11_000_000L, release.sizeBytes)
        assertTrue(release.sha256!!.startsWith("0123456789abcdef"))
        assertTrue(release.notes.contains("下载线路自动选择"))
        assertTrue(release.browserUrl!!.contains("releases/download"))
        assertTrue(release.apiAssetUrl!!.contains("/assets/7"))
    }

    @Test
    fun apiErrorAndMissingApkAreRejected() {
        assertNull(UpdatePlanner.parseApiRelease("""{"message":"API rate limit exceeded"}"""))
        assertNull(UpdatePlanner.parseApiRelease("""{"tag_name":"v1","body":"","assets":[]}"""))
        assertNull(UpdatePlanner.parseApiRelease("not json"))
    }

    @Test
    fun latestJsonFallbackParses() {
        val release = UpdatePlanner.parseLatestJson(
            """{"versionCode":44,"versionName":"0.2.24-cs11","tag":"v0.2.24-cs11","apk":"LKplay-CS11-0.2.24-cs11.apk",
                "size":12000000,"sha256":"${"a".repeat(64)}","notes":"hello",
                "url":"https://github.com/kaynai1/LKplay-cs11/releases/download/v0.2.24-cs11/LKplay-CS11-0.2.24-cs11.apk"}""",
        )
        assertNotNull(release)
        assertEquals(44, release!!.versionCode)
        assertEquals("0.2.24-cs11", release.versionName)
        assertEquals("a".repeat(64), release.sha256)
        assertNull(UpdatePlanner.parseLatestJson("""{"versionCode":0,"versionName":"x"}"""))
    }

    @Test
    fun versionCodeFallsBackToTrailingNumberInTag() {
        assertEquals(43, UpdatePlanner.parseVersionCode("no line here", "v0.2.23-cs11-43"))
        assertEquals(0, UpdatePlanner.parseVersionCode("nothing", "v0.2.23-cs11"))
        assertEquals(45, UpdatePlanner.parseVersionCode("versionCode=45", "v0.2.25-45"))
    }

    @Test
    fun routesCoverApiDirectAndMirrorsAndAreDeduped() {
        val release = UpdatePlanner.parseApiRelease(apiJson)!!
        val routes = UpdatePlanner.routesFor(release)
        assertEquals("api", routes.first().id)
        assertEquals("application/octet-stream", routes.first().headers["Accept"])
        assertEquals("direct", routes[1].id)
        assertEquals(2 + UpdatePlanner.MIRROR_PREFIXES.size, routes.size)
        assertTrue(routes.any { it.id == "mirror:gh-proxy" && it.url.startsWith("https://gh-proxy.com/https://github.com/") })
        assertEquals(routes.size, routes.map { it.url }.toSet().size)
    }

    @Test
    fun orderRoutesPutsFastestAnsweredRouteFirstAndKeepsRestAsFallbacks() {
        val routes = listOf(
            DownloadRoute("api", "api", "https://a"),
            DownloadRoute("direct", "direct", "https://b"),
            DownloadRoute("mirror:x", "x", "https://c"),
            DownloadRoute("mirror:y", "y", "https://d"),
        )
        val ordered = UpdatePlanner.orderRoutes(routes, mapOf("mirror:y" to 120L, "direct" to 450L))
        assertEquals(listOf("mirror:y", "direct", "api", "mirror:x"), ordered.map { it.id })
        assertEquals(routes, UpdatePlanner.orderRoutes(routes, emptyMap()))
    }

    @Test
    fun newerComparisonUsesVersionCodeWhenBothSidesHaveOne() {
        val release = UpdatePlanner.parseApiRelease(apiJson)!!
        assertTrue(UpdatePlanner.isNewer(42, "0.2.22-cs11-bata2", release))
        assertFalse(UpdatePlanner.isNewer(43, "0.2.23-cs11", release))
        assertTrue(UpdatePlanner.isNewer(43, "0.2.23-cs11-hud-test", release.copy(versionCode = 0, versionName = "0.2.24-cs11")))
        assertFalse(UpdatePlanner.isNewer(43, "0.2.23-cs11", release.copy(versionCode = 0)))
    }

    @Test
    fun sha256AndSizeFormatting() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            UpdatePlanner.sha256Hex("abc".toByteArray(Charsets.UTF_8)))
        assertEquals("1.0 MB", UpdatePlanner.formatSize(1024L * 1024L))
        assertEquals("", UpdatePlanner.formatSize(0))
    }
}
