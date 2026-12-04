package com.patbaumgartner.android.myapps

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.patbaumgartner.android.myapps.data.device.ApkArchiveReader
import com.patbaumgartner.android.myapps.data.device.InstalledAppRepository
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith

/** Real PackageManager checks; version-gated JVM tests cover the API 26/27 flag branch. */
@RunWith(AndroidJUnit4::class)
class DeviceSigningInstrumentedTest {
    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun installedPackageHasReadableSigner() {
        val installed = InstalledAppRepository(context).get(context.packageName)

        assertNotNull(installed)
        assertEquals(context.packageName, installed!!.packageId)
        assertFalse(installed.signerCertSha256.isEmpty())
    }

    @Test
    fun ownApkArchiveHasReadableMetadataAndSigner() {
        val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
        val sourceDir = packageInfo.applicationInfo?.sourceDir
        assertNotNull(sourceDir)

        val metadata = ApkArchiveReader(context).read(File(sourceDir!!))

        assertNotNull(metadata)
        assertEquals(context.packageName, metadata!!.packageId)
        assertFalse(metadata.signerCertSha256.isNullOrEmpty())
    }
}
