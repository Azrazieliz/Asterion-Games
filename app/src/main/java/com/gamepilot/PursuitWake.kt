package com.gamepilot

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Long waits release the foreground game and CPU wake lock. Delivery merely
 * asks the controller to reassess the same still-pending job from scratch. */
internal object PursuitWake {
    private const val KEY="pursuit.wake"
    fun arm(a:AccountState,at:Long) {
        val revision=a.read(Pursuit.KEY).getString("revision")
        a.save(KEY,obj("revision" to revision,"at" to at,"scope" to a.scope))
        restore(a)
    }
    fun due(a:AccountState,now:Long):Long? {
        val doc=a.read(KEY)
        if(doc.optString("scope")!=a.scope || doc.optString("revision")!=a.read(Pursuit.KEY).optString("revision")) return null
        return doc.optLong("at").takeIf { it>now }
    }
    fun restore(a:AccountState) {
        if(!a.store.contains(KEY) || !AutomationControl.enabled(a.context)) return
        val now=System.currentTimeMillis()
        val at=due(a,now)
        val c=a.context
        if(at==null) {
            a.store.edit().remove(KEY).apply()
            if(AutomationControl.running(c)) ScheduledJobs.recover(c,true).firstOrNull { it==a.game }?.let {
                GameAccessibilityService.instance?.enqueue(it)
            }
            return
        }
        val token=PendingIntent.getBroadcast(c,a.game.id,Intent(c,PursuitWakeReceiver::class.java)
            .putExtra("profile",a.game.id).putExtra("scope",a.scope),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        c.getSystemService(AlarmManager::class.java).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,at,token)
    }
}
class PursuitWakeReceiver:BroadcastReceiver() {
    override fun onReceive(context:Context,intent:Intent) {
        val game=Profiles.all(context).singleOrNull { it.id==intent.getIntExtra("profile",-1) }?:return
        val account=AccountState(context,game)
        if(account.scope==intent.getStringExtra("scope") && !GameDataVault.recovering) PursuitWake.restore(account)
    }
}
