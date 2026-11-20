package fr.izly.qrhelper

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class UpdaterTest {
    private val sample = """
    {
      "url": "https://api.github.com/repos/bodriclab/izly-qr/releases/1",
      "html_url": "https://github.com/bodriclab/izly-qr/releases/tag/v1.5",
      "tag_name": "v1.5",
      "name": "Izly QR v1.5",
      "draft": false,
      "prerelease": false,
      "body": "## Nouveautés\r\n- **Solde** plus rapide\r\n* Correctifs",
      "assets": [
        {"name": "IzlyQR-debug.apk", "size": 5, "browser_download_url": "https://github.com/x/debug.apk"},
        {"name": "IzlyQR.apk", "size": 4024413, "content_type": "application/vnd.android.package-archive",
         "browser_download_url": "https://github.com/bodriclab/izly-qr/releases/download/v1.5/IzlyQR.apk"}
      ]
    }
    """.trimIndent()

    @Test fun parsesVersions() {
        assertEquals(listOf(1, 4), Updater.parseVersion("v1.4"))
        assertEquals(listOf(1, 4, 2), Updater.parseVersion("V1.4.2"))
        assertEquals(listOf(2, 0), Updater.parseVersion("2.0-beta"))
        assertEquals(listOf(1, 10), Updater.parseVersion(" v1.10 "))
        assertNull(Updater.parseVersion("latest"))
        assertNull(Updater.parseVersion(""))
        assertNull(Updater.parseVersion(null))
    }

    @Test fun comparesSemantically() {
        assertTrue(Updater.isNewer("v1.5", "v1.4"))
        assertTrue(Updater.isNewer("v1.10", "v1.9"))   // not string comparison
        assertTrue(Updater.isNewer("v2.0", "v1.99"))
        assertTrue(Updater.isNewer("v1.4.1", "v1.4"))
        assertFalse(Updater.isNewer("v1.4", "v1.4"))
        assertFalse(Updater.isNewer("v1.4.0", "v1.4"))
        assertFalse(Updater.isNewer("v1.3", "v1.4"))
        assertFalse(Updater.isNewer("v1.9", "v1.10"))
        assertFalse(Updater.isNewer("nightly", "v1.4"))
        assertFalse(Updater.isNewer(null, "v1.4"))
        assertEquals(0, Updater.compareVersions(listOf(1, 4), listOf(1, 4, 0)))
    }

    @Test fun parsesReleaseJson() {
        val r = Updater.parseRelease(sample)!!
        assertEquals("v1.5", r.tag)
        assertEquals("Izly QR v1.5", r.name)
        assertEquals("https://github.com/bodriclab/izly-qr/releases/download/v1.5/IzlyQR.apk", r.apkUrl)
        assertEquals(4024413L, r.apkSize)
        assertEquals("https://github.com/bodriclab/izly-qr/releases/tag/v1.5", r.htmlUrl)
        assertTrue(r.body.contains("Solde"))
    }

    @Test fun releaseWithoutApkOrBodyFallsBack() {
        val r = Updater.parseRelease("""{"tag_name":"v1.6","body":null,"assets":[]}""")!!
        assertNull(r.apkUrl)
        assertEquals("", r.body)
        assertEquals(Updater.RELEASES_PAGE, r.htmlUrl)
        assertEquals("Une nouvelle version est disponible.", Updater.changelog(r.body))
    }

    @Test fun rejectsBadOrDraftJson() {
        assertNull(Updater.parseRelease("not json"))
        assertNull(Updater.parseRelease("""{"message":"Not Found"}"""))
        assertNull(Updater.parseRelease("""{"tag_name":"v9.9","draft":true}"""))
        assertNull(Updater.parseRelease("""{"tag_name":"v9.9","prerelease":true}"""))
    }

    @Test fun changelogIsCleanedAndTruncated() {
        val c = Updater.changelog(Updater.parseRelease(sample)!!.body)
        assertEquals("Nouveautés\n• Solde plus rapide\n• Correctifs", c)
        val long = Updater.changelog("x".repeat(2000), max = 100)
        assertEquals(101, long.length)
        assertTrue(long.endsWith("…"))
    }

    @Test fun fetchLatestHandlesSuccess404AndNetworkErrors() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody(sample))
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"message":"Not Found"}"""))
        server.start()
        val client = OkHttpClient()
        val url = server.url("/repos/bodriclab/izly-qr/releases/latest").toString()
        assertEquals("v1.5", Updater.fetchLatest(client, url)?.tag)
        val req = server.takeRequest()
        assertTrue(req.getHeader("User-Agent")!!.startsWith("IzlyQR-Android/"))
        assertNull(req.getHeader("Authorization"))
        assertNull(Updater.fetchLatest(client, url))       // 404 = no release yet → silent
        server.shutdown()
        assertNull(Updater.fetchLatest(client, url))       // connection refused → silent
    }
}
