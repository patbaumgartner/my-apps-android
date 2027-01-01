package com.patbaumgartner.android.myapps.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.patbaumgartner.android.myapps.R
import com.patbaumgartner.android.myapps.data.CheckOutcome
import com.patbaumgartner.android.myapps.data.PendingRecovery
import com.patbaumgartner.android.myapps.data.PipelineResult
import com.patbaumgartner.android.myapps.data.UpdateChecker
import com.patbaumgartner.android.myapps.data.UpdatePipeline
import com.patbaumgartner.android.myapps.data.device.ApkArchiveReader
import com.patbaumgartner.android.myapps.data.device.DeviceInfo
import com.patbaumgartner.android.myapps.data.device.InstalledApp
import com.patbaumgartner.android.myapps.data.device.InstalledAppRepository
import com.patbaumgartner.android.myapps.data.github.GitHubClient
import com.patbaumgartner.android.myapps.data.install.InstallRepository
import com.patbaumgartner.android.myapps.data.install.InstallResultReceiver
import com.patbaumgartner.android.myapps.data.notify.Notifier
import com.patbaumgartner.android.myapps.data.settings.SettingsRepository
import com.patbaumgartner.android.myapps.data.work.UpdateCheckWorker
import com.patbaumgartner.android.myapps.domain.model.ApkSelector
import com.patbaumgartner.android.myapps.domain.model.Channel
import com.patbaumgartner.android.myapps.domain.model.ReleaseInfo
import com.patbaumgartner.android.myapps.domain.trust.ApprovedApp
import com.patbaumgartner.android.myapps.domain.trust.TrustRegistry
import com.patbaumgartner.android.myapps.domain.verify.ApkVerifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

enum class AppStatus {
    IDLE,
    CHECKING,
    NOT_INSTALLED,
    UPDATE_AVAILABLE,
    UP_TO_DATE,
    UNCHANGED,
    DOWNLOADING,
    MANUAL_ACTION_REQUIRED,
    INSTALLING,
    INSTALL_FAILED,
    CHECK_FAILED,
    SIGNATURE_CONFLICT,
}

data class AppUiState(
    val app: ApprovedApp,
    val installed: InstalledApp?,
    val channel: Channel,
    val status: AppStatus,
    val release: ReleaseInfo? = null,
    val selection: ApkSelector.Selection? = null,
    val fingerprint: String? = null,
    /** True when Snapshot→Stable requires manual action and an explicit data-loss warning. */
    val requiresManualAction: Boolean = false,
    val progressBytes: Long = 0,
    val totalBytes: Long = -1,
    val message: String? = null,
)

data class DiscoveredRepo(val name: String, val description: String?)

internal class RepoOperationGenerations {
    private val values = ConcurrentHashMap<String, Long>()

    fun next(repo: String): Long {
        val next = (values[repo] ?: 0L) + 1L
        values[repo] = next
        return next
    }

    fun isCurrent(repo: String, generation: Long): Boolean = values[repo] == generation
}

class MyAppsViewModel(application: Application) : AndroidViewModel(application) {

    private val settings = SettingsRepository(application)
    private val gitHub = GitHubClient(object : GitHubClient.EtagStore {
        override fun etagFor(path: String): String? = settings.etagFor(path)
        override fun save(path: String, etag: String?, body: String) = settings.setEtag(path, etag, body)
        override fun cachedBody(path: String): String? = settings.cachedBody(path)
    })
    private val installedApps = InstalledAppRepository(application)
    private val installer = InstallRepository(application)
    private val checker = UpdateChecker(gitHub, settings)
    private val pipeline = UpdatePipeline(
        application, gitHub, settings, installedApps, ApkArchiveReader(application), installer,
    )
    private val notifier = Notifier(application)

    private val _apps = MutableStateFlow(
        TrustRegistry.apps.associate { it.repo to AppUiState(it, installedApps.get(it.packageId), settings.channelFor(it.repo), AppStatus.IDLE) },
    )
    val apps: StateFlow<Map<String, AppUiState>> = _apps.asStateFlow()

    private val _discovered = MutableStateFlow<List<DiscoveredRepo>>(emptyList())
    val discovered: StateFlow<List<DiscoveredRepo>> = _discovered.asStateFlow()

    private val _globalMessage = MutableStateFlow<String?>(null)
    val globalMessage: StateFlow<String?> = _globalMessage.asStateFlow()

    private val _canInstallUnknown = MutableStateFlow(installer.canRequestPackageInstalls())
    val canInstallUnknown: StateFlow<Boolean> = _canInstallUnknown.asStateFlow()

    val backgroundChecksEnabled: StateFlow<Boolean> = MutableStateFlow(settings.backgroundChecksEnabled)
    val notificationsEnabled: StateFlow<Boolean> = MutableStateFlow(settings.notificationsEnabled)

    private val generations = RepoOperationGenerations()
    private val recoveryMessages = mutableMapOf<String, String>()

    init {
        InstallResultReceiver.listener = InstallResultReceiver.Listener { code, status, message ->
            val pending = settings.pendingInstallForRequestCode(code) ?: return@Listener
            onInstallResult(pending.repo, code, status, message)
        }
        // Reconcile every repository; a self-update replaces this process before it can show a result.
        viewModelScope.launch {
            pipeline.reconcilePendingInstalls().forEach { recovery ->
                when (recovery) {
                    is PendingRecovery.Success -> {
                        val app = TrustRegistry.findByRepo(recovery.repo)
                        if (app != null && settings.notificationsEnabled) notifier.notifyAppUpdated(app.displayName)
                        if (recovery.repo == TrustRegistry.SELF_REPO) {
                            _globalMessage.value = getApplication<Application>().getString(R.string.update_self_success)
                        }
                    }

                    is PendingRecovery.Retry ->
                        recoveryMessages[recovery.repo] = recovery.message
                }
            }
            refreshAll()
        }
    }

    fun refreshAll() {
        TrustRegistry.apps.forEach { app -> refreshOne(app.repo) }
        discoverRepos()
    }

    fun refreshOne(repo: String) {
        val state = _apps.value[repo] ?: return
        val generation = nextGeneration(repo)
        viewModelScope.launch {
            updateState(repo, generation) {
                it.copy(status = AppStatus.CHECKING, message = null, requiresManualAction = false)
            }
            val installed = withContext(Dispatchers.IO) { installedApps.get(state.app.packageId) }
            val installedArchiveSha256 = installed?.let {
                withContext(Dispatchers.IO) { installedApps.archiveSha256(state.app.packageId) }
            }
            when (val outcome = checker.check(state.app, installed, installedArchiveSha256)) {
                is CheckOutcome.UpdateAvailable -> updateState(repo, generation) {
                    val recovery = recoveryMessages[repo]
                    it.copy(
                        installed = installed,
                        status = when {
                            recovery != null -> AppStatus.INSTALL_FAILED
                            outcome.requiresManualAction -> AppStatus.MANUAL_ACTION_REQUIRED
                            else -> AppStatus.UPDATE_AVAILABLE
                        },
                        release = outcome.release,
                        selection = outcome.selection,
                        fingerprint = outcome.fingerprint,
                        requiresManualAction = outcome.requiresManualAction,
                        message = recovery ?: if (outcome.requiresManualAction) {
                            getApplication<Application>().getString(R.string.update_reinstall_hint)
                        } else {
                            null
                        },
                    )
                }

                is CheckOutcome.NotInstalled -> updateState(repo, generation) {
                    val recovery = recoveryMessages[repo]
                    it.copy(
                        installed = null,
                        status = if (recovery == null) AppStatus.NOT_INSTALLED else AppStatus.INSTALL_FAILED,
                        release = outcome.release,
                        selection = outcome.selection,
                        fingerprint = outcome.fingerprint,
                        message = recovery,
                    )
                }

                is CheckOutcome.UpToDate -> updateState(repo, generation) {
                    it.copy(installed = installed, status = AppStatus.UP_TO_DATE, release = outcome.release, message = null)
                }

                is CheckOutcome.Unchanged -> updateState(repo, generation) {
                    it.copy(installed = installed, status = AppStatus.UNCHANGED, release = outcome.release, message = null)
                }

                is CheckOutcome.SignatureConflict -> updateState(repo, generation) {
                    it.copy(
                        installed = installed,
                        status = AppStatus.SIGNATURE_CONFLICT,
                        release = null,
                        selection = null,
                        fingerprint = null,
                        requiresManualAction = false,
                        message = getApplication<Application>().getString(R.string.signature_conflict_hint),
                    )
                }

                is CheckOutcome.Failed -> updateState(repo, generation) {
                    it.copy(installed = installed, status = AppStatus.CHECK_FAILED, message = outcome.message)
                }
            }
        }
    }

    /** Downloads and verifies a normal upgrade; Snapshot→Stable stays manual-only. */
    fun install(repo: String) {
        val state = _apps.value[repo] ?: return
        if (state.status == AppStatus.MANUAL_ACTION_REQUIRED) return
        startVerifiedDownload(repo, state)
    }

    /** Tag-indicated downgrades are checked against the archive before any install decision. */
    fun verifyManualCandidate(repo: String) {
        val state = _apps.value[repo] ?: return
        if (state.status != AppStatus.MANUAL_ACTION_REQUIRED) return
        startVerifiedDownload(repo, state)
    }

    private fun startVerifiedDownload(repo: String, state: AppUiState) {
        val selection = state.selection ?: return
        val release = state.release ?: return
        val generation = nextGeneration(repo)
        recoveryMessages.remove(repo)
        viewModelScope.launch {
            updateState(repo, generation) {
                it.copy(status = AppStatus.DOWNLOADING, message = null, progressBytes = 0, totalBytes = selection.apk.size)
            }
            when (val result = pipeline.downloadVerifyAndStageIfCurrent(
                state.app,
                release,
                selection,
                { generations.isCurrent(repo, generation) },
            ) { done, total ->
                updateState(repo, generation) { s -> s.copy(progressBytes = done, totalBytes = total) }
            }) {
                is PipelineResult.Failed -> updateState(repo, generation) {
                    it.copy(status = AppStatus.INSTALL_FAILED, message = result.message)
                }

                is PipelineResult.NoUpdate -> {
                    // The verified archive is not newer than the installed build: remember
                    // this candidate so later checks stop offering the same release object.
                    // A genuinely new release publishes new bytes and is still offered.
                    if (!state.fingerprint.isNullOrEmpty()) {
                        settings.setLastOfferedFingerprint(repo, state.fingerprint)
                    }
                    updateState(repo, generation) {
                        it.copy(
                            status = AppStatus.UP_TO_DATE,
                            message = getApplication<Application>().getString(R.string.update_already_up_to_date),
                        )
                    }
                }

                is PipelineResult.ManualActionRequired -> updateState(repo, generation) {
                    it.copy(
                        status = AppStatus.MANUAL_ACTION_REQUIRED,
                        requiresManualAction = true,
                        message = getApplication<Application>().getString(R.string.update_reinstall_hint),
                    )
                }

                is PipelineResult.ReadyToInstall -> {
                    updateState(repo, generation) { it.copy(status = AppStatus.INSTALLING) }
                    withContext(Dispatchers.IO) { requestInstall(repo, result.apkFile, generation) }
                }
            }
        }
    }

    /** Hands a verified APK to the system installer (user approves in the system UI). */
    private suspend fun requestInstall(repo: String, apkFile: File, generation: Long) {
        if (!generations.isCurrent(repo, generation)) return
        val app = _apps.value[repo]?.app ?: return
        val code = runCatching { settings.nextInstallRequestCode() }.getOrElse { error ->
            updateState(repo) { it.copy(status = AppStatus.INSTALL_FAILED, message = error.message) }
            return
        }
        pipeline.requestInstall(app, apkFile, code).onFailure { error ->
            updateState(repo) { it.copy(status = AppStatus.INSTALL_FAILED, message = error.message) }
        }
    }

    private fun onInstallResult(repo: String, requestCode: Int, status: Int, message: String?) {
        viewModelScope.launch {
            if (status == android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION) {
                updateState(repo) { it.copy(status = AppStatus.INSTALLING, message = null) }
                return@launch
            }
            val pending = settings.pendingInstallForRequestCode(requestCode) ?: return@launch
            val app = TrustRegistry.findByRepo(repo) ?: return@launch
            val text = InstallRepository.statusMessage(status, message)
            if (status != android.content.pm.PackageInstaller.STATUS_SUCCESS) {
                // Terminal failure: delete the staged APK and update state
                pipeline.deleteStagedApk(repo, pending.apkFileName)
                updateState(repo) { it.copy(status = AppStatus.INSTALL_FAILED, message = text) }
                return@launch
            }

            val installed = withContext(Dispatchers.IO) { installedApps.get(app.packageId) }
            val confirmed = installed != null && pending.expectedVersionCode > 0 &&
                installed.versionCode >= pending.expectedVersionCode &&
                ApkVerifier.isTrustedSigner(app, installed.signerCertSha256)
            if (!confirmed) {
                val failure = "Install success could not be confirmed on this device. Retry the install."
                pipeline.deleteStagedApk(repo, pending.apkFileName)
                settings.recordPendingFailure(repo, failure)
                updateState(repo) { it.copy(status = AppStatus.INSTALL_FAILED, message = failure) }
                return@launch
            }
            if (pending.fingerprint.isNotEmpty()) settings.setLastOfferedFingerprint(repo, pending.fingerprint)
            settings.clearPendingInstall(repo, pending.sessionId)
            pipeline.deleteStagedApk(repo, pending.apkFileName)
            updateState(repo) { it.copy(status = AppStatus.UP_TO_DATE, message = text) }
            if (repo == TrustRegistry.SELF_REPO) {
                _globalMessage.value = getApplication<Application>().getString(R.string.update_self_success)
            }
            if (settings.notificationsEnabled) notifier.notifyAppUpdated(app.displayName)
            refreshOne(repo)
        }
    }

    fun setChannel(repo: String, channel: Channel) {
        pipeline.withPublicationLock(repo) {
            nextGeneration(repo)
            pipeline.abandonPendingInstall(repo)
        }
        recoveryMessages.remove(repo)
        settings.setChannel(repo, channel)
        updateState(repo) {
            it.copy(
                channel = channel,
                status = AppStatus.IDLE,
                release = null,
                selection = null,
                requiresManualAction = false,
                message = null,
            )
        }
        refreshOne(repo)
    }

    fun setBackgroundChecks(enabled: Boolean) {
        settings.backgroundChecksEnabled = enabled
        (backgroundChecksEnabled as MutableStateFlow).value = enabled
        UpdateCheckWorker.schedule(getApplication(), settings)
    }

    fun setNotificationsEnabled(enabled: Boolean) {
        settings.notificationsEnabled = enabled
        (notificationsEnabled as MutableStateFlow).value = enabled
    }

    fun refreshInstallPermission() {
        _canInstallUnknown.value = installer.canRequestPackageInstalls()
    }

    fun installerSettingsIntent() = installer.settingsIntent()

    fun notifier() = notifier

    fun deviceAbis() = DeviceInfo.supportedAbis

    private fun discoverRepos() {
        viewModelScope.launch {
            when (val result = withContext(Dispatchers.IO) { gitHub.listRepos(TrustRegistry.GITHUB_OWNER) }) {
                is com.patbaumgartner.android.myapps.data.github.GitHubResult.Ok -> _discovered.value =
                    result.value
                        .filter { it.name.endsWith("-android") }
                        .map { DiscoveredRepo(it.name, it.description) }

                else -> Unit // discovery is informational only; failures stay silent here
            }
        }
    }

    private fun nextGeneration(repo: String): Long = generations.next(repo)

    private fun updateState(repo: String, generation: Long? = null, transform: (AppUiState) -> AppUiState) {
        if (generation != null && !generations.isCurrent(repo, generation)) return
        _apps.update { map -> map[repo]?.let { map + (repo to transform(it)) } ?: map }
    }

    override fun onCleared() {
        InstallResultReceiver.listener = null
        super.onCleared()
    }
}
