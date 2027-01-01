package com.patbaumgartner.android.myapps.data

import com.patbaumgartner.android.myapps.data.device.ApkArchiveReader
import com.patbaumgartner.android.myapps.data.device.DeviceInfo
import com.patbaumgartner.android.myapps.data.device.InstalledApp
import com.patbaumgartner.android.myapps.data.device.InstalledAppRepository
import com.patbaumgartner.android.myapps.data.github.GitHubClient
import com.patbaumgartner.android.myapps.data.github.GitHubResult
import com.patbaumgartner.android.myapps.data.install.InstallRepository
import com.patbaumgartner.android.myapps.data.settings.SettingsRepository
import com.patbaumgartner.android.myapps.domain.github.ReleaseParser
import com.patbaumgartner.android.myapps.domain.model.ApkSelector
import com.patbaumgartner.android.myapps.domain.model.Channel
import com.patbaumgartner.android.myapps.domain.model.ReleaseInfo
import com.patbaumgartner.android.myapps.domain.model.UpdateDecision
import com.patbaumgartner.android.myapps.domain.trust.ApprovedApp
import com.patbaumgartner.android.myapps.domain.trust.TrustRegistry
import com.patbaumgartner.android.myapps.domain.verify.ApkVerifier
import com.patbaumgartner.android.myapps.domain.verify.Checksums
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Outcome of a single app update check. */
sealed interface CheckOutcome {
    data class UpdateAvailable(
        val release: ReleaseInfo,
        val selection: ApkSelector.Selection,
        val fingerprint: String,
        /** True when this Snapshot→Stable offer needs manual action and a data-loss warning. */
        val requiresManualAction: Boolean = false,
    ) : CheckOutcome

    data class NotInstalled(val release: ReleaseInfo, val selection: ApkSelector.Selection, val fingerprint: String) :
        CheckOutcome

    data class UpToDate(val release: ReleaseInfo?) : CheckOutcome
    data class Unchanged(val release: ReleaseInfo, val fingerprint: String) : CheckOutcome
    data class SignatureConflict(val installedFingerprint: String) : CheckOutcome
    data class Failed(val message: String) : CheckOutcome
}

/** Checks one approved app on its configured channel without weakening signer verification. */
class UpdateChecker(
    private val gitHub: GitHubClient,
    private val settings: SettingsRepository,
) {
    suspend fun check(
        app: ApprovedApp,
        installed: InstalledApp?,
        installedArchiveSha256: String? = null,
    ): CheckOutcome = withContext(Dispatchers.IO) {
        if (installed != null && !ApkVerifier.isTrustedSigner(app, installed.signerCertSha256)) {
            return@withContext CheckOutcome.SignatureConflict(installed.signerCertSha256)
        }
        val channel = settings.channelFor(app.repo)
        val tag = if (channel == Channel.SNAPSHOT) SNAPSHOT_TAG else null
        val gh = if (tag == null) {
            gitHub.latestRelease(app.owner, app.repo)
        } else {
            gitHub.releaseByTag(app.owner, app.repo, tag)
        }
        val release = when (gh) {
            is GitHubResult.Ok -> ReleaseParser.parse(gh.value, channel).getOrElse {
                return@withContext CheckOutcome.Failed(it.message ?: "release rejected")
            }

            is GitHubResult.NotModified -> parseCached(gh.cachedBody, channel)
                ?: return@withContext CheckOutcome.Failed("cached release unreadable")

            is GitHubResult.HttpError, is GitHubResult.NetworkError -> {
                // Offline and rate limits retain only the last body that passed JSON and channel validation.
                val cached = gitHub.cachedRelease(app.owner, app.repo, tag)
                if (cached != null) {
                    parseCached(cached, channel)
                        ?: return@withContext CheckOutcome.Failed("cached release unreadable")
                } else {
                    val message = when (gh) {
                        is GitHubResult.HttpError ->
                            if (gh.rateLimited) RATE_LIMIT_MESSAGE else "GitHub returned HTTP ${gh.code}"

                        is GitHubResult.NetworkError -> gh.message
                        else -> "GitHub request failed"
                    }
                    return@withContext CheckOutcome.Failed(message)
                }
            }
        }
        if (release.assets.isEmpty()) return@withContext CheckOutcome.Failed("release ${release.tag} has no assets")

        val selection = ApkSelector.select(release.assets, app, DeviceInfo.supportedAbis).getOrElse {
            return@withContext CheckOutcome.Failed(it.message ?: "no installable APK in release")
        }
        val fingerprint = UpdateDecision.candidateFingerprint(release, selection.apk.id)
        settings.setLastCheckAt(app.repo, System.currentTimeMillis())
        // Tags are hints only. A new fingerprint reaches the archive check even when its tag
        // is not newer, so a malformed release tag cannot hide an archive-newer valid update.
        val stableRelease = !release.prerelease
        val candidateVersionCode = if (stableRelease) {
            val fromTag = UpdateDecision.versionCodeFromTag(release.tag)
            if (fromTag == null) {
                // Malformed stable tag: offer a failed result with a clear message
                return@withContext CheckOutcome.Failed("Release tag is not a valid vX.Y.Z format: ${release.tag}")
            }
            fromTag
        } else null
        // Identity check before downloading: when the installed archive is byte-identical to
        // this release's selected APK (same SHA-256 as its SHA256SUMS entry), the device
        // already runs this verified build — the signer was checked above, so there is
        // nothing to offer and nothing to download. A genuinely new release publishes new
        // bytes, hence a new checksum, and still reaches the normal offer flow below.
        if (installed != null && installedArchiveSha256 != null &&
            expectedSha256Of(gitHub, selection) == installedArchiveSha256
        ) {
            return@withContext CheckOutcome.UpToDate(release)
        }
        val requiresManualAction = stableRelease && installed != null &&
            UpdateDecision.isSnapshotInstalled(installed.versionCode, installed.versionName)
        when (UpdateDecision.shouldOffer(installed?.versionCode, settings.lastOfferedFingerprint(app.repo), fingerprint, candidateVersionCode, installed?.versionName)) {
            UpdateDecision.Offer.SKIP_UNCHANGED -> CheckOutcome.Unchanged(release, fingerprint)
            UpdateDecision.Offer.NO_UPDATE -> CheckOutcome.UpToDate(release)
            UpdateDecision.Offer.YES -> if (installed == null) {
                CheckOutcome.NotInstalled(release, selection, fingerprint)
            } else {
                CheckOutcome.UpdateAvailable(release, selection, fingerprint, requiresManualAction)
            }
        }
    }

    private fun parseCached(body: String, channel: Channel): ReleaseInfo? = runCatching {
        ReleaseParser.parse(gitHub.parseRelease(body), channel).getOrThrow()
    }.getOrNull()

    /**
     * Expected SHA-256 of the selected APK from the release's SHA256SUMS asset, or null on
     * any fetch or parse failure. Null keeps the caller on the normal offer flow: download
     * time verification is unchanged and still fail-closed.
     */
    private fun expectedSha256Of(gitHub: GitHubClient, selection: ApkSelector.Selection): String? {
        val file = runCatching { File.createTempFile("myapps-checksums", ".txt") }.getOrNull() ?: return null
        try {
            gitHub.downloadBounded(
                selection.checksumsAsset.downloadUrl,
                file,
                selection.checksumsAsset.size,
                GitHubClient.MAX_CHECKSUM_BYTES,
            ) { _, _ -> }.onFailure { return null }
            return ApkSelector.expectedSha256(file.readText(), selection.apk.name)
        } catch (_: Exception) {
            return null
        } finally {
            file.delete()
        }
    }

    companion object {
        const val SNAPSHOT_TAG = "snapshot"
        const val RATE_LIMIT_MESSAGE = "GitHub API rate limit reached — try again later"
    }
}

/** Result of downloading, verifying and classifying an APK for installation or manual action. */
sealed interface PipelineResult {
    data class ReadyToInstall(val apkFile: File, val archiveVersionCode: Long) : PipelineResult
    data class ManualActionRequired(val archiveVersionCode: Long) : PipelineResult
    data class NoUpdate(val archiveVersionCode: Long, val installedVersionCode: Long) : PipelineResult
    data class Failed(val message: String) : PipelineResult
}

sealed interface PendingRecovery {
    data class Success(val repo: String, val installedVersionCode: Long) : PendingRecovery
    data class Retry(val repo: String, val message: String) : PendingRecovery
}

/** Downloads, verifies and stages verified APKs; only confirmed installs become unchanged. */
class UpdatePipeline(
    private val context: android.content.Context,
    private val gitHub: GitHubClient,
    private val settings: SettingsRepository,
    private val installedApps: InstalledAppRepository,
    private val archiveReader: ApkArchiveReader,
    private val installer: InstallRepository,
) {
    suspend fun downloadVerifyAndStage(
        app: ApprovedApp,
        release: ReleaseInfo,
        selection: ApkSelector.Selection,
        onProgress: (Long, Long) -> Unit,
    ): PipelineResult = downloadVerifyAndStageIfCurrent(app, release, selection, { true }, onProgress)

    /** A superseded UI operation may finish I/O, but cannot publish stale pending metadata. */
    suspend fun downloadVerifyAndStageIfCurrent(
        app: ApprovedApp,
        release: ReleaseInfo,
        selection: ApkSelector.Selection,
        isCurrent: () -> Boolean,
        onProgress: (Long, Long) -> Unit,
    ): PipelineResult = downloadVerifyAndStageIfCurrentWithHook(app, release, selection, isCurrent, onProgress, beforePublish = {})

    /** Test seam for the exact instant before pending state is published. */
    suspend fun downloadVerifyAndStageIfCurrentWithHook(
        app: ApprovedApp,
        release: ReleaseInfo,
        selection: ApkSelector.Selection,
        isCurrent: () -> Boolean,
        onProgress: (Long, Long) -> Unit,
        beforePublish: () -> Unit,
    ): PipelineResult = withContext(Dispatchers.IO) {
        repositoryLocks.getOrPut(app.repo) { Mutex() }.withLock {
            var operationDirectory: File? = null
            try {
                if (!isCurrent()) return@withLock PipelineResult.Failed("operation superseded")
                val repositoryDirectory = File(File(context.cacheDir, "apks"), app.repo)
                cleanupAbandonedOperations(app.repo)
                val operation = File(repositoryDirectory, ".operation-${UUID.randomUUID()}")
                if (!operation.mkdirs()) return@withLock PipelineResult.Failed("could not create staging directory")
                operationDirectory = operation

                val checksumsFile = File(operation, "SHA256SUMS")
                gitHub.downloadBounded(
                    selection.checksumsAsset.downloadUrl,
                    checksumsFile,
                    selection.checksumsAsset.size,
                    GitHubClient.MAX_CHECKSUM_BYTES,
                ) { _, _ -> }.getOrElse {
                    return@withLock PipelineResult.Failed("could not download SHA256SUMS: ${it.message}")
                }
                val expectedSha256 = ApkSelector.expectedSha256(checksumsFile.readText(), selection.apk.name)
                    ?: return@withLock PipelineResult.Failed("SHA256SUMS has no entry for ${selection.apk.name}")

                val downloadedApk = stagingChild(operation, selection.apk.name)
                gitHub.downloadBounded(
                    selection.apk.downloadUrl,
                    downloadedApk,
                    selection.apk.size,
                    GitHubClient.DEFAULT_MAX_DOWNLOAD_BYTES,
                    onProgress,
                ).getOrElse { return@withLock PipelineResult.Failed("download failed: ${it.message}") }

                val actualSha256 = Checksums.sha256Hex(downloadedApk)
                val meta = archiveReader.read(downloadedApk)
                    ?: return@withLock PipelineResult.Failed("could not read APK archive")
                ApkVerifier.verify(
                    app = app,
                    meta = meta,
                    actualSha256 = actualSha256,
                    expectedSha256 = expectedSha256,
                    deviceSdkInt = DeviceInfo.sdkInt,
                    deviceAbis = DeviceInfo.supportedAbis,
                ).getOrElse { return@withLock PipelineResult.Failed(it.message ?: "verification failed") }

                val installed = installedApps.get(app.packageId)
                val stableRelease = !release.prerelease
                when (UpdateDecision.afterDownload(installed?.versionCode, meta.versionCode, stableRelease, installed?.versionName)) {
                    UpdateDecision.Install.NO_UPDATE -> PipelineResult.NoUpdate(
                        meta.versionCode,
                        installed?.versionCode ?: meta.versionCode,
                    )

                    UpdateDecision.Install.MANUAL_ACTION_REQUIRED ->
                        PipelineResult.ManualActionRequired(meta.versionCode)

                    UpdateDecision.Install.PROCEED -> withPublicationLock(app.repo) {
                        beforePublish()
                        if (!isCurrent()) return@withPublicationLock PipelineResult.Failed("operation superseded")
                        val stagedApk = stagingChild(repositoryDirectory, selection.apk.name)
                        Files.move(
                            downloadedApk.toPath(),
                            stagedApk.toPath(),
                            StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING,
                        )
                        val pending = SettingsRepository.PendingInstall(
                            repo = app.repo,
                            expectedVersionCode = meta.versionCode,
                            apkFileName = stagedApk.name,
                            fingerprint = UpdateDecision.candidateFingerprint(release, selection.apk.id),
                        )
                        if (!settings.savePendingInstall(pending)) {
                            return@withPublicationLock PipelineResult.Failed("could not persist staged install")
                        }
                        PipelineResult.ReadyToInstall(stagedApk, meta.versionCode)
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                PipelineResult.Failed("staging failed: ${error.message ?: error::class.simpleName}")
            } finally {
                operationDirectory?.deleteRecursively()
            }
        }
    }

    /** Abandons a superseded system session without uninstalling or deleting application data. */
    fun abandonPendingInstall(repo: String) = withPublicationLock(repo) {
        val pending = settings.pendingInstall(repo) ?: return@withPublicationLock
        if (pending.sessionId >= 0) installer.abandonSession(pending.sessionId)
        settings.clearPendingInstall(repo)
    }

    internal inline fun <T> withPublicationLock(repo: String, block: () -> T): T =
        synchronized(publicationLocks.getOrPut(repo) { Any() }, block)

    /** Persists request/session identity before commit and retains failures for a visible retry. */
    fun requestInstall(app: ApprovedApp, apkFile: File, requestCode: Int): Result<Unit> {
        val staged = settings.pendingInstall(app.repo)
        if (staged == null || staged.apkFileName != apkFile.name) {
            return Result.failure(IllegalStateException("verified staged APK is missing"))
        }
        if (staged.sessionId >= 0) installer.abandonSession(staged.sessionId)
        val pending = staged.copy(requestCode = requestCode, sessionId = -1, failureMessage = null)
        if (!settings.savePendingInstall(pending)) {
            return Result.failure(IllegalStateException("could not persist install request"))
        }
        return installer.install(apkFile, app.displayName, requestCode) { sessionId ->
            check(settings.updatePendingSession(app.repo, requestCode, sessionId)) {
                "could not persist install session"
            }
        }.onFailure { settings.recordPendingFailure(app.repo, it.message) }
    }

    /** Deletes staged APK for a repository when reaching a terminal state (installed/failed/cancelled). */
    fun deleteStagedApk(repo: String, apkFileName: String) {
        val staged = File(File(context.cacheDir, "apks"), "$repo/$apkFileName")
        if (staged.exists()) {
            staged.delete()
        }
    }

    /** Successful versions reconcile; every other old session is abandoned and offered again. */
    fun reconcilePendingInstalls(): List<PendingRecovery> {
        cleanupAbandonedOperations()
        return settings.pendingInstalls().map { pending ->
            val app = TrustRegistry.findByRepo(pending.repo)
            val installed = app?.let { installedApps.get(it.packageId) }
            if (app != null && installed != null && pending.expectedVersionCode > 0 &&
                installed.versionCode >= pending.expectedVersionCode &&
                ApkVerifier.isTrustedSigner(app, installed.signerCertSha256)
            ) {
                if (pending.fingerprint.isNotEmpty()) settings.setLastOfferedFingerprint(app.repo, pending.fingerprint)
                settings.clearPendingInstall(app.repo, pending.sessionId.takeIf { it >= 0 })
                PendingRecovery.Success(app.repo, installed.versionCode)
            } else {
                if (pending.sessionId >= 0) installer.abandonSession(pending.sessionId)
                settings.clearPendingInstall(pending.repo)
                PendingRecovery.Retry(
                    pending.repo,
                    pending.failureMessage?.let { "$it. Retry the install." }
                        ?: "Previous install did not complete. Retry the install.",
                )
            }
        }
    }

    private fun cleanupAbandonedOperations(repo: String? = null) {
        val root = File(context.cacheDir, "apks")
        val repositories = if (repo == null) {
            root.listFiles().orEmpty().filter { it.isDirectory }
        } else {
            listOf(File(root, repo))
        }
        repositories.forEach { repository ->
            repository.listFiles().orEmpty()
                .filter { it.isDirectory && it.name.startsWith(".operation-") }
                .forEach { operation ->
                    check(operation.deleteRecursively()) { "could not remove abandoned staging: ${operation.name}" }
                }
        }
    }

    private fun stagingChild(parent: File, name: String): File {
        require(name.matches(Regex("[a-z0-9][a-z0-9._-]*\\.apk", RegexOption.IGNORE_CASE))) {
            "APK asset name must be a plain filename"
        }
        val canonicalParent = parent.canonicalFile
        val child = File(canonicalParent, name).canonicalFile
        require(child.path.startsWith(canonicalParent.path + File.separator)) { "APK asset escapes staging directory" }
        return child
    }

    /** Compatibility with the former single-record recovery API. */
    fun reconcilePendingInstall(): Pair<String, Long>? = reconcilePendingInstalls()
        .filterIsInstance<PendingRecovery.Success>()
        .firstOrNull()
        ?.let { it.repo to it.installedVersionCode }

    companion object {
        private val repositoryLocks = ConcurrentHashMap<String, Mutex>()
        private val publicationLocks = ConcurrentHashMap<String, Any>()
    }
}
