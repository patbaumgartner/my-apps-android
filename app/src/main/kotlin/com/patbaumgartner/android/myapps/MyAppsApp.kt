package com.patbaumgartner.android.myapps

import android.app.Application
import androidx.work.Configuration
import com.patbaumgartner.android.myapps.data.work.UpdateCheckWorkerFactory

class MyAppsApp : Application(), Configuration.Provider {
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setDefaultProcessName("com.patbaumgartner.android.myapps")
            .setWorkerFactory(UpdateCheckWorkerFactory())
            .build()
}
