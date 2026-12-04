package com.patbaumgartner.android.myapps.data.work

import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import com.patbaumgartner.android.myapps.data.UpdateChecker
import com.patbaumgartner.android.myapps.data.device.InstalledAppRepository
import com.patbaumgartner.android.myapps.data.github.GitHubClient
import com.patbaumgartner.android.myapps.data.notify.Notifier
import com.patbaumgartner.android.myapps.data.settings.SettingsRepository

/** Supplies the worker's constructor dependencies; the default factory cannot create it. */
class UpdateCheckWorkerFactory : WorkerFactory() {
    override fun createWorker(
        appContext: Context,
        workerClassName: String,
        workerParameters: WorkerParameters,
    ): ListenableWorker? {
        if (workerClassName != UpdateCheckWorker::class.qualifiedName) return null
        val settings = SettingsRepository(appContext)
        val gitHub = GitHubClient(object : GitHubClient.EtagStore {
            override fun etagFor(path: String): String? = settings.etagFor(path)
            override fun save(path: String, etag: String?, body: String) = settings.setEtag(path, etag, body)
            override fun cachedBody(path: String): String? = settings.cachedBody(path)
        })
        return UpdateCheckWorker(
            appContext,
            workerParameters,
            UpdateChecker(gitHub, settings),
            InstalledAppRepository(appContext),
            settings,
            Notifier(appContext),
        )
    }
}
