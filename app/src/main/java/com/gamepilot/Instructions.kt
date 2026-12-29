package com.gamepilot

import android.content.Context
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale

internal object Instructions {
    class Intent(val explanation:String,val perform:()->String)
    private val modes=mapOf("daily" to PlayMode.DAILIES,"dailies" to PlayMode.DAILIES,"デイリー" to PlayMode.DAILIES,
        "farm" to PlayMode.FARM,"farming" to PlayMode.FARM,"周回" to PlayMode.FARM,
        "event" to PlayMode.EVENTS,"events" to PlayMode.EVENTS,"イベント" to PlayMode.EVENTS)
    private val switches=Regex("""^(enable|disable|turn on|turn off) (daily|dailies|farm|farming|events?)$""")
    private val japanese=Regex("""^(デイリー|周回|イベント)を(有効|無効)(?:にして|にする)?$""")
    private val schedule=Regex("""^(?:schedule(?: the routine)? (?:daily )?at |run daily at |毎日)([01]?\d|2[0-3]):([0-5]\d)(?:に実行)?$""")
    private val farm=Regex("""^farm (.+?) (?:until i have|to) ([0-9]+)(?: keeping ([0-9]+) stamina)?$""")
    private val farmJP=Regex("""^(.+?)を([0-9]+)個まで周回(?:、スタミナ([0-9]+)を残す)?$""")
    private fun clean(raw:String)=Normalizer.normalize(raw,Normalizer.Form.NFKC).trim().lowercase(Locale.ROOT)
        .replace(Regex("""\s+""")," ").removeSuffix(".").removeSuffix("。").removePrefix("please ")
    fun parse(c:Context,profile:GameProfile,raw:String):Intent {
        val phrase=clean(raw)
        val a=AccountState(c,profile)
        val mode=when(phrase) {
            "pause","pause automation","一時停止" -> AutomationControl.Mode.PAUSED
            "resume","resume automation","再開" -> AutomationControl.Mode.RUNNING
            "turn off","stop automation","自動操作を停止" -> AutomationControl.Mode.OFF
            else -> null
        }
        if(mode!=null) return Intent("All games · $mode") {
            check(AutomationControl.setMode(c,mode))
            SessionStatus.description(c)
        }
        if(phrase in listOf("status","what is pending?","what is pending","状況","予定")) return Intent("Read ${profile.title} objectives") {
            SessionStatus.description(c)+"\n"+a.pending(System.currentTimeMillis()).joinToString("\n") { it.getString("id") }+
                "\n"+GoalLedger(c).report(profile.id)
        }
        val en=switches.matchEntire(phrase)
        val ja=japanese.matchEntire(phrase)
        if(en!=null || ja!=null) {
            val division=modes.getValue(en?.groupValues?.get(2)?:ja!!.groupValues[1])
            val enabled=en?.groupValues?.get(1) in setOf("enable","turn on") || ja?.groupValues?.get(2)=="有効"
            return Intent("${profile.title} · $division · "+if(enabled) "enable" else "disable") {
                check(a.store.edit().putBoolean(division.name,enabled).commit())
                Opportunity.restore(c)
                "Mode updated"
            }
        }
        schedule.matchEntire(phrase)?.let { time ->
            val h=time.groupValues[1].toInt()
            val m=time.groupValues[2].toInt()
            require(profile.packageName.isNotBlank())
            return Intent("Enable daily schedule · ${profile.title} · %02d:%02d ${profile.zoneLabel}".format(h,m)) {
                val profiles=Profiles.all(c)
                val latest=profiles.single { it.id==profile.id }
                require(latest.packageName==profile.packageName && latest.serverZone==profile.serverZone)
                val replacement=latest.copy(hour=h,minute=m,enabled=true,daysMask=ServerCalendar.EVERY_DAY)
                Profiles.save(c,profiles.map { if(it.id==profile.id) replacement else it })
                Scheduler.schedule(c,replacement)
                Opportunity.restore(c)
                "Schedule saved · automation ${AutomationControl.mode(c)}"
            }
        }
        (farm.matchEntire(phrase)?:farmJP.matchEntire(phrase))?.let { match ->
            val item=match.groupValues[1]
            val target=match.groupValues[2].toLong().also { require(it>0) }
            val reserve=match.groupValues[3].ifBlank { "0" }.toInt()
            val routes=a.entries("operation.").filter { it.optString("mode")=="FARM" && clean(it.getString("item"))==item }
            require(routes.isNotEmpty()) { "No authorized farming stage for that item" }
            return Intent("$item · target $target · minimum stamina reserve $reserve · ${routes.size} authorized routes") {
                val editor=a.store.edit()
                for(route in routes) {
                    val key="operation."+route.getString("id")
                    require(a.read(key).toString()==route.toString())
                    route.put("target",target).put("reserve",maxOf(reserve,route.optInt("reserve")))
                    editor.putString(key,route.toString())
                }
                check(editor.commit())
                "Objective saved. Existing mode and spending permissions retained."
            }
        }
        error("No unambiguous instruction. Use the mode, schedule or route controls.")
    }
}
