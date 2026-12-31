package com.gamepilot

import android.app.ActivityManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.PowerManager
import kotlin.concurrent.thread

internal object ResearchResources {
    fun admit(c:Context):Boolean {
        if(Thread.currentThread().isInterrupted || GameAccessibilityService.instance?.playing==true) return false
        val power=c.getSystemService(PowerManager::class.java)?:return false
        val memory=ActivityManager.MemoryInfo()
        c.getSystemService(ActivityManager::class.java)?.getMemoryInfo(memory)?:return false
        if(power.currentThermalStatus>=PowerManager.THERMAL_STATUS_MODERATE || memory.lowMemory || power.isPowerSaveMode) return false
        val runtime=Runtime.getRuntime()
        return memory.availMem>memory.threshold && runtime.maxMemory()-runtime.totalMemory()+runtime.freeMemory()>24L*1024*1024
    }
}
class ResearchJob:JobService() {
    private val workers=java.util.concurrent.ConcurrentHashMap<Int,Thread>()
    override fun onStartJob(params:JobParameters):Boolean {
        val network=params.jobId==47121
        val worker=thread(start=false,name=if(network) "Regional acquisition" else "Local reasoning") {
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                val state=getSharedPreferences("research.continuation.$network",0)
                val games=Profiles.all(this).filter { it.packageName.isNotBlank() }
                for(offset in games.indices) {
                    if(!ResearchResources.admit(this)) break
                    val index=state.getInt("cursor",0).mod(games.size)
                    val account=AccountState(this,games[index])
                    state.edit().putInt("cursor",(index+1)%games.size).commit()
                    if(network && account.edition.server=="Unknown") continue
                    runCatching {
                        Kernel.request("foundation.thermal",obj("status" to getSystemService(PowerManager::class.java)?.currentThermalStatus))
                        if(network) {
                            OfficialAcquisition(account).poll { ResearchResources.admit(this) }
                            ShoujoResearch(account).advance()
                            return@runCatching
                        }
                        ResearchIntake.publish(account) { ResearchResources.admit(this) }
                        Practice(account).use { practice -> practice.advance { ResearchResources.admit(this) } }
                        StudyQueue.advance(account) { ResearchResources.admit(this) }
                        if(account.store.all.keys.any { it.startsWith("bulletin.") })
                            GameBook.use(this,account.edition) { BulletinReader.publish(account,it) }
                        if(account.store.all.keys.any { it.startsWith("proof.") })
                            GameBook.use(this,account.edition) { AccountKnowledge.reconcile(account,it) }
                        Mastery.review(account)
                        if(account.store.all.keys.any { it.startsWith("proof.trial_") && !account.store.contains("settled."+it) })
                            GameBook.use(this,account.edition) { MechanicInquiry.settle(account,it) }
                        for(op in account.entries("operation.")) {
                            if(!ResearchResources.admit(this)) break
                            StrategicPlanner.advance(account,op)
                        }

                        if(account.store.getBoolean("research",false) && ResearchResources.admit(this)) {
                            GameBook.use(this,account.edition) { book ->
                                val keys=book.list(Domain.SCENARIO,Authority.NORMALIZED).map { it.getString("key") }.toList()
                                for(key in keys) {
                                    if(!ResearchResources.admit(this)) break
                                    ComparativeResearch.compare(book,key) { ResearchResources.admit(this) }
                                }
                            }
                        }
                    }.onFailure { Events.record(this,"${account.game.title} research deferred: ${it.javaClass.simpleName}") }
                }
            } finally {
                if(workers.remove(params.jobId,Thread.currentThread())) jobFinished(params,false)
            }
        }
        workers.put(params.jobId,worker)?.interrupt()
        worker.start()
        return true
    }
    override fun onStopJob(params:JobParameters):Boolean { workers.remove(params.jobId)?.interrupt(); return true }
    companion object {
        fun schedule(c:Context) {
            val scheduler=c.getSystemService(JobScheduler::class.java)?:return
            if(scheduler.getPendingJob(47122)==null) scheduler.schedule(JobInfo.Builder(47122,ComponentName(c,ResearchJob::class.java))
                .setRequiresBatteryNotLow(true).setRequiresStorageNotLow(true)
                .setPeriodic(15*60*1000L).setPersisted(true).build())
            if(scheduler.getPendingJob(47121)==null) scheduler.schedule(JobInfo.Builder(47121,ComponentName(c,ResearchJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setRequiresBatteryNotLow(true)
                .setRequiresStorageNotLow(true).setPeriodic(15*60*1000L).setPersisted(true).build())
        }
    }
}
