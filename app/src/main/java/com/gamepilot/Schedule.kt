package com.gamepilot

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import java.time.Instant

object Scheduler {
    private fun alarms(context: Context) = context.getSharedPreferences("routine_alarms", 0)

    private fun identity(p: GameProfile) = listOf(p.packageName, p.hour, p.minute, p.serverZone,
        p.daysMask, p.resetHour, p.resetMinute, p.weekStart).joinToString("|")+p.binding+p.editionCode

    /** Also used on boot, clock changes and process restart. The stored occurrence
     * is advanced only after a due routine has entered the durable job queue. */
    @Synchronized fun schedule(context: Context, p: GameProfile) {
        if (GameDataVault.recovering) return
        val prefs = alarms(context)
        val now = System.currentTimeMillis()
        val key = identity(p)
        val previous = prefs.getLong("due.${p.id}", 0L)
        val enabled = AutomationControl.enabled(context) && p.enabled && p.packageName.isNotBlank()
        val due = enabled && prefs.getString("scope.${p.id}", null) == key && p.calendar.due(previous, now)
        if (due) {
            if (!ScheduledJobs.enqueue(context, p, eventOnly = false)) {
                Events.record(context, "${p.title}: unable to persist due routine. Queue needs review.")
                return
            }
            when {
                !AutomationControl.running(context) -> Events.record(context, "${p.title}: routine retained while paused")
                GameAccessibilityService.instance == null -> Events.record(context, "${p.title}: waiting for accessibility")
                else -> GameAccessibilityService.instance?.enqueue(p)
            }
        }
        val manager = context.getSystemService(AlarmManager::class.java)
        val pending = PendingIntent.getBroadcast(
            context, p.id,
            Intent(context, ScheduleReceiver::class.java).putExtra("profileId", p.id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        manager.cancel(pending)
        if (!enabled) {
            prefs.edit().remove("due.${p.id}").remove("scope.${p.id}").commit()
            return
        }
        val whenMillis = p.calendar.next(Instant.ofEpochMilli(now)).toEpochMilli()
        check(prefs.edit().putLong("due.${p.id}", whenMillis).putString("scope.${p.id}", key).commit())
        try {
            if (Build.VERSION.SDK_INT >= 31 && !manager.canScheduleExactAlarms()) {
                manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, whenMillis, pending)
                Events.record(context, "Inexact alarm for ${p.title}: exact-alarm permission missing")
            } else manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, whenMillis, pending)
        } catch (error: SecurityException) {
            manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, whenMillis, pending)
            Events.record(context, "${p.title}: exact alarm denied, fallback inexact")
        }
    }
    fun all(context: Context) { Profiles.all(context).forEach { schedule(context, it); PursuitWake.restore(AccountState(context,it)) }; Opportunity.restore(context) }
    fun cancelAll(context: Context) {
        alarms(context).edit().clear().commit()
        val manager = context.getSystemService(AlarmManager::class.java)
        Profiles.all(context).forEach { game ->
            val pending = PendingIntent.getBroadcast(
                context, game.id,
                Intent(context, ScheduleReceiver::class.java).putExtra("profileId", game.id),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            manager.cancel(pending)
            pending.cancel()
        }
    }
}

class ScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val p = Profiles.all(context).find { it.id == intent.getIntExtra("profileId", -1) } ?: return
        if (!AutomationControl.enabled(context)) return
        Scheduler.schedule(context, p)
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED -> {
                Scheduler.all(context)
                Events.record(context, "Alarms restored after system event: ${intent.action}")
            }
        }
    }
}
