package com.gamepilot

import android.app.Application
import android.system.Os

class GamesApplication:Application() {
    override fun onCreate() {
        super.onCreate()
        // The native compiler and experimental solver allocate private transient packages.
        Os.setenv("TMPDIR",cacheDir.absolutePath,true)
        GameDataVault.onStartup(this)
        if (GameDataVault.recovering) return
        LearningScope.bindExisting(this,Profiles.all(this))
        // Recover missed routine alarms even when the process was killed before delivery.
        Profiles.all(this).filter { it.enabled }.forEach { Scheduler.schedule(this, it) }
    }
    override fun onTrimMemory(level:Int) {
        super.onTrimMemory(level)
        if(level>=TRIM_MEMORY_RUNNING_LOW && Kernel.loaded) runCatching { Kernel.request("foundation.trim") }
    }
}
