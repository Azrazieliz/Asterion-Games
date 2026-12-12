package com.gamepilot

import com.asterion.control.NativeControlKernel
import org.json.JSONArray
import org.json.JSONObject

internal object Mastery {
    fun visible(label:String)=obj("predicate" to "observedLabel","arguments" to JSONArray().put(GameKnowledge.normalize(label)))

    fun review(a:AccountState) {
        val history=a.entries("experience.").filter { it.has("transition") }.groupBy { it.getString("path") }
        for((path,episodes) in history) {
            if(!ResearchResources.admit(a.context)) return
            val key="path.$path"
            val latest=a.read(key)
            if(latest.optString("state")=="regressed" || latest.optBoolean("held")) continue
            val sessions=episodes.filter { it.optLong("at")>latest.optLong("failureAt") && it.optString("state")=="candidate" }
                .sortedBy { it.getLong("at") }.distinctBy { it.getString("session") }
                .map { it.getJSONObject("transition") }
            if(sessions.size<3) continue
            val pin=digest(JSONArray(sessions).toString())
            if(latest.optString("revision")==pin) continue
            val task=obj("observations" to JSONArray(sessions.take(2)),"validation" to JSONArray(sessions.drop(2)))
            val report=NativeControlKernel.plan(a.context,task,Runtime.getRuntime().maxMemory()/5)
            if(!report.optBoolean("complete")) continue
            val qualified=report.getString("state")=="generalized-and-validated-on-supplied-evidence" &&
                report.rows("validation").size==sessions.size-2 && report.rows("validation").all { it.optBoolean("predictedTransitionMatches") }
            val revision=obj("parent" to latest.optString("revision"),"report" to report,"path" to path,
                "revision" to pin,"at" to System.currentTimeMillis(),"qualifiedForOrdering" to qualified,
                "sessionIds" to JSONArray(sessions.map { it.getString("source") }))
            GameBook.use(a.context,a.edition) { book ->
                book.publish(Domain.INTERFACE,Authority.STRATEGY,path,pin,"Verified session transitions",revision)
            }
            if(a.read(key).toString()!=latest.toString()) continue
            latest.put("admitted",qualified).put("revision",pin).put("state",if(qualified) "preferred" else "refuted")
            check(a.store.edit().putString("learning.$pin",revision.toString()).putString(key,latest.toString()).commit())
        }
    }

    /** Reverting only affects priority. Historical evidence and regression markers remain intact. */
    fun revert(a:AccountState,path:String) {
        val current=a.read("path.$path")
        val revision=a.read("learning."+current.getString("revision"))
        require(revision.getString("path")==path)
        val parent=revision.getString("parent")
        val previous=a.read("learning.$parent")
        val permitted=previous.optString("path")==path && previous.optBoolean("qualifiedForOrdering") &&
            previous.optLong("at")>current.optLong("failureAt")
        current.put("revision",parent).put("held",true).put("admitted",permitted).put("state","rolled back")
        a.save("path.$path",current)
    }
}
