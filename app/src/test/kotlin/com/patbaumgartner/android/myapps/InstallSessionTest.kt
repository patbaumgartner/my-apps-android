package com.patbaumgartner.android.myapps

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.test.core.app.ApplicationProvider
import com.patbaumgartner.android.myapps.data.PendingRecovery
import com.patbaumgartner.android.myapps.data.UpdatePipeline
import com.patbaumgartner.android.myapps.data.device.ApkArchiveReader
import com.patbaumgartner.android.myapps.data.device.InstalledApp
import com.patbaumgartner.android.myapps.data.device.InstalledAppRepository
import com.patbaumgartner.android.myapps.data.github.GitHubClient
import com.patbaumgartner.android.myapps.data.install.InstallRepository
import com.patbaumgartner.android.myapps.data.install.InstallResultReceiver
import com.patbaumgartner.android.myapps.data.settings.SettingsRepository
import com.patbaumgartner.android.myapps.domain.model.UpdateDecision
import com.patbaumgartner.android.myapps.domain.trust.ApprovedApp
import com.patbaumgartner.android.myapps.domain.trust.TrustRegistry
import com.patbaumgartner.android.myapps.domain.verify.ApkMetadata
import java.io.File
import java.io.IOException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class InstallSessionTest {

    private lateinit var context: Context
    private lateinit var settings: SettingsRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(SettingsRepository.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        settings = SettingsRepository(context)
        InstallResultReceiver.listener = null
    }

    @After
    fun tearDown() {
        InstallResultReceiver.listener = null
    }

    @Test
    fun `parallel repositories keep independent session metadata and failures`() {
        val stable = TrustRegistry.self
        val other = TrustRegistry.apps.first { it.repo != stable.repo }
        settings.savePendingInstall(pending(stable, "stable-fp", 100, 11))
        settings.savePendingInstall(pending(other, "other-fp", 101, 12))
        var callbackRepo = -1

        InstallResultReceiver.listener = InstallResultReceiver.Listener { code, _, _ -> callbackRepo = code }
        receive(100, 11, PackageInstaller.STATUS_FAILURE_STORAGE)

        assertEquals(100, callbackRepo)
        assertNotNull(settings.pendingInstall(stable.repo)?.failureMessage)
        assertNull(settings.pendingInstall(other.repo)?.failureMessage)
        assertEquals(11, settings.pendingInstall(stable.repo)?.sessionId)
        assertEquals(12, settings.pendingInstall(other.repo)?.sessionId)
        assertTrue(settings.pendingInstalls().size <= TrustRegistry.apps.size)
    }

    @Test
    fun `unknown request codes and mismatched sessions cannot misattribute results`() {
        val app = TrustRegistry.self
        settings.savePendingInstall(pending(app, "candidate", 100, 11))
        var callbacks = 0
        InstallResultReceiver.listener = InstallResultReceiver.Listener { _, _, _ -> callbacks++ }

        receive(999, 11, PackageInstaller.STATUS_SUCCESS)
        receive(100, 12, PackageInstaller.STATUS_SUCCESS)

        assertEquals(0, callbacks)
        assertNull(settings.lastOfferedFingerprint(app.repo))
        assertEquals(11, settings.pendingInstall(app.repo)?.sessionId)
    }

    @Test
    fun `aborted and storage failures preserve stable and snapshot retries`() {
        val scenarios = listOf(
            Triple(TrustRegistry.self, "stable-fingerprint", 10_001L),
            Triple(TrustRegistry.apps.first { it.repo != TrustRegistry.SELF_REPO }, "snapshot-fingerprint", null),
        )
        var requestCode = 200
        for ((app, fingerprint, candidateVersion) in scenarios) {
            for (status in listOf(PackageInstaller.STATUS_FAILURE_ABORTED, PackageInstaller.STATUS_FAILURE_STORAGE)) {
                settings.savePendingInstall(pending(app, fingerprint, requestCode, requestCode + 1))
                receive(requestCode, requestCode + 1, status)

                val installedVersion = if (candidateVersion == null) 2_000_000_000L else 10_000L
                assertNull(settings.lastOfferedFingerprint(app.repo))
                assertNotNull(settings.pendingInstall(app.repo)?.failureMessage)
                assertEquals(
                    UpdateDecision.Offer.YES,
                    UpdateDecision.shouldOffer(installedVersion, null, fingerprint, candidateVersion),
                )
                assertEquals(UpdateDecision.Offer.YES, UpdateDecision.shouldOffer(null, null, fingerprint, candidateVersion))
                requestCode += 2
            }
        }
    }

    @Test
    fun `waiting and successful receiver results do not prematurely clear or confirm pending install`() {
        val app = TrustRegistry.self
        settings.savePendingInstall(pending(app, "candidate", 150, 15))
        var callbacks = 0
        InstallResultReceiver.listener = InstallResultReceiver.Listener { _, _, _ -> callbacks++ }

        receive(150, 15, PackageInstaller.STATUS_PENDING_USER_ACTION)
        receive(150, 15, PackageInstaller.STATUS_SUCCESS)

        assertEquals(2, callbacks)
        assertNotNull(settings.pendingInstall(app.repo))
        assertNull(settings.lastOfferedFingerprint(app.repo))
    }

    @Test
    fun `commit exceptions retain request and session for stable and snapshot retry`() {
        val scenarios = listOf(
            Triple(TrustRegistry.self, "stable-commit", 10_001L),
            Triple(TrustRegistry.apps.first { it.repo != TrustRegistry.SELF_REPO }, "snapshot-commit", null),
        )
        for ((app, fingerprint, candidateVersion) in scenarios) {
            val installer = FakeInstaller(commitFailure = IOException("commit failed"))
            val pipeline = pipeline(FakeInstalledApps(), installer)
            settings.savePendingInstall(pending(app, fingerprint, 300, -1))
            val apk = File(context.cacheDir, "${app.repo}.apk")

            val result = pipeline.requestInstall(app, apk, 300)

            assertTrue(result.isFailure)
            val pending = settings.pendingInstall(app.repo)
            assertEquals(300, pending?.requestCode)
            assertEquals(FakeInstaller.SESSION_ID, pending?.sessionId)
            assertNotNull(pending?.failureMessage)
            assertNull(settings.lastOfferedFingerprint(app.repo))
            assertEquals(
                UpdateDecision.Offer.YES,
                UpdateDecision.shouldOffer(10_000, null, fingerprint, candidateVersion),
            )
            assertEquals(UpdateDecision.Offer.YES, UpdateDecision.shouldOffer(null, null, fingerprint, candidateVersion))
        }
    }

    @Test
    fun `self update recovery message and notification are presented by the app UI`() {
        val source = File("src/main/kotlin/com/patbaumgartner/android/myapps/ui/MyAppsApp.kt").readText()
        val viewModel = File("src/main/kotlin/com/patbaumgartner/android/myapps/ui/MyAppsViewModel.kt").readText()

        assertTrue(source.contains("viewModel.globalMessage.collectAsState()"))
        assertTrue(source.contains("SnackbarHost(snackbarHostState)"))
        assertTrue(viewModel.contains("is PendingRecovery.Success"))
        assertTrue(viewModel.contains("notifier.notifyAppUpdated(app.displayName)"))
    }

    @Test
    fun `superseded and channel-switch sessions are abandoned without uninstalling`() {
        val app = TrustRegistry.self
        val installer = FakeInstaller()
        val pipeline = pipeline(FakeInstalledApps(), installer)
        settings.savePendingInstall(pending(app, "old-candidate", 500, 51))
        val apk = File(context.cacheDir, "${app.repo}.apk")

        pipeline.requestInstall(app, apk, 501)
        assertEquals(listOf(51), installer.abandoned)

        pipeline.abandonPendingInstall(app.repo)
        assertEquals(listOf(51, FakeInstaller.SESSION_ID), installer.abandoned)
        assertNull(settings.pendingInstall(app.repo))
    }

    @Test
    fun `restart reconciles actual versions independently and preserves self update success`() {
        val self = TrustRegistry.self
        val other = TrustRegistry.apps.first { it.repo != self.repo }
        settings.savePendingInstall(pending(self, "self-success", 400, 41, expectedVersion = 101))
        settings.savePendingInstall(pending(other, "other-retry", 401, 42, expectedVersion = 202))
        val installed = FakeInstalledApps(
            mutableMapOf(
                self.packageId to installed(self, 101),
                other.packageId to installed(other, 100),
            ),
        )
        val installer = FakeInstaller()

        val recoveries = pipeline(installed, installer).reconcilePendingInstalls()

        assertEquals(PendingRecovery.Success(self.repo, 101), recoveries.first { it is PendingRecovery.Success })
        assertEquals(other.repo, recoveries.filterIsInstance<PendingRecovery.Retry>().single().repo)
        assertEquals("self-success", settings.lastOfferedFingerprint(self.repo))
        assertNull(settings.lastOfferedFingerprint(other.repo))
        assertNull(settings.pendingInstall(self.repo))
        assertNull(settings.pendingInstall(other.repo))
        assertEquals(listOf(42), installer.abandoned)
    }

    private fun pipeline(installedApps: FakeInstalledApps, installer: FakeInstaller): UpdatePipeline = UpdatePipeline(
        context,
        GitHubClient(FakeEtagStore),
        settings,
        installedApps,
        FakeArchiveReader(context),
        installer,
    )

    private fun pending(
        app: ApprovedApp,
        fingerprint: String,
        requestCode: Int,
        sessionId: Int,
        expectedVersion: Long = 100,
    ) = SettingsRepository.PendingInstall(
        repo = app.repo,
        expectedVersionCode = expectedVersion,
        apkFileName = "${app.repo}.apk",
        fingerprint = fingerprint,
        requestCode = requestCode,
        sessionId = sessionId,
    )

    private fun installed(app: ApprovedApp, versionCode: Long) = InstalledApp(
        app.packageId,
        versionCode.toString(),
        versionCode,
        app.signerCertSha256.first(),
    )

    private fun receive(requestCode: Int, sessionId: Int, status: Int) {
        val intent = Intent(context, InstallResultReceiver::class.java).apply {
            action = InstallResultReceiver.ACTION_INSTALL_RESULT
            putExtra(InstallResultReceiver.EXTRA_REQUEST_CODE, requestCode)
            putExtra(InstallResultReceiver.EXTRA_SESSION_ID, sessionId)
            putExtra(PackageInstaller.EXTRA_STATUS, status)
        }
        InstallResultReceiver().onReceive(context, intent)
    }

    private class FakeInstalledApps(
        private val values: MutableMap<String, InstalledApp> = mutableMapOf(),
    ) : InstalledAppRepository(ApplicationProvider.getApplicationContext()) {
        override fun get(packageId: String): InstalledApp? = values[packageId]
    }

    private class FakeArchiveReader(context: Context) : ApkArchiveReader(context) {
        override fun read(apkFile: File): ApkMetadata? = null
    }

    private class FakeInstaller(
        private val commitFailure: IOException? = null,
    ) : InstallRepository(ApplicationProvider.getApplicationContext()) {
        val abandoned = mutableListOf<Int>()

        override fun install(
            apkFile: File,
            label: String,
            requestCode: Int,
            onSessionCreated: (Int) -> Unit,
        ): Result<Unit> {
            onSessionCreated(SESSION_ID)
            return commitFailure?.let { Result.failure(it) } ?: Result.success(Unit)
        }

        override fun abandonSession(sessionId: Int) {
            abandoned += sessionId
        }

        companion object {
            const val SESSION_ID = 77
        }
    }

    private object FakeEtagStore : GitHubClient.EtagStore {
        override fun etagFor(path: String): String? = null
        override fun save(path: String, etag: String?, body: String) = Unit
        override fun cachedBody(path: String): String? = null
    }
}
