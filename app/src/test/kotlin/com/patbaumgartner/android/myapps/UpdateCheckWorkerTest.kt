package com.patbaumgartner.android.myapps

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import com.patbaumgartner.android.myapps.data.settings.SettingsRepository
import com.patbaumgartner.android.myapps.data.work.UpdateCheckWorker
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UpdateCheckWorkerTest {

    @Test
    fun `application factory constructs worker and disabled check finishes without network`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        SettingsRepository(context).backgroundChecksEnabled = false
        val factory = MyAppsApp().workManagerConfiguration.workerFactory
        val parameters = TestListenableWorkerBuilder<NoOpWorker>(context).build().workerParameters

        val worker = factory.createWorker(context, UpdateCheckWorker::class.qualifiedName!!, parameters)

        assertTrue(worker is UpdateCheckWorker)
        assertEquals(ListenableWorker.Result.success(), (worker as UpdateCheckWorker).doWork())
    }

    class NoOpWorker(context: Context, val workerParameters: WorkerParameters) : Worker(context, workerParameters) {
        override fun doWork(): Result = Result.success()
    }
}
