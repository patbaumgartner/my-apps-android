package com.patbaumgartner.android.myapps

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import com.patbaumgartner.android.myapps.data.PipelineResult
import com.patbaumgartner.android.myapps.data.UpdatePipeline
import com.patbaumgartner.android.myapps.data.device.ApkArchiveReader
import com.patbaumgartner.android.myapps.data.device.InstalledApp
import com.patbaumgartner.android.myapps.data.device.InstalledAppRepository
import com.patbaumgartner.android.myapps.data.github.GitHubClient
import com.patbaumgartner.android.myapps.data.install.InstallRepository
import com.patbaumgartner.android.myapps.data.settings.SettingsRepository
import com.patbaumgartner.android.myapps.domain.model.ApkSelector
import com.patbaumgartner.android.myapps.domain.model.AssetInfo
import com.patbaumgartner.android.myapps.domain.model.ReleaseInfo
import com.patbaumgartner.android.myapps.domain.trust.ApprovedApp
import com.patbaumgartner.android.myapps.domain.trust.TrustRegistry
import com.patbaumgartner.android.myapps.domain.verify.ApkMetadata
import com.patbaumgartner.android.myapps.domain.verify.Checksums
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UpdatePipelineTest {

    private lateinit var context: Context
    private lateinit var settings: SettingsRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(SettingsRepository.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        settings = SettingsRepository(context)
        File(context.cacheDir, "apks").deleteRecursively()
    }

    @Test
    fun `concurrent repositories with same asset name stay namespaced and complete`() = runBlocking {
        val apps = TrustRegistry.apps.take(2)
        val archiveReader = ArchiveReader()
        val pipeline = pipeline(context, clientFor(apps), archiveReader)

        val results = coroutineScope {
            apps.map { app ->
                async(Dispatchers.IO) {
                    pipeline.downloadVerifyAndStage(app, release(app), selection(app)) { _, _ -> }
                }
            }.map { it.await() }
        }

        for ((index, app) in apps.withIndex()) {
            val result = results[index] as PipelineResult.ReadyToInstall
            assertEquals(File(File(context.cacheDir, "apks"), app.repo), result.apkFile.parentFile)
            assertEquals(apkBytes(app, 101).decodeToString(), result.apkFile.readText())
            assertEquals(101L, settings.pendingInstall(app.repo)?.expectedVersionCode)
        }
        assertTrue(File(context.cacheDir, "apks").listFiles().orEmpty().none { it.name.startsWith(".operation-") })
    }

    @Test
    fun `same repository staging is serialized and leaves no operation directories`() = runBlocking {
        val app = TrustRegistry.self
        val archiveReader = ArchiveReader()
        val pipeline = pipeline(context, clientFor(listOf(app)), archiveReader)

        val results = coroutineScope {
            List(2) { index ->
                async(Dispatchers.IO) {
                    pipeline.downloadVerifyAndStage(app, release(app, id = index + 1L), selection(app)) { _, _ -> }
                }
            }.map { it.await() }
        }

        assertTrue(results.all { it is PipelineResult.ReadyToInstall })
        assertEquals(1, archiveReader.maxConcurrentReads.get())
        val repositoryDirectory = File(File(context.cacheDir, "apks"), app.repo)
        assertTrue(repositoryDirectory.listFiles().orEmpty().none { it.name.startsWith(".operation-") })
        assertTrue(repositoryDirectory.resolve("shared.apk").readText().endsWith("|101"))
    }

    @Test
    fun `superseded download cannot publish stale staged metadata`() = runBlocking {
        val app = TrustRegistry.self
        val pipeline = pipeline(context, clientFor(listOf(app)), ArchiveReader())
        var current = true

        val result = pipeline.downloadVerifyAndStageIfCurrent(
            app,
            release(app),
            selection(app),
            { current },
        ) { _, _ -> current = false }

        assertTrue(result is PipelineResult.Failed)
        assertEquals(null, settings.pendingInstall(app.repo))
        assertTrue(!File(File(context.cacheDir, "apks/${app.repo}"), "shared.apk").exists())
        assertNoOperationDirectories()
    }

    @Test
    fun `archive read exception becomes failed result and cleans operation files`() = runBlocking {
        val app = TrustRegistry.self
        val archiveReader = object : ApkArchiveReader(context) {
            override fun read(apkFile: File): ApkMetadata? = throw IOException("archive read failed")
        }
        val pipeline = pipeline(context, clientFor(listOf(app)), archiveReader)

        val result = pipeline.downloadVerifyAndStage(app, release(app), selection(app)) { _, _ -> }

        assertTrue(result is PipelineResult.Failed)
        assertTrue((result as PipelineResult.Failed).message.contains("archive read failed"))
        assertNoOperationDirectories()
    }

    @Test
    fun `hash read exception becomes failed result instead of escaping`() = runBlocking {
        val app = TrustRegistry.self
        val client = clientFor(apps = listOf(app), deleteApkOnDisconnect = true)
        val pipeline = pipeline(context, client, ArchiveReader())

        val result = pipeline.downloadVerifyAndStage(app, release(app), selection(app)) { _, _ -> }

        assertTrue(result is PipelineResult.Failed)
        assertNoOperationDirectories()
    }

    @Test
    fun `storage setup exception becomes failed result`() = runBlocking {
        val app = TrustRegistry.self
        val blockedCache = File(context.cacheDir, "blocked-cache").apply {
            deleteRecursively()
            writeText("not a directory")
        }
        val blockedContext = object : ContextWrapper(context) {
            override fun getCacheDir(): File = blockedCache
        }
        val pipeline = pipeline(blockedContext, clientFor(listOf(app)), ArchiveReader())

        val result = pipeline.downloadVerifyAndStage(app, release(app), selection(app)) { _, _ -> }

        assertTrue(result is PipelineResult.Failed)
    }

    @Test
    fun `channel invalidation during final publication cannot publish stale metadata`() = runBlocking {
        val app = TrustRegistry.self
        val pipeline = pipeline(context, clientFor(listOf(app)), ArchiveReader())
        var current = true

        val result = pipeline.downloadVerifyAndStageIfCurrentWithHook(
            app,
            release(app),
            selection(app),
            { current },
            { _, _ -> },
            beforePublish = {
                pipeline.withPublicationLock(app.repo) {
                    current = false
                    pipeline.abandonPendingInstall(app.repo)
                }
            },
        )

        assertTrue(result is PipelineResult.Failed)
        assertEquals(null, settings.pendingInstall(app.repo))
        assertTrue(!File(context.cacheDir, "apks/${app.repo}/shared.apk").exists())
    }

    @Test
    fun `archive newer stable over snapshot stays manual and never stages an install`() = runBlocking {
        val app = TrustRegistry.self
        val reader = object : ApkArchiveReader(context) {
            override fun read(apkFile: File): ApkMetadata =
                ApkMetadata(app.packageId, 2_000_000_020L, 26, app.signerCertSha256.first())
        }
        val installed = object : InstalledAppRepository(context) {
            override fun get(packageId: String): InstalledApp =
                InstalledApp(app.packageId, "snapshot-test", 2_000_000_010L, app.signerCertSha256.first())
        }
        val pipeline = UpdatePipeline(context, clientFor(listOf(app)), settings, installed, reader, InstallRepository(context))

        val result = pipeline.downloadVerifyAndStage(app, release(app), selection(app)) { _, _ -> }

        assertTrue(result is PipelineResult.ManualActionRequired)
        assertEquals(null, settings.pendingInstall(app.repo))
        assertTrue(!File(context.cacheDir, "apks/${app.repo}/shared.apk").exists())
    }

    @Test
    fun `malformed stable tag cannot bypass snapshot manual handling`() = runBlocking {
        val app = TrustRegistry.self
        val reader = object : ApkArchiveReader(context) {
            override fun read(apkFile: File): ApkMetadata =
                ApkMetadata(app.packageId, 2_000_000_020L, 26, app.signerCertSha256.first())
        }
        val installed = object : InstalledAppRepository(context) {
            override fun get(packageId: String): InstalledApp =
                InstalledApp(app.packageId, "snapshot-test", 2_000_000_010L, app.signerCertSha256.first())
        }
        val pipeline = UpdatePipeline(context, clientFor(listOf(app)), settings, installed, reader, InstallRepository(context))

        val result = pipeline.downloadVerifyAndStage(app, release(app).copy(tag = "release"), selection(app)) { _, _ -> }

        assertTrue(result is PipelineResult.ManualActionRequired)
        assertEquals(null, settings.pendingInstall(app.repo))
    }

    @Test
    fun `traversal asset cannot escape operation or repository directories`() = runBlocking {
        val app = TrustRegistry.self
        val maliciousName = "../../victim/shared.apk"
        val pipeline = pipeline(context, clientFor(listOf(app), apkName = maliciousName), ArchiveReader())

        val result = pipeline.downloadVerifyAndStage(app, release(app), selection(app, maliciousName)) { _, _ -> }

        assertTrue(result is PipelineResult.Failed)
        assertTrue(!File(context.cacheDir, "victim/shared.apk").exists())
        assertTrue(!File(context.cacheDir, "apks/victim/shared.apk").exists())
    }

    @Test
    fun `abandoned operation directories are swept during recovery and staging`() = runBlocking {
        val app = TrustRegistry.self
        val pipeline = pipeline(context, clientFor(listOf(app)), ArchiveReader())
        val abandoned = File(context.cacheDir, "apks/${app.repo}/.operation-abandoned").apply {
            mkdirs()
            resolve("partial.apk").writeText("partial")
        }

        pipeline.reconcilePendingInstalls()
        assertTrue(!abandoned.exists())

        abandoned.mkdirs()
        abandoned.resolve("partial.apk").writeText("partial")
        pipeline.downloadVerifyAndStage(app, release(app), selection(app)) { _, _ -> }
        assertTrue(!abandoned.exists())
    }

    private fun pipeline(context: Context, client: GitHubClient, archiveReader: ApkArchiveReader) = UpdatePipeline(
        context,
        client,
        settings,
        EmptyInstalledApps(),
        archiveReader,
        InstallRepository(context),
    )

    private fun clientFor(
        apps: List<ApprovedApp>,
        deleteApkOnDisconnect: Boolean = false,
        apkName: String = "shared.apk",
    ): GitHubClient {
        val bytesByUrl = mutableMapOf<String, ByteArray>()
        for (app in apps) {
            val apk = apkBytes(app, 101)
            val manifest = "${Checksums.sha256Hex(apk)}  $apkName\n".toByteArray()
            bytesByUrl["https://example.invalid/${app.repo}/shared.apk"] = apk
            bytesByUrl["https://example.invalid/${app.repo}/SHA256SUMS"] = manifest
        }
        return GitHubClient(FakeEtagStore, validateHost = false, connectionFactory = { url ->
            val bytes = bytesByUrl[url] ?: throw IOException("unexpected URL $url")
            FakeConnection(bytes) {
                if (deleteApkOnDisconnect && url.endsWith("/shared.apk")) {
                    File(context.cacheDir, "apks").walkTopDown()
                        .filter { it.name == "shared.apk" }
                        .forEach { it.delete() }
                }
            }
        })
    }

    private fun release(app: ApprovedApp, id: Long = 42) = ReleaseInfo(
        id,
        "v1.0.1",
        "v1.0.1",
        "",
        false,
        "",
        emptyList(),
    )

    private fun selection(app: ApprovedApp, apkName: String = "shared.apk"): ApkSelector.Selection {
        val apk = apkBytes(app, 101)
        val checksums = "${Checksums.sha256Hex(apk)}  $apkName\n".toByteArray()
        return ApkSelector.Selection(
            AssetInfo(7, apkName, apk.size.toLong(), "https://example.invalid/${app.repo}/shared.apk"),
            AssetInfo(8, "SHA256SUMS", checksums.size.toLong(), "https://example.invalid/${app.repo}/SHA256SUMS"),
        )
    }

    private fun apkBytes(app: ApprovedApp, versionCode: Long) = "${app.packageId}|$versionCode".toByteArray()

    private fun assertNoOperationDirectories() {
        val root = File(context.cacheDir, "apks")
        val operations = root.walkTopDown().filter { it.name.startsWith(".operation-") }.toList()
        assertTrue(operations.isEmpty())
    }

    private class ArchiveReader : ApkArchiveReader(ApplicationProvider.getApplicationContext()) {
        private val activeReads = AtomicInteger()
        val maxConcurrentReads = AtomicInteger()

        override fun read(apkFile: File): ApkMetadata {
            val active = activeReads.incrementAndGet()
            maxConcurrentReads.accumulateAndGet(active, ::maxOf)
            try {
                Thread.sleep(20)
                val (packageId, versionCode) = apkFile.readText().split("|")
                val app = TrustRegistry.findByPackageId(packageId) ?: error("unexpected package")
                return ApkMetadata(packageId, versionCode.toLong(), 26, app.signerCertSha256.first())
            } finally {
                activeReads.decrementAndGet()
            }
        }
    }

    private class EmptyInstalledApps : InstalledAppRepository(ApplicationProvider.getApplicationContext()) {
        override fun get(packageId: String): InstalledApp? = null
    }

    private class FakeConnection(
        bytes: ByteArray,
        private val onDisconnect: () -> Unit,
    ) : HttpURLConnection(URL("https://example.invalid/asset")) {
        private val body = ByteArrayInputStream(bytes)

        override fun disconnect() = onDisconnect()
        override fun usingProxy(): Boolean = false
        override fun connect() = Unit
        override fun getResponseCode(): Int = 200
        override fun getContentLengthLong(): Long = body.available().toLong()
        override fun getInputStream(): InputStream = body
    }

    private object FakeEtagStore : GitHubClient.EtagStore {
        override fun etagFor(path: String): String? = null
        override fun save(path: String, etag: String?, body: String) = Unit
        override fun cachedBody(path: String): String? = null
    }
}
