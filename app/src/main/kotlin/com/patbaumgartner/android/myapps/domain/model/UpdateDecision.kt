package com.patbaumgartner.android.myapps.domain.model

/**
 * Update logic driven by APK `versionCode`, never by tag names.
 *
 * Two decision points:
 * 1. [shouldOffer] — before downloading: always offer when the app is not installed and
 *    skip a candidate identical to the last successfully installed one. A different
 *    fingerprint is offered even when its tag-derived versionCode is not newer: tags are
 *    only hints, and [afterDownload] must get the chance to accept an archive-newer update
 *    or reject an actual downgrade. The single exception is a stable (`vX.Y.Z`) candidate
 *    while a snapshot is installed: that channel switch remains manual-only (see
 *    [isDowngradeInstall]).
 * 2. [afterDownload] — after the APK is downloaded and verified: install only when the
 *    archive's versionCode is newer than the installed one. A stable release over a
 *    snapshot requires manual action because Android has no supported in-place downgrade
 *    that preserves app data. Every other downgrade is refused.
 */
object UpdateDecision {

    /**
     * Base of snapshot versionCodes (`2_000_000_000 + GITHUB_RUN_NUMBER`, set by the
     * release workflow), so any versionCode at or above this value is a snapshot build.
     * Must stay in sync with the `2000000000` literal in `.github/workflows/release.yml` —
     * `scripts/check-snapshot-base.mjs` enforces that in CI.
     */
    const val SNAPSHOT_VERSION_CODE_BASE = 2_000_000_000L

    /** True when [versionCode] belongs to a snapshot build (`>= [SNAPSHOT_VERSION_CODE_BASE]`). */
    fun isSnapshotVersionCode(versionCode: Long): Boolean = versionCode >= SNAPSHOT_VERSION_CODE_BASE

    /**
     * Identity of a candidate release build: release id + selected asset id + tag.
     * Two checks seeing the same fingerprint are looking at the same unchanged build.
     */
    fun candidateFingerprint(release: ReleaseInfo, apkAssetId: Long): String = "${release.id}:$apkAssetId:${release.tag}"

    enum class Offer {
        /** Present the candidate; normal upgrades install, downgrades require manual action. */
        YES,

        /** Same build as the last one offered while the app was installed; do not re-offer. */
        SKIP_UNCHANGED,

        /** Candidate versionCode is not newer than the installed one; nothing to do. */
        NO_UPDATE,
    }

    /**
     * @param candidateVersionCode versionCode derived from the candidate tag
     *   ([versionCodeFromTag]); `null` when the tag carries no version (e.g. `snapshot`),
     *   in which case only the fingerprint rule applies. A non-null value also marks the
     *   candidate as a stable release, which unlocks the Snapshot→Stable channel switch.
     */
    fun shouldOffer(
        installedVersionCode: Long?,
        lastOfferedFingerprint: String?,
        candidateFingerprint: String,
        candidateVersionCode: Long? = null,
        installedVersionName: String? = null,
    ): Offer {
        if (installedVersionCode == null) return Offer.YES
        val channelSwitch = candidateVersionCode != null && isSnapshotInstalled(installedVersionCode, installedVersionName)
        if (candidateFingerprint == lastOfferedFingerprint) {
            if (!channelSwitch && candidateVersionCode != null && candidateVersionCode <= installedVersionCode) {
                return Offer.NO_UPDATE
            }
            return Offer.SKIP_UNCHANGED
        }
        return Offer.YES
    }

    enum class Install {
        /** The archive is newer or the app is not installed: proceed with a verified install. */
        PROCEED,

        /** Snapshot→Stable would downgrade: show data-loss guidance, never uninstall automatically. */
        MANUAL_ACTION_REQUIRED,

        /** Archive versionCode <= installed and not a channel switch: no update, no downgrade. */
        NO_UPDATE,
    }

    /**
     * @param stableRelease true when the candidate is a stable (`vX.Y.Z`) release, i.e. the
     *   user switched the channel from Snapshot back to Stable. Android has no supported
     *   data-preserving in-place downgrade, so this case requires manual action; every
     *   other older archive is refused.
     */
    fun afterDownload(
        installedVersionCode: Long?,
        archiveVersionCode: Long,
        stableRelease: Boolean = false,
        installedVersionName: String? = null,
    ): Install = when {
        stableRelease && installedVersionCode != null && isSnapshotInstalled(installedVersionCode, installedVersionName) -> Install.MANUAL_ACTION_REQUIRED
        installedVersionCode == null || archiveVersionCode > installedVersionCode -> Install.PROCEED
        else -> Install.NO_UPDATE
    }

    /**
     * True when installing [candidateVersionCode] over [installedVersionCode] is the
     * Snapshot→Stable channel switch: a lower versionCode over an installed snapshot.
     * Android refuses downgrades at install time. The caller must show manual-action
     * guidance and must never uninstall automatically because that erases app data.
     */
    fun isDowngradeInstall(
        installedVersionCode: Long?,
        candidateVersionCode: Long,
        installedVersionName: String? = null,
    ): Boolean = installedVersionCode != null &&
        candidateVersionCode <= installedVersionCode &&
        isSnapshotInstalled(installedVersionCode, installedVersionName)

    /** Version name distinguishes a real snapshot from a stable/debug build with a high code. */
    fun isSnapshotInstalled(versionCode: Long, versionName: String?): Boolean =
        if (versionName.isNullOrBlank()) {
            isSnapshotVersionCode(versionCode)
        } else {
            versionName == "snapshot" || versionName.startsWith("snapshot-")
        }

    /**
     * Derives a display versionCode from a `vX.Y.Z` tag using the ecosystem release
     * scheme (major*10000 + minor*100 + patch), matching the release workflow. Used for
     * pre-filtering and display only; the authoritative comparison always uses the APK's
     * own versionCode.
     */
    fun versionCodeFromTag(tag: String): Long? {
        val match = Regex("^v?(0|[1-9]\\d*)\\.(0|[1-9]\\d*)\\.(0|[1-9]\\d*)$")
            .matchEntire(tag) ?: return null
        val (majorText, minorText, patchText) = match.destructured
        val major = majorText.toLongOrNull() ?: return null
        val minor = minorText.toLongOrNull() ?: return null
        val patch = patchText.toLongOrNull() ?: return null
        if (minor > 99 || patch > 99 || major > (SNAPSHOT_VERSION_CODE_BASE - 1) / 10000) return null
        val versionCode = major * 10000 + minor * 100 + patch
        return versionCode.takeIf { it in 0 until SNAPSHOT_VERSION_CODE_BASE }
    }
}
