package io.github.archonw.starswipe.update

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.security.MessageDigest

class UpdateCheckerTest {
    private val server = MockWebServer().apply { start() }
    @After fun stop() = server.shutdown()
    private val checker = UpdateChecker(OkHttpClient(), server.url("/repos/x/y/releases/latest").toString())

    private fun release(tag: String, assets: String) = """
        {"tag_name":"$tag","name":"StarSwipe ${tag.removePrefix("v")}","html_url":"https://example.org/r",
         "body":"### Changes\n- Neu","draft":false,"prerelease":false,"assets":[$assets]}"""

    private fun apkAsset(url: String, size: Long, digest: String? = null) =
        """{"name":"StarSwipe-1.11.0.apk","size":$size,"browser_download_url":"$url"${digest?.let { ",\"digest\":\"$it\"" } ?: ""}}"""

    @Test fun versionComparison() {
        assertTrue(UpdateChecker.isNewer("v1.10.0", "1.9.0"))
        assertTrue(UpdateChecker.isNewer("1.9.1", "1.9.0"))
        assertTrue(UpdateChecker.isNewer("2.0", "1.99.99"))
        assertFalse(UpdateChecker.isNewer("v1.10.0", "1.10.0"))
        assertFalse(UpdateChecker.isNewer("1.9.0", "1.10.0"))
        assertFalse(UpdateChecker.isNewer("v1.10.0", "1.10.0-debug"))
        assertFalse(UpdateChecker.isNewer("quatsch", "1.0.0"))
    }

    @Test fun latestPicksApkAsset() = runBlocking {
        server.enqueue(MockResponse().setBody(release("v1.11.0",
            """{"name":"notes.txt","size":3,"browser_download_url":"https://x/notes.txt"},""" + apkAsset("https://x/a.apk", 42, "sha256:ab"))))
        val r = checker.latest()!!
        assertEquals("1.11.0", r.version)
        assertEquals("https://x/a.apk", r.apkUrl)
        assertEquals(42L, r.apkSize)
        assertEquals("ab", r.sha256)
        assertEquals("### Changes\n- Neu", r.notes)
        assertEquals("Accept: application/vnd.github+json", "Accept: " + server.takeRequest().getHeader("Accept"))
    }

    @Test fun releaseWithoutApkGivesNull() = runBlocking {
        server.enqueue(MockResponse().setBody(release("v1.11.0", "")))
        assertNull(checker.latest())
    }

    @Test fun httpErrorIsReported() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"message":"API rate limit exceeded"}"""))
        try { checker.latest(); fail() } catch (e: UpdateException) { assertTrue(e.message!!, e.message!!.contains("403")) }
    }

    @Test fun downloadVerifiesDigestAndSize() = runBlocking {
        val data = ByteArray(10_000) { (it % 251).toByte() }
        val hex = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
        server.enqueue(MockResponse().setBody(Buffer().write(data)))
        val dest = File.createTempFile("upd", ".apk").apply { deleteOnExit() }
        val seen = mutableListOf<Long>()
        val rel = Release("1.11.0", server.url("/a.apk").toString(), data.size.toLong(), hex, "", "")
        checker.download(rel, dest) { seen += it }
        assertArrayEquals(data, dest.readBytes())
        assertEquals(data.size.toLong(), seen.last())
    }

    @Test fun downloadRejectsWrongDigest() = runBlocking {
        server.enqueue(MockResponse().setBody("kaputt"))
        val dest = File.createTempFile("upd", ".apk").apply { deleteOnExit() }
        val rel = Release("1.11.0", server.url("/a.apk").toString(), 6, "00".repeat(32), "", "")
        try { checker.download(rel, dest) {}; fail() } catch (e: UpdateException) { }
        assertFalse(dest.exists())
    }
}
