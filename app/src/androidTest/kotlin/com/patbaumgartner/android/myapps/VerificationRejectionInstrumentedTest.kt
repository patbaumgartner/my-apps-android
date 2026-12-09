package com.patbaumgartner.android.myapps

import android.content.Context
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.patbaumgartner.android.myapps.data.device.ApkArchiveReader
import com.patbaumgartner.android.myapps.domain.model.ApkSelector
import com.patbaumgartner.android.myapps.domain.model.AssetInfo
import com.patbaumgartner.android.myapps.domain.trust.TrustRegistry
import com.patbaumgartner.android.myapps.domain.verify.ApkMetadata
import com.patbaumgartner.android.myapps.domain.verify.ApkVerifier
import com.patbaumgartner.android.myapps.domain.verify.Checksums
import com.patbaumgartner.android.myapps.domain.verify.VerifyException
import com.patbaumgartner.android.myapps.domain.verify.VerifyFailure
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On-device fault injection for the fail-closed update rules: corrupted downloads,
 * missing/malformed checksum entries, untrusted signers, and incomplete per-ABI
 * split sets. Uses the real installed APK bytes, so the checksum work is genuine.
 */
@RunWith(AndroidJUnit4::class)
class VerificationRejectionInstrumentedTest {
    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private val app = TrustRegistry.self

    private fun ownApk(): File {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        return File(info.applicationInfo!!.sourceDir)
    }

    private fun metadata() = ApkArchiveReader(context).read(ownApk())!!

    /**
     * The checksum tests must not depend on which key signed the build under test
     * (debug key on an emulator, release key in the CI device-test build), so they
     * trust the signer this APK actually has. Signer rejection is tested separately.
     */
    private fun trustingActualSigner(meta: ApkMetadata) =
        app.copy(signerCertSha256 = listOf(meta.signerCertSha256!!))

    @Test
    fun unmodifiedArchivePassesChecksumVerification() {
        val digest = Checksums.sha256Hex(ownApk())
        val meta = metadata()

        val result = ApkVerifier.verify(
            app = trustingActualSigner(meta),
            meta = meta,
            actualSha256 = digest,
            expectedSha256 = digest,
            deviceSdkInt = Build.VERSION.SDK_INT,
            deviceAbis = Build.SUPPORTED_ABIS.toList(),
        )

        assertTrue("unchanged APK must verify: ${result.exceptionOrNull()}", result.isSuccess)
    }

    @Test
    fun corruptedDownloadFailsChecksumVerification() {
        val original = ownApk()
        val expected = Checksums.sha256Hex(original)
        val corrupted = File(context.cacheDir, "corrupted-download.apk")
        val bytes = original.readBytes()
        bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0x01).toByte()
        corrupted.writeBytes(bytes)
        val actual = Checksums.sha256Hex(corrupted)
        assertNotEquals("flipping one byte must change the digest", expected, actual)
        val meta = metadata()

        val result = ApkVerifier.verify(
            app = trustingActualSigner(meta),
            meta = meta,
            actualSha256 = actual,
            expectedSha256 = expected,
            deviceSdkInt = Build.VERSION.SDK_INT,
            deviceAbis = Build.SUPPORTED_ABIS.toList(),
        )

        val error = result.exceptionOrNull()
        assertTrue("expected VerifyException, was $error", error is VerifyException)
        assertEquals(VerifyFailure.CHECKSUM_MISMATCH, (error as VerifyException).failure)
        assertTrue(error.message.orEmpty().contains("SHA-256 does not match SHA256SUMS"))
    }

    @Test
    fun missingChecksumEntryIsRejected() {
        val meta = metadata()

        val result = ApkVerifier.verify(
            app = trustingActualSigner(meta),
            meta = meta,
            actualSha256 = Checksums.sha256Hex(ownApk()),
            expectedSha256 = null,
            deviceSdkInt = Build.VERSION.SDK_INT,
            deviceAbis = Build.SUPPORTED_ABIS.toList(),
        )

        val error = result.exceptionOrNull() as VerifyException
        assertEquals(VerifyFailure.MALFORMED_CHECKSUM_ENTRY, error.failure)
        assertTrue(error.message.orEmpty().contains("SHA256SUMS entry missing or malformed"))
    }

    @Test
    fun untrustedSignerIsRejected() {
        val forged = metadata().copy(signerCertSha256 = "00:11:22:33:44:55:66:77:88:99")

        val result = ApkVerifier.verify(
            app = app,
            meta = forged,
            actualSha256 = Checksums.sha256Hex(ownApk()),
            expectedSha256 = Checksums.sha256Hex(ownApk()),
            deviceSdkInt = Build.VERSION.SDK_INT,
            deviceAbis = Build.SUPPORTED_ABIS.toList(),
        )

        val error = result.exceptionOrNull() as VerifyException
        assertEquals(VerifyFailure.UNTRUSTED_SIGNER, error.failure)
        assertTrue(error.message.orEmpty().contains("signer certificate is not in the trusted lineage"))
    }

    @Test
    fun incompleteSplitSetIsRejectedAndNamesTheMissingAbi() {
        val stringApp = TrustRegistry.findByRepo("string-telephone-android")!!
        val assets = listOf("arm64-v8a", "x86_64", "x86").map { abi ->
            AssetInfo(
                id = 1L,
                name = "string-telephone-snapshot-$abi.apk",
                size = 1L,
                downloadUrl = "https://example.invalid/$abi",
            )
        } + AssetInfo(id = 2L, name = "SHA256SUMS", size = 1L, downloadUrl = "https://example.invalid/sums")

        val result = ApkSelector.select(assets, stringApp, listOf("arm64-v8a"))

        val error = result.exceptionOrNull()
        assertTrue("incomplete split set must be rejected", result.isFailure)
        assertTrue(
            "message should name the missing ABI, was: ${error?.message}",
            error?.message.orEmpty().contains("incomplete split set") &&
                error?.message.orEmpty().contains("armeabi-v7a"),
        )
    }

    @Test
    fun completeSplitSetSelectsTheDeviceAbi() {
        val stringApp = TrustRegistry.findByRepo("string-telephone-android")!!
        val assets = ApkSelector.SUPPORTED_ABIS.map { abi ->
            AssetInfo(
                id = 1L,
                name = "string-telephone-snapshot-$abi.apk",
                size = 1L,
                downloadUrl = "https://example.invalid/$abi",
            )
        } + AssetInfo(id = 2L, name = "SHA256SUMS", size = 1L, downloadUrl = "https://example.invalid/sums")

        val selection = ApkSelector.select(assets, stringApp, listOf("arm64-v8a")).getOrThrow()

        assertEquals("string-telephone-snapshot-arm64-v8a.apk", selection.apk.name)
        assertEquals("SHA256SUMS", selection.checksumsAsset.name)
    }
}
