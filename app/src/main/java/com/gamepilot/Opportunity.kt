package com.gamepilot

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDateTime
import java.time.ZoneId
import java.text.Normalizer

internal object Opportunity {
    private val date=Regex("""(20[0-9]{2})[年/.-]([0-9]{1,2})[月/.-]([0-9]{1,2})日?(?:[(][^)]{1,5}[)])?\s*([0-9]{1,2}):([0-9]{2})""")
    private val shortened=Regex("""^\s*(?:～|~|–|—|から|至|to)\s*([0-9]{1,2})[月/.-]([0-9]{1,2})日?(?:[(][^)]{1,5}[)])?\s*([0-9]{1,2}):([0-9]{2})""",RegexOption.IGNORE_CASE)
    private fun interval(text:String,zone:ZoneId?):List<Long> {
        zone?:return emptyList()
        val matches=date.findAll(text).toList()
        if(matches.size !in 1..2) return emptyList()
        return runCatching {
            val parsed=matches.map { m ->
                val (year,month,day,hour,minute)=m.groupValues.drop(1).map { it.toInt() }
                LocalDateTime.of(year,month,day,hour,minute)
            }.toMutableList()
            if(parsed.size==1) {
                val suffix=text.substring(matches.first().range.last+1)
                val short=shortened.find(suffix)?:return emptyList()
                val (month,day,hour,minute)=short.groupValues.drop(1).map { it.toInt() }
                // Omitted end year is usable only inside a single explicit same-year range.
                if(month<parsed[0].monthValue) return emptyList()
                parsed.add(LocalDateTime.of(parsed.first().year,month,day,hour,minute))
            }
            parsed.map { it.atZone(zone).toInstant().toEpochMilli() }
        }.getOrDefault(emptyList())
    }
    fun interpret(edition:Edition,id:String,raw:String,url:String,pin:String,published:String):JSONObject? {
        val text=Normalizer.normalize(raw,Normalizer.Form.NFKC)
        if(!Regex("レイド|イベント|討伐|周年|メンテナンス|raid|event|maintenance|anniversary",RegexOption.IGNORE_CASE).containsMatchIn(text)) return null
        val title=Regex("[「『【“]([^」』】”]+)[」』】”]").findAll(text).map { it.groupValues[1] }
            .filterNot { it in listOf("お知らせ","予告","開催中","重要","イベント") }.distinct().toList()
        val zone=when {
            Regex("""(UTC|GMT)\s*[+-]|\b(PST|PDT|EST|EDT|CET|CEST)\b""",RegexOption.IGNORE_CASE).containsMatchIn(text) -> null
            text.contains("JST",true) || text.contains("日本時間") -> ZoneId.of("Asia/Tokyo")
            Regex("""\bUTC\b(?!\s*[+-])""").containsMatchIn(text) -> ZoneId.of("UTC")
            edition.server=="JP" && !text.contains("UTC") && !text.contains("GMT") -> ZoneId.of("Asia/Tokyo")
            else -> null
        }
        val dates=interval(text,zone)
        val state=when {
            Regex("中止|取り止め|開催終了しました|cancelled|canceled|has ended",RegexOption.IGNORE_CASE).containsMatchIn(text) -> "cancelled"
            Regex("延期|未定|postponed",RegexOption.IGNORE_CASE).containsMatchIn(text) -> "postponed"
            Regex("メンテナンス|maintenance",RegexOption.IGNORE_CASE).containsMatchIn(text) -> "maintenance"
            dates.size!=2 || dates[0]>=dates[1] || title.size!=1 ||
                !Regex("開催期間|実施期間|event period|raid period",RegexOption.IGNORE_CASE).containsMatchIn(text) -> "review"
            else -> "active"
        }
        return obj("id" to id,"edition" to edition.key,"title" to (title.singleOrNull()?:text.take(100)),
            "status" to state,"confirmed" to (state=="active"),"start" to dates.firstOrNull(),"end" to dates.getOrNull(1),
            "earlyClosure" to Regex("討伐|なくなり次第|raid|上限",RegexOption.IGNORE_CASE).containsMatchIn(text),
            "conditions" to JSONArray(text.lines().filter { Regex("報酬|参加条件|消費|reward|require",RegexOption.IGNORE_CASE).containsMatchIn(it) }),
            "zone" to zone?.id,"published" to published,"source" to url,"revision" to pin)
    }

    fun alert(a:AccountState,value:JSONObject) {
        if(!value.optBoolean("confirmed") || !value.optBoolean("earlyClosure") ||
            value.optLong("end")<=System.currentTimeMillis() || !a.enabled(PlayMode.EVENTS)) return
        val id=value.getString("id")
        val key="alert.$id"
        if(a.news.getString(key,null)==value.optString("revision")) return
        val c=a.context
        val manager=c.getSystemService(android.app.NotificationManager::class.java)?:return
        if(!manager.areNotificationsEnabled()) return
        val channel="opportunities"
        manager.createNotificationChannel(android.app.NotificationChannel(channel,"Time-sensitive events",
            android.app.NotificationManager.IMPORTANCE_HIGH))
        val intent=Intent(c,GamesWorkspace::class.java).putExtra("game",a.game.id).putExtra("page","Research")
        val click=PendingIntent.getActivity(c,a.game.id,intent,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        try {
            manager.notify(id,1,android.app.Notification.Builder(c,channel).setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(a.game.title+" · "+value.getString("title"))
                .setContentText("May close early · "+java.util.Date(value.getLong("start")))
                .setAutoCancel(true).setContentIntent(click).setTimeoutAfter(value.getLong("end")-System.currentTimeMillis()).build())
            a.news.edit().putString(key,value.getString("revision")).apply()
        } catch(_:SecurityException) { Events.record(c,"Event notification permission unavailable") }
    }

    fun restore(c:Context) {
        Profiles.all(c).forEach { game ->
            val account=AccountState(c,game)
            account.news.all.filterKeys { it.startsWith("event.") }.values.forEach { schedule(account,JSONObject(it as String)) }
        }
    }
    fun schedule(a:AccountState,event:JSONObject) {
        val c=a.context
        val id=event.getString("id")
        val intent=Intent(c,EventWindowReceiver::class.java).apply {
            data=Uri.parse("asterion://opportunity/${a.game.id}/$id")
            putExtra("revision",event.optString("revision"))
        }
        val alarm=c.getSystemService(AlarmManager::class.java)?:return
        val token=PendingIntent.getBroadcast(c,0,intent,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        alarm.cancel(token)
        if(!event.optBoolean("confirmed")) c.getSystemService(android.app.NotificationManager::class.java)?.cancel(id,1)
        if(!event.optBoolean("confirmed") || a.closed(event) || !AutomationControl.enabled(c) || !a.enabled(PlayMode.EVENTS) ||
            !a.game.enabled || a.game.packageName.isBlank()) return
        val start=maxOf(System.currentTimeMillis()+1000,event.getLong("start"))
        if(start>=event.getLong("end") || a.entries("operation.").none { it.optString("event")==id && a.available(it,start) }) return
        try {
            if(Build.VERSION.SDK_INT<31 || alarm.canScheduleExactAlarms()) {
                alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,start,token)
                return
            }
        } catch(_:SecurityException) { Events.record(c,"Exact event alarm permission missing") }
        alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,start,token)
    }
}

class EventWindowReceiver:BroadcastReceiver() {
    override fun onReceive(context:Context,intent:Intent) {
        val segments=intent.data?.pathSegments?:return
        if(segments.size!=2 || !AutomationControl.enabled(context)) return
        val game=Profiles.all(context).singleOrNull { it.id==segments[0].toIntOrNull() && it.enabled }?:return
        val a=AccountState(context,game)
        val event=a.event(segments[1])?:return
        if(event.optString("revision")!=intent.getStringExtra("revision") ||
            a.pending(System.currentTimeMillis()).none { it.optString("event")==segments[1] }) return
        if (!ScheduledJobs.enqueue(context,game,eventOnly=true)) {
            Events.record(context, "${game.title}: could not queue event")
            return
        }
        if(AutomationControl.running(context)) GameAccessibilityService.instance?.enqueue(game)
    }
}
