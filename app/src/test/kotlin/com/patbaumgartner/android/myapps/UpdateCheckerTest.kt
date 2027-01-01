package com.patbaumgartner.android.myapps

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.patbaumgartner.android.myapps.data.CheckOutcome
import com.patbaumgartner.android.myapps.data.UpdateChecker
import com.patbaumgartner.android.myapps.data.device.InstalledApp
import com.patbaumgartner.android.myapps.data.github.GitHubClient
import com.patbaumgartner.android.myapps.data.settings.SettingsRepository
import com.patbaumgartner.android.myapps.domain.model.UpdateDecision
import com.patbaumgartner.android.myapps.domain.trust.TrustRegistry
import com.patbaumgartner.android.myapps.ui.RepoOperationGenerations
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UpdateCheckerTest {

    private lateinit var context: Context
    private lateinit var settings: SettingsRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(SettingsRepository.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        settings = SettingsRepository(context)
    }

    @Test
    fun `untrusted installed signer is an explicit conflict before any network request`() = runBlocking {
        val app = TrustRegistry.self
        val client = GitHubClient(FakeEtagStore(), connectionFactory = {
            throw AssertionError("network must not be called")
        })
        val installed = InstalledApp(app.packageId, "1", 1, "00:11:22")

        val outcome = UpdateChecker(client, settings).check(app, installed)

        assertTrue(outcome is CheckOutcome.SignatureConflict)
        assertEquals("00:11:22", (outcome as CheckOutcome.SignatureConflict).installedFingerprint)
    }

    @Test
    fun `malformed 200 falls back to last known good validated release`() = runBlocking {
        val store = FakeEtagStore(GOOD_RELEASE)
        val client = GitHubClient(store, connectionFactory = { FakeConnection("{") })

        val outcome = UpdateChecker(client, settings).check(TrustRegistry.self, null)

        assertTrue(outcome is CheckOutcome.NotInstalled)
        assertEquals(GOOD_RELEASE, client.cachedRelease(TrustRegistry.self.owner, TrustRegistry.self.repo, null))
    }

    @Test
    fun `new fingerprint with older tag reaches archive-newer update decision`() = runBlocking {
        val app = TrustRegistry.self
        val client = GitHubClient(FakeEtagStore(), connectionFactory = { FakeConnection(GOOD_RELEASE) })
        val installed = InstalledApp(app.packageId, "2.0.0", 20_000, app.signerCertSha256.first())

        val outcome = UpdateChecker(client, settings).check(app, installed)

        assertTrue(outcome is CheckOutcome.UpdateAvailable)
        assertEquals(UpdateDecision.Install.PROCEED, UpdateDecision.afterDownload(20_000, 20_001, stableRelease = true))
        assertEquals(UpdateDecision.Install.NO_UPDATE, UpdateDecision.afterDownload(20_000, 10_000, stableRelease = true))
    }

    @Test
    fun `snapshot channel switch can verify an archive-newer stable candidate`() = runBlocking {
        val app = TrustRegistry.self
        val client = GitHubClient(FakeEtagStore(), connectionFactory = { FakeConnection(GOOD_RELEASE) })
        val installed = InstalledApp(app.packageId, "snapshot", 2_000_000_010, app.signerCertSha256.first())

        val outcome = UpdateChecker(client, settings).check(app, installed)

        assertTrue(outcome is CheckOutcome.UpdateAvailable)
        assertTrue((outcome as CheckOutcome.UpdateAvailable).requiresManualAction)
        assertEquals(
            UpdateDecision.Install.MANUAL_ACTION_REQUIRED,
            UpdateDecision.afterDownload(2_000_000_010, 2_000_000_020, stableRelease = true),
        )
        assertEquals(
            UpdateDecision.Install.MANUAL_ACTION_REQUIRED,
            UpdateDecision.afterDownload(2_000_000_010, 10_000, stableRelease = true),
        )
    }

    @Test
    fun `malformed stable tag yields failed result with clear message`() = runBlocking {
        val app = TrustRegistry.self
        val malformedRelease = GOOD_RELEASE.replace("v1.0.0", "release")
        val client = GitHubClient(FakeEtagStore(), connectionFactory = { FakeConnection(malformedRelease) })
        val installed = InstalledApp(app.packageId, "snapshot-fcab25d", 2_000_000_010L, app.signerCertSha256.first())

        val outcome = UpdateChecker(client, settings).check(app, installed)

        assertTrue(outcome is CheckOutcome.Failed)
        assertTrue((outcome as CheckOutcome.Failed).message.contains("not a valid vX.Y.Z"))
    }

    @Test
    fun `identical installed archive checksum is up to date without offering or downloading`() = runBlocking {
        val app = TrustRegistry.self
        val checksums = "$ARCHIVE_SHA  myapps.apk\n"
        val client = GitHubClient(
            FakeEtagStore(),
            connectionFactory = { url ->
                when {
                    url.endsWith("/SHA256SUMS") -> FakeConnection(checksums, URL("https://objects.githubusercontent.com/SHA256SUMS"))
                    url.endsWith(".apk") -> throw AssertionError("the APK must not be downloaded for an identical build")
                    else -> FakeConnection(releaseJson(checksums.length))
                }
            },
        )
        val installed = InstalledApp(app.packageId, "snapshot-ed73082", 2_000_000_032L, app.signerCertSha256.first())

        val outcome = UpdateChecker(client, settings).check(app, installed, ARCHIVE_SHA)

        assertTrue("expected UpToDate, got $outcome", outcome is CheckOutcome.UpToDate)
    }

    @Test
    fun `different installed archive checksum still offers the update`() = runBlocking {
        val app = TrustRegistry.self
        val checksums = "$ARCHIVE_SHA  myapps.apk\n"
        val client = GitHubClient(
            FakeEtagStore(),
            connectionFactory = { url ->
                when {
                    url.endsWith("/SHA256SUMS") -> FakeConnection(checksums, URL("https://objects.githubusercontent.com/SHA256SUMS"))
                    else -> FakeConnection(releaseJson(checksums.length))
                }
            },
        )
        val installed = InstalledApp(app.packageId, "snapshot-oldbuild", 2_000_000_031L, app.signerCertSha256.first())

        val outcome = UpdateChecker(client, settings).check(app, installed, "b".repeat(64))

        assertTrue("expected UpdateAvailable, got $outcome", outcome is CheckOutcome.UpdateAvailable)
    }

    @Test
    fun `missing checksum entry for the selected apk falls back to the offer flow`() = runBlocking {
        val app = TrustRegistry.self
        val checksums = "${"c".repeat(64)}  other-app.apk\n"
        val client = GitHubClient(
            FakeEtagStore(),
            connectionFactory = { url ->
                when {
                    url.endsWith("/SHA256SUMS") -> FakeConnection(checksums, URL("https://objects.githubusercontent.com/SHA256SUMS"))
                    else -> FakeConnection(releaseJson(checksums.length))
                }
            },
        )
        val installed = InstalledApp(app.packageId, "snapshot-oldbuild", 2_000_000_031L, app.signerCertSha256.first())

        val outcome = UpdateChecker(client, settings).check(app, installed, ARCHIVE_SHA)

        assertTrue("expected UpdateAvailable, got $outcome", outcome is CheckOutcome.UpdateAvailable)
    }

    @Test
    fun `checksum fetch failure falls back to the offer flow instead of blocking the check`() = runBlocking {
        val app = TrustRegistry.self
        val client = GitHubClient(
            FakeEtagStore(),
            connectionFactory = { url ->
                when {
                    url.endsWith("/SHA256SUMS") -> throw java.io.IOException("checksums unreachable")
                    else -> FakeConnection(releaseJson(68))
                }
            },
        )
        val installed = InstalledApp(app.packageId, "snapshot-oldbuild", 2_000_000_031L, app.signerCertSha256.first())

        val outcome = UpdateChecker(client, settings).check(app, installed, ARCHIVE_SHA)

        assertTrue("expected UpdateAvailable, got $outcome", outcome is CheckOutcome.UpdateAvailable)
    }

    @Test
    fun `channel and download operations invalidate stale work in both directions`() {
        val generations = RepoOperationGenerations()
        val repo = TrustRegistry.SELF_REPO

        val oldRefresh = generations.next(repo)
        val channelChange = generations.next(repo)
        assertFalse(generations.isCurrent(repo, oldRefresh))
        assertTrue(generations.isCurrent(repo, channelChange))

        val download = generations.next(repo)
        val refreshDuringDownload = generations.next(repo)
        assertFalse(generations.isCurrent(repo, download))
        assertTrue(generations.isCurrent(repo, refreshDuringDownload))

        val oldDownload = generations.next(repo)
        val channelDuringDownload = generations.next(repo)
        assertFalse(generations.isCurrent(repo, oldDownload))
        assertTrue(generations.isCurrent(repo, channelDuringDownload))

        val oldChannelRefresh = generations.next(repo)
        val newDownload = generations.next(repo)
        assertFalse(generations.isCurrent(repo, oldChannelRefresh))
        assertTrue(generations.isCurrent(repo, newDownload))
    }

    private class FakeEtagStore(initialBody: String? = null) : GitHubClient.EtagStore {
        private var body: String? = initialBody
        private var etag: String? = initialBody?.let { "old" }

        override fun etagFor(path: String): String? = etag
        override fun save(path: String, etag: String?, body: String) {
            this.etag = etag
            this.body = body
        }

        override fun cachedBody(path: String): String? = body
    }

    private class FakeConnection(
        body: String,
        url: URL = URL("https://example.invalid/release"),
    ) : HttpURLConnection(url) {
        private val bytes = body.toByteArray()

        override fun disconnect() = Unit
        override fun usingProxy(): Boolean = false
        override fun connect() = Unit
        override fun getResponseCode(): Int = 200
        override fun getInputStream(): InputStream = ByteArrayInputStream(bytes)
        override fun getHeaderField(name: String?): String? = if (name.equals("ETag", true)) "new" else null
    }

    companion object {
        private val ARCHIVE_SHA = "a".repeat(64)

        /** A stable v1.0.0 release whose SHA256SUMS asset declares [checksumsSize] bytes. */
        private fun releaseJson(checksumsSize: Int): String = """
            {
              "id": 42,
              "tag_name": "v1.0.0",
              "name": "v1.0.0",
              "prerelease": false,
              "draft": false,
              "assets": [
                {"id":7,"name":"myapps.apk","size":4,"browser_download_url":"https://objects.githubusercontent.com/myapps.apk"},
                {"id":8,"name":"SHA256SUMS","size":$checksumsSize,"browser_download_url":"https://objects.githubusercontent.com/SHA256SUMS"}
              ]
            }
        """.trimIndent()

        private val GOOD_RELEASE = """
            {
              "id": 42,
              "tag_name": "v1.0.0",
              "name": "v1.0.0",
              "prerelease": false,
              "draft": false,
              "assets": [
                {"id":7,"name":"myapps.apk","size":4,"browser_download_url":"https://example.invalid/myapps.apk"},
                {"id":8,"name":"SHA256SUMS","size":68,"browser_download_url":"https://example.invalid/SHA256SUMS"}
              ]
            }
        """.trimIndent()
    }
}
