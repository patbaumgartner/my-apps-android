package com.patbaumgartner.android.myapps

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import com.patbaumgartner.android.myapps.data.device.InstalledAppRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class DeviceSigningTest {

    @Test
    @Config(sdk = [26, 27])
    fun `legacy packages request and read legacy signatures`() {
        val info = PackageInfo().apply {
            @Suppress("DEPRECATION")
            signatures = arrayOf(Signature(byteArrayOf(1, 2, 3, 4)))
        }

        assertEquals(PackageManager.GET_SIGNATURES, InstalledAppRepository.signingFlags(android.os.Build.VERSION.SDK_INT))
        assertFalse(InstalledAppRepository.signerFingerprint(info).isEmpty())
    }

    @Test
    @Config(sdk = [28, 32])
    fun `pre-33 packages request signing certificates`() {
        assertEquals(
            PackageManager.GET_SIGNING_CERTIFICATES,
            InstalledAppRepository.signingFlags(android.os.Build.VERSION.SDK_INT),
        )
    }

    @Test
    @Config(sdk = [33])
    fun `API 33 PackageInfoFlags keep signing certificates`() {
        assertEquals(
            PackageManager.GET_SIGNING_CERTIFICATES.toLong(),
            InstalledAppRepository.signingFlags(android.os.Build.VERSION.SDK_INT).toLong(),
        )
    }
}
