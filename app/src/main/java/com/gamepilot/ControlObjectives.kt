package com.gamepilot

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import org.json.JSONObject

/** Called exclusively after the existing Binder UID, signer and request-ID gates. */
object ControlObjectives {
    @JvmStatic @Synchronized fun invoke(c:Context,id:String,extras:Bundle):JSONObject {
        val game=Profiles.all(c).singleOrNull { it.id==extras.getInt("game_id") && it.packageName.isNotBlank() }
            ?: throw SecurityException("No configured scope")
        val account=AccountState(c,game)
        val command=extras.getString("command")?:throw SecurityException("Missing command")
        require(command in setOf("inspect","run","cancel","pause","resume"))
        if(!account.store.getBoolean("bridge.$command",false)) throw SecurityException("Command not enabled")
        val state=SessionStatus.current(c)
        if(command=="inspect") return obj("mode" to AutomationControl.mode(c).name,
            "stage" to if(game.id==state.gameId) state.stage.name else "INACTIVE",
            "held" to account.held,"pending" to account.pending(System.currentTimeMillis()).size)
        val receipts=c.getSharedPreferences("games.commands",0)
        val fingerprint=digest("$command/${game.id}/${game.packageName}/${account.edition.key}${game.binding}")
        val old=receipts.getString(id,null)
        if(old!=null) {
            require(old==fingerprint)
            return obj("status" to receipts.getString("result/$id","outcome_unknown"))
        }
        check(receipts.edit().putString(id,fingerprint).commit())
        Handler(Looper.getMainLooper()).post {
            val result=runCatching {
                val current=Profiles.all(c).single { it.id==game.id }
                check(current.packageName==game.packageName && account.store.getBoolean("bridge.$command",false))
                check(current==game && Edition.of(c,current)==account.edition)
                val service=GameAccessibilityService.instance
                when(command) {
                    "pause","cancel" -> {
                        if(command=="pause") check(account.store.edit().putBoolean("held",true).commit())
                        service?.interruptGame(game.id)
                        if(command=="cancel") ScheduledJobs.cancel(c,game.id)
                        if(command=="pause") "held" else "cancelled"
                    }
                    "resume" -> {
                        check(account.store.edit().remove("held").commit())
                        if(AutomationControl.running(c)) ScheduledJobs.recover(c,true).firstOrNull { it.id==game.id }?.let { service?.enqueue(it) }
                        "released"
                    }
                    else -> {
                        check(current.enabled && current.adaptive && AutomationControl.running(c) && !account.held)
                        check(activeGoals(c,current).isNotEmpty() || account.pending(System.currentTimeMillis()).isNotEmpty())
                        check(ScheduledJobs.enqueue(c,current))
                        service?.enqueue(current)
                        "queued"
                    }
                }
            }.getOrDefault("rejected")
            receipts.edit().putString("result/$id",result).commit()
        }
        return obj("request_id" to id,"status" to "pending")
    }
}
