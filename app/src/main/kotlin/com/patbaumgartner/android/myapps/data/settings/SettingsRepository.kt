package com.patbaumgartner.android.myapps.data.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.patbaumgartner.android.myapps.domain.model.Channel
import com.patbaumgartner.android.myapps.domain.trust.TrustRegistry

/**
 * Thin SharedPreferences wrapper. All keys are prefixed; nothing here is security-sensitive
 * (the trust registry is bundled code, never preferences).
 */
class SettingsRepository(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun channelFor(repo: String): Channel =
        if (prefs.getBoolean("channel.$repo.snapshot", false)) Channel.SNAPSHOT else Channel.STABLE

    fun setChannel(repo: String, channel: Channel) {
        prefs.edit { putBoolean("channel.$repo.snapshot", channel == Channel.SNAPSHOT) }
    }

    /** Fingerprint of the last candidate whose installation was actually confirmed. */
    fun lastOfferedFingerprint(repo: String): String? = prefs.getString("offered.$repo", null)

    fun setLastOfferedFingerprint(repo: String, fingerprint: String) {
        prefs.edit { putString("offered.$repo", fingerprint) }
    }

    fun lastCheckAt(repo: String): Long = prefs.getLong("checked.$repo", 0L)

    fun setLastCheckAt(repo: String, timestamp: Long) {
        prefs.edit { putLong("checked.$repo", timestamp) }
    }

    var backgroundChecksEnabled: Boolean
        get() = prefs.getBoolean("bg.enabled", false)
        set(value) = prefs.edit { putBoolean("bg.enabled", value) }

    var notificationsEnabled: Boolean
        get() = prefs.getBoolean("notifications.enabled", true)
        set(value) = prefs.edit { putBoolean("notifications.enabled", value) }

    /** ETag cache for GitHub API GETs, keyed by request path. */
    fun etagFor(path: String): String? = prefs.getString("etag.$path", null)

    fun setEtag(path: String, etag: String?, body: String) {
        prefs.edit {
            putString("etag.$path", etag)
            putString("etagbody.$path", body)
        }
    }

    fun cachedBody(path: String): String? = prefs.getString("etagbody.$path", null)

    /** One bounded record per approved repository, persisted before its session is committed. */
    data class PendingInstall(
        val repo: String,
        val expectedVersionCode: Long,
        val apkFileName: String,
        val fingerprint: String = "",
        val requestCode: Int = -1,
        val sessionId: Int = -1,
        val failureMessage: String? = null,
    )

    fun pendingInstall(repo: String): PendingInstall? = synchronized(PENDING_LOCK) { readPending(repo) }

    fun pendingInstalls(): List<PendingInstall> = synchronized(PENDING_LOCK) {
        TrustRegistry.apps.mapNotNull { readPending(it.repo) }
    }

    fun pendingInstallForRequestCode(requestCode: Int): PendingInstall? =
        pendingInstalls().firstOrNull { it.requestCode == requestCode }

    fun savePendingInstall(value: PendingInstall): Boolean = synchronized(PENDING_LOCK) {
        require(TrustRegistry.findByRepo(value.repo) != null) { "unapproved repository: ${value.repo}" }
        writePending(value)
    }

    /** Records the system session before commit; a stale callback cannot replace a newer attempt. */
    fun updatePendingSession(repo: String, requestCode: Int, sessionId: Int): Boolean = synchronized(PENDING_LOCK) {
        val current = readPending(repo)
        if (current == null || current.requestCode != requestCode) return@synchronized false
        writePending(current.copy(sessionId = sessionId, failureMessage = null))
    }

    fun recordPendingFailure(repo: String, message: String?): Boolean = synchronized(PENDING_LOCK) {
        val current = readPending(repo) ?: return@synchronized false
        writePending(current.copy(failureMessage = message))
    }

    /** Terminal results are retained for restart recovery and never treated as successful. */
    fun recordPendingFailure(requestCode: Int, sessionId: Int, message: String?): Boolean = synchronized(PENDING_LOCK) {
        val current = pendingInstalls().firstOrNull { it.requestCode == requestCode }
        if (current == null || current.sessionId != sessionId) return@synchronized false
        writePending(current.copy(failureMessage = message))
    }

    /** A session id, when supplied, prevents a late result from clearing a newer attempt. */
    fun clearPendingInstall(repo: String, sessionId: Int? = null): Boolean = synchronized(PENDING_LOCK) {
        val current = readPending(repo)
        if (current != null && sessionId != null && current.sessionId != sessionId) return@synchronized true
        val editor = prefs.edit()
        pendingKeys(repo).forEach(editor::remove)
        if (prefs.getString(LEGACY_REPO, null) == repo) {
            listOf(LEGACY_REPO, LEGACY_VERSION, LEGACY_APK, "pending.reinstall").forEach(editor::remove)
        }
        editor.commit()
    }

    fun nextInstallRequestCode(): Int = synchronized(PENDING_LOCK) {
        val previous = prefs.getInt(NEXT_REQUEST_CODE, 999)
        var candidate = if (previous == Int.MAX_VALUE) 1000 else previous + 1
        while (pendingInstalls().any { it.requestCode == candidate }) {
            candidate = if (candidate == Int.MAX_VALUE) 1000 else candidate + 1
        }
        check(prefs.edit().putInt(NEXT_REQUEST_CODE, candidate).commit()) { "could not persist install request code" }
        candidate
    }

    /** Compatibility for the former single-record accessor; new code uses the per-repo methods. */
    var pendingInstall: PendingInstall?
        get() = pendingInstalls().firstOrNull()
        set(value) {
            if (value == null) {
                pendingInstalls().forEach { clearPendingInstall(it.repo) }
            } else {
                savePendingInstall(value)
            }
        }

    private fun readPending(repo: String): PendingInstall? {
        if (prefs.contains(pendingKey(repo, VERSION))) {
            return PendingInstall(
                repo = repo,
                expectedVersionCode = prefs.getLong(pendingKey(repo, VERSION), -1L),
                apkFileName = prefs.getString(pendingKey(repo, APK), "").orEmpty(),
                fingerprint = prefs.getString(pendingKey(repo, FINGERPRINT), "").orEmpty(),
                requestCode = prefs.getInt(pendingKey(repo, REQUEST_CODE), -1),
                sessionId = prefs.getInt(pendingKey(repo, SESSION_ID), -1),
                failureMessage = prefs.getString(pendingKey(repo, FAILURE), null),
            )
        }
        if (prefs.getString(LEGACY_REPO, null) != repo) return null
        return PendingInstall(
            repo = repo,
            expectedVersionCode = prefs.getLong(LEGACY_VERSION, -1L),
            apkFileName = prefs.getString(LEGACY_APK, "").orEmpty(),
        )
    }

    private fun writePending(value: PendingInstall): Boolean = prefs.edit()
        .putLong(pendingKey(value.repo, VERSION), value.expectedVersionCode)
        .putString(pendingKey(value.repo, APK), value.apkFileName)
        .putString(pendingKey(value.repo, FINGERPRINT), value.fingerprint)
        .putInt(pendingKey(value.repo, REQUEST_CODE), value.requestCode)
        .putInt(pendingKey(value.repo, SESSION_ID), value.sessionId)
        .putString(pendingKey(value.repo, FAILURE), value.failureMessage)
        .commit()

    private fun pendingKeys(repo: String) = listOf(VERSION, APK, FINGERPRINT, REQUEST_CODE, SESSION_ID, FAILURE)
        .map { pendingKey(repo, it) }

    private fun pendingKey(repo: String, suffix: String) = "pending.v2.$repo.$suffix"

    fun allRepos(): List<String> = TrustRegistry.apps.map { it.repo }

    companion object {
        const val PREFS_NAME = "myapps.settings"
        private const val VERSION = "versionCode"
        private const val APK = "apk"
        private const val FINGERPRINT = "fingerprint"
        private const val REQUEST_CODE = "requestCode"
        private const val SESSION_ID = "sessionId"
        private const val FAILURE = "failure"
        private const val NEXT_REQUEST_CODE = "pending.nextRequestCode"
        private const val LEGACY_REPO = "pending.repo"
        private const val LEGACY_VERSION = "pending.versionCode"
        private const val LEGACY_APK = "pending.apk"
        private val PENDING_LOCK = Any()
    }
}
