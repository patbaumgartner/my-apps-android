package com.patbaumgartner.android.myapps

import com.patbaumgartner.android.myapps.data.github.GitHubClient
import com.patbaumgartner.android.myapps.data.github.GitHubResult
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubClientTest {

    @Test
    fun `malformed 200 does not replace last known good cache`() {
        val store = FakeEtagStore(initialBody = GOOD_STABLE_BODY)
        val client = GitHubClient(store, connectionFactory = { FakeConnection(body = "{") })

        val result = client.latestRelease(OWNER, REPO)

        assertTrue(result is GitHubResult.NetworkError)
        assertEquals(GOOD_STABLE_BODY, client.cachedRelease(OWNER, REPO, null))
        assertEquals("old-etag", store.etag)
    }

    @Test
    fun `wrong channel 200 does not replace last known good cache`() {
        val store = FakeEtagStore(initialBody = GOOD_STABLE_BODY)
        val client = GitHubClient(
            store,
            connectionFactory = { FakeConnection(body = GOOD_STABLE_BODY.replace("\"prerelease\":false", "\"prerelease\":true")) },
        )

        val result = client.latestRelease(OWNER, REPO)

        assertTrue(result is GitHubResult.NetworkError)
        assertEquals(GOOD_STABLE_BODY, client.cachedRelease(OWNER, REPO, null))
        assertEquals("old-etag", store.etag)
    }

    @Test
    fun `304 keeps the validated cached body`() {
        val store = FakeEtagStore(initialBody = GOOD_STABLE_BODY)
        val client = GitHubClient(store, connectionFactory = { FakeConnection(responseStatus = 304, body = "") })

        val result = client.latestRelease(OWNER, REPO)

        assertTrue(result is GitHubResult.NotModified)
        assertEquals(GOOD_STABLE_BODY, (result as GitHubResult.NotModified).cachedBody)
    }

    @Test
    fun `download accepts subdomains of allowlisted hosts and rejects lookalikes`() {
        assertTrue(GitHubClient.isAllowedHost("release-assets.githubusercontent.com"))
        assertTrue(GitHubClient.isAllowedHost("objects.githubusercontent.com"))
        assertTrue(GitHubClient.isAllowedHost("github.com"))
        assertTrue(GitHubClient.isAllowedHost("codeload.github.com"))
        // exact allowlist entries only match themselves, not longer names
        assertTrue(!GitHubClient.isAllowedHost("evil-githubusercontent.com"))
        assertTrue(!GitHubClient.isAllowedHost("githubusercontent.com.evil.example"))
        assertTrue(!GitHubClient.isAllowedHost("example.com"))
    }

    @Test
    fun `download enforces small cap and cleans partial files on overflow`() {
        val directory = Files.createTempDirectory("myapps-download-overflow").toFile()
        val destination = directory.resolve("app.apk").apply { writeText("last-known-good") }
        val client = GitHubClient(FakeEtagStore(), validateHost = false, connectionFactory = {
            FakeConnection(bodyBytes = ByteArray(16) { it.toByte() })
        })

        val result = client.downloadBounded(
            "https://example.invalid/app.apk",
            destination,
            onProgress = { _, _ -> },
            declaredSize = null,
            maxSizeBytes = 8,
        )

        assertTrue(result.isFailure)
        assertEquals("last-known-good", destination.readText())
        assertEquals(setOf("app.apk"), directory.listFiles().orEmpty().map { it.name }.toSet())
    }

    @Test
    fun `checksum download enforces its independently configured small cap`() {
        val directory = Files.createTempDirectory("myapps-checksum-overflow").toFile()
        val destination = directory.resolve("SHA256SUMS")
        val client = GitHubClient(FakeEtagStore(), validateHost = false, connectionFactory = {
            FakeConnection(bodyBytes = ByteArray(9))
        })

        val result = client.downloadBounded(
            "https://example.invalid/SHA256SUMS",
            destination,
            declaredSize = 9,
            maxSizeBytes = 8,
            onProgress = { _, _ -> },
        )

        assertTrue(result.isFailure)
        assertTrue(!destination.exists())
        assertTrue(directory.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `download rejects declared and actual size mismatch without exposing partial body`() {
        val directory = Files.createTempDirectory("myapps-download-size").toFile()
        val destination = directory.resolve("SHA256SUMS")
        val client = GitHubClient(FakeEtagStore(), validateHost = false, connectionFactory = {
            FakeConnection(bodyBytes = byteArrayOf(1, 2, 3))
        })

        val result = client.downloadBounded(
            "https://example.invalid/SHA256SUMS",
            destination,
            onProgress = { _, _ -> },
            declaredSize = 4,
            maxSizeBytes = 8,
        )

        assertTrue(result.isFailure)
        assertTrue(!destination.exists())
        assertTrue(directory.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `download interruption removes partial files`() {
        val directory = Files.createTempDirectory("myapps-download-interrupted").toFile()
        val destination = directory.resolve("app.apk")
        val client = GitHubClient(FakeEtagStore(), validateHost = false, connectionFactory = {
            FakeConnection(input = InterruptingInputStream())
        })

        val result = client.downloadBounded(
            "https://example.invalid/app.apk",
            destination,
            onProgress = { _, _ -> },
            declaredSize = 4,
            maxSizeBytes = 8,
        )

        assertTrue(result.isFailure)
        assertTrue(!destination.exists())
        assertTrue(directory.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `valid bounded download publishes complete bytes`() {
        val directory = Files.createTempDirectory("myapps-download-valid").toFile()
        val destination = directory.resolve("app.apk")
        val expected = byteArrayOf(1, 2, 3, 4)
        val client = GitHubClient(FakeEtagStore(), validateHost = false, connectionFactory = { FakeConnection(bodyBytes = expected) })

        val result = client.downloadBounded(
            "https://example.invalid/app.apk",
            destination,
            onProgress = { _, _ -> },
            declaredSize = expected.size.toLong(),
            maxSizeBytes = expected.size.toLong(),
        )

        assertEquals(expected.size.toLong(), result.getOrThrow())
        assertArrayEquals(expected, destination.readBytes())
        assertEquals(setOf("app.apk"), directory.listFiles().orEmpty().map { it.name }.toSet())
    }

    private class FakeEtagStore(initialBody: String? = null) : GitHubClient.EtagStore {
        var etag: String? = initialBody?.let { "old-etag" }
        var body: String? = initialBody

        override fun etagFor(path: String): String? = etag
        override fun save(path: String, etag: String?, body: String) {
            this.etag = etag
            this.body = body
        }

        override fun cachedBody(path: String): String? = body
    }

    private class FakeConnection(
        private val responseStatus: Int = 200,
        body: String = "",
        bodyBytes: ByteArray = body.toByteArray(),
        private val input: InputStream = ByteArrayInputStream(bodyBytes),
    ) : HttpURLConnection(URL("https://example.invalid/request")) {
        override fun disconnect() = Unit
        override fun usingProxy(): Boolean = false
        override fun connect() = Unit
        override fun getResponseCode(): Int = responseStatus
        override fun getInputStream(): InputStream = input
        override fun getContentLengthLong(): Long = -1L
        override fun getHeaderField(name: String?): String? = if (name.equals("ETag", ignoreCase = true)) "new-etag" else null
    }

    private class InterruptingInputStream : InputStream() {
        private var reads = 0

        override fun read(): Int = if (reads++ == 0) 1 else throw IOException("interrupted")

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (reads++ == 0) {
                buffer[offset] = 1
                buffer[offset + 1] = 2
                return 2
            }
            throw IOException("interrupted")
        }
    }

    companion object {
        private const val OWNER = "patbaumgartner"
        private const val REPO = "my-apps-android"
        private val GOOD_STABLE_BODY = """
            {"id":1,"tag_name":"v1.0.0","name":"v1.0.0","prerelease":false,"draft":false,"assets":[]}
        """.trimIndent()
    }
}
