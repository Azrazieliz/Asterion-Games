package com.gamepilot

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import kotlin.math.abs

internal enum class PlayMode { DAILIES, FARM, EVENTS }

internal class AccountState(val context:Context,val game:GameProfile) {
    val edition=Edition.of(context,game)
    val scope=edition.key+"."+digest(game.packageName)+game.binding
    val store=context.getSharedPreferences("account.$scope",0)
    val news=context.getSharedPreferences("official."+edition.key,0)
    val held get()=store.getBoolean("held",false) || store.getBoolean("accountConflict",false)
    fun enabled(mode:PlayMode)=store.getBoolean(mode.name,mode!=PlayMode.EVENTS)
    fun read(key:String)=JSONObject(store.getString(key,"{}")!!)
    fun save(key:String,value:JSONObject) {
        check(store.edit().putString(key,value.toString()).commit())
    }
    fun entries(prefix:String)=store.all.filterKeys { it.startsWith(prefix) }.values.map { JSONObject(it as String) }
    fun updateInventory(data:JSONObject,origin:String) {
        val record=obj("at" to System.currentTimeMillis(),"origin" to origin,"data" to data)
        check(store.edit().putString("account",record.toString())
            .putString("history."+record.getLong("at"),record.toString()).commit())
    }
    fun period(now:Long,cycle:String):String {
        val at = Instant.ofEpochMilli(now)
        return when(cycle) {
            "daily" -> game.calendar.day(at).toString()
            "weekly" -> game.calendar.week(at).toString()
            else -> cycle
        }
    }
    fun proofKey(op:JSONObject,now:Long)="proof."+op.getString("id")+"."+period(now,op.getString("cycle"))
    fun resolved(op:JSONObject,now:Long):Boolean {
        if(op.optString("mode")!="FARM") return store.contains(proofKey(op,now))
        val quantity=read("account").optJSONObject("data")?.optJSONObject("inventory")?.optLong(op.getString("item"),-1)?:-1L
        return quantity>=op.getLong("target") && store.contains(proofKey(op,now))
    }
    fun event(id:String)=news.getString("event.$id",null)?.let { JSONObject(it) }
    fun maintenance(now:Long)=news.all.filterKeys { it.startsWith("maintenance.") }.values.any {
        val window=JSONObject(it as String)
        news.contains(window.optString("registry")) && now in window.getLong("start") until window.getLong("end")
    }
    fun closed(event:JSONObject)=news.contains("closed."+digest(event.optString("registry")+"|"+event.optString("title")))
    fun available(op:JSONObject,now:Long):Boolean {
        val mode=PlayMode.valueOf(op.getString("mode"))
        if(op.has("ruleKey") && news.getString("activity."+op.getString("ruleKey"),null)!=op.getString("rulePin")) return false
        if(held || !enabled(mode) || resolved(op,now) || store.getBoolean("stop."+op.getString("id"),false)) return false
        if(mode==PlayMode.EVENTS) {
            val event=event(op.getString("event"))?:return false
            if(op.has("mandate") && !store.contains("mandate."+op.getString("mandate"))) return false
            if(!news.contains(event.optString("registry")) || closed(event) || maintenance(now) ||
                event.optString("title")!=op.optString("liveTitle") ||
                event.optString("revision")!=op.optString("approvedRevision")) return false
            if(!event.optBoolean("confirmed") || event.optString("status")!="active" ||
                event.optString("edition")!=edition.key || now !in event.getLong("start") until event.getLong("end")) return false
        }
        if(mode==PlayMode.FARM) {
            val ledger = runCatching { FarmLedger(this, op, now) }.getOrNull() ?: return false
            if (ledger.policy.exhausted(ledger.usage) != null && !store.contains("awaiting." + op.getString("id"))) return false
            val state=read("account").optJSONObject("data")?:return false
            val item=op.getString("item")
            val owned=state.optJSONObject("inventory")?.optLong(item,-1)?:-1L
            if(owned<0 || owned>=op.getLong("target")) return false
            if(game.gameId in listOf(22,26) && op.optString("category") !in listOf("story","trials")) return false
        }
        return true
    }
    fun pending(now:Long):List<JSONObject> {
        val all=entries("operation.")
        val restricted = ScheduledJobs.eventOnly(context,game)
        return all.filter { op -> (!restricted || op.optString("mode")=="EVENTS") && available(op,now) && op.words("depends").all { id ->
            all.any { it.getString("id")==id && resolved(it,now) }
        }}.sortedWith(compareBy<JSONObject> {
            when(it.getString("mode")) { "EVENTS" -> 0; "DAILIES" -> 1; else -> 2 }
        }.thenBy { event(it.optString("event"))?.optLong("end")?:Long.MAX_VALUE }
            .thenByDescending { it.optInt("priority") }
            .thenByDescending { Economy.rank(this,it) })
    }

    fun authorize(op:JSONObject) {
        val mode=PlayMode.valueOf(op.getString("mode"))
        if(op.has("ruleKey")) require(op.getString("rulePin").isNotBlank())
        require(op.getString("id").matches(Regex("[a-zA-Z0-9_-]+")))
        require(op.getString("cycle").isNotBlank() && op.getString("proof").isNotBlank())
        require(op.rows("steps").isNotEmpty())
        for(step in op.rows("steps")) {
            require(step.getString("screen").isNotBlank() && step.getString("after").isNotBlank())
            require(!unsafe(step.getString("action")) && step.getString("action").isNotBlank())
        }
        if(mode==PlayMode.EVENTS) {
            val announcement=requireNotNull(event(op.getString("event")))
            require(announcement.getBoolean("confirmed") && !closed(announcement))
            require(op.getString("liveTitle")==announcement.getString("title"))
            op.put("approvedRevision",announcement.getString("revision"))
        }
        if(mode==PlayMode.FARM) require(op.getLong("target")>0 && op.getString("item").isNotBlank() &&
            op.getInt("stamina")>0 && op.getLong("yield")>0 && op.getDouble("yield")==op.getLong("yield").toDouble() && op.getString("stage").isNotBlank())
        if (mode == PlayMode.FARM) {
            require(op.getString("cycle") in setOf("daily", "weekly", "once"))
            val policy = FarmLedger(this, op, System.currentTimeMillis()).policy
            require(policy.capacity == null || policy.capacity >= op.getLong("target"))
            require(op.opt("target") is Int || op.opt("target") is Long)
            require(op.opt("yield") is Int || op.opt("yield") is Long)
        }
        op.words("covers")
        require(op.getString("id") !in op.words("depends"))
        for(step in op.rows("steps")) {
            val control=step.optString("control","TAP")
            require(control in setOf("TURN","TAP","HOLD","TRACK","DRAG","CHORD","TEXT","BACK","SCROLL_FORWARD","SCROLL_BACKWARD"))
            if (control == "TEXT") require(LiveInput.safeText(step.getString("value")) && !unsafe(step.getString("value")))
            if (control == "CHORD") {
                val contacts = step.rows("contacts")
                val labels = contacts.map { GameKnowledge.normalize(it.getString("label")) } +
                    GameKnowledge.normalize(step.getString("action"))
                require(contacts.isNotEmpty() && labels.none { it.isBlank() || unsafe(it) } && labels.distinct().size == labels.size)
                require(labels.size <= android.accessibilityservice.GestureDescription.getMaxStrokeCount())
                for (finger in contacts) {
                    require(finger.optLong("delayMs", 0) in 0 until step.optLong("durationMs", 80))
                    require(finger.optLong("durationMs", 80) in 1..10000)
                }
            }
            if(control in setOf("DRAG","TRACK")) require(!unsafe(step.getString("target")) && step.getString("target").isNotBlank())
            if(control=="TURN") {
                require(step.getString("turnLabel").isNotBlank())
                step.rows("costs").forEach { require(it.getLong("minimum")>=0 && it.getString("label").isNotBlank()) }
            }
            require(step.optLong("durationMs",80L) in 1..10000)
            step.words("requires")
            require(step.optLong("timeoutMs",15000)>0)
        }
        op.optJSONObject("trial")?.let { ticket ->
            require(op.getString("id")=="trial_"+digest(ticket.toString()) && ticket.getString("output").isNotBlank())
        }
        require(op.rows("steps").any { it.optBoolean("final") && it.getString("after")==op.getString("proof") })
        save("operation."+op.getString("id"),op)
    }
    companion object {
        fun unsafe(label:String)=GameKnowledge.dangerous(label) ||
            Regex("(?i)confirm|spend|consume|exchange|refresh|grade|install|revive|refill|gem|gold|premium|購入|交換|消費|更新|確定|復活|課金|石を|元宝|金貨|ガチャ").containsMatchIn(label)
    }
}

internal class SemanticSession(private val account:AccountState,private val world:WorldEvidence?=null) {
    private var initialFacts=JSONObject()
    private var initialScene=""
    val inProgress get()=prior?.takeIf { pending!=null || awaitingResult }
    private val game=account.game
    private var previous:LiveFrame?=null
    private val lastIcons=mutableMapOf<String,Pair<Long,android.graphics.Rect>>()
    private var proofAt=0L
    private var preBalance: FarmPolicy.Observation? = null
    private var sentAt=0L
    private var pending:JSONObject?=null
    private var prior:JSONObject?=null
    private var continuityKey=""
    private var awaitingResult=false
    val canYield get()=pending==null && trail.isEmpty() && !awaitingResult

    private fun checkpoint(op:JSONObject,step:JSONObject) {
        val edit = account.store.edit()
        if (step.optBoolean("final") && op.getString("mode") == "FARM") {
            FarmLedger(account, op, sentAt).charge(edit)
        }
        val record = obj("session" to session,"operation" to op.getString("id"),
            "pin" to digest(op.toString()),"at" to sentAt,"step" to step,
            "balance" to preBalance?.stock, "energy" to preBalance?.energy, "route" to JSONArray(trail),
            "initialFacts" to initialFacts,"initialScene" to initialScene)
        check(edit.putString(continuityKey, record.toString()).commit())
    }
    private fun clearCheckpoint() {
        check(account.store.edit().remove(continuityKey).commit())
        awaitingResult=false
    }
    private fun recover(op:JSONObject,now:Long) {
        continuityKey="awaiting."+op.getString("id")
        if(!account.store.contains(continuityKey)) return
        val saved=account.read(continuityKey)
        awaitingResult=true
        if(saved.optString("pin")!=digest(op.toString()) || account.proofKey(op,saved.getLong("at"))!=account.proofKey(op,now)) return
        sentAt=saved.getLong("at")
        if(now-sentAt !in 0..saved.getJSONObject("step").optLong("timeoutMs",15000L)) return
        initialFacts=saved.optJSONObject("initialFacts")?:JSONObject()
        initialScene=saved.optString("initialScene")
        pending=saved.getJSONObject("step")
        trail.addAll(saved.rows("route"))
        if (saved.has("balance") && saved.has("energy"))
            preBalance = FarmPolicy.Observation(saved.getLong("balance"), saved.getLong("energy"))
    }
    private fun overlapping(op:JSONObject,receipt:JSONObject,now:Long) {
        val proof=GameKnowledge.normalize(op.getString("proof"))
        val equivalent=account.entries("operation.").filter {
            it.optString("id")!=op.getString("id") && it.optString("sharedOutcome").isNotBlank() &&
                it.optString("sharedOutcome")==op.optString("sharedOutcome") && account.available(it,now) &&
                it.words("depends").isEmpty() && !it.has("trial") && it.getString("mode")!="FARM" &&
                GameKnowledge.normalize(it.getString("proof"))==proof &&
                it.optString("event")==op.optString("event")
        }
        for(other in equivalent) account.save(account.proofKey(other,now),receipt)
        for(goal in activeGoals(account.context,game)) {
            if(goal.id !in op.words("covers") || !GameKnowledge.explicitSuccess(game.gameId,goal,proof)) continue
            val ledger=GoalLedger(account.context)
            if(ledger.read(game.id,goal).status!=GoalStatus.VERIFIED) ledger.verify(game.id,goal,proof)
        }
    }
    private var trail=mutableListOf<JSONObject>()
    private val witnesses=mutableMapOf<String,JSONObject>()
    private val rejected=mutableSetOf<String>()
    private val session=java.util.UUID.randomUUID().toString()
    private fun transition(op:JSONObject,step:JSONObject)=digest(op.toString()+step.toString()+game.packageName)
    private fun record(op:JSONObject,step:JSONObject,success:Boolean,now:Long) {
        val id=transition(op,step)
        val old=account.read("path.$id")
        if(!success) rejected.add(id)
        val state=if(success) "candidate" else "regressed"
        val record=obj("state" to state,"session" to session,"at" to now,"admitted" to (success && old.optBoolean("admitted")),
            "step" to step,"operation" to op.getString("id"),"parent" to old.optLong("at"),
            "transition" to witnesses[id],"path" to id,"policy" to digest(op.toString()),
            "revision" to old.optString("revision"),"held" to old.optBoolean("held"),"failureAt" to if(success) old.optLong("failureAt") else now)
        account.save("experience.$now.$id",record)
        account.save("path.$id",record)
    }
    fun next(frame:LiveFrame,op:JSONObject,terminalAllowed:()->Boolean={true}):LiveInput? {
        if(frame.conflictingCount || frame.transitioning) return null
        val now=frame.time
        val old=previous
        previous=frame
        val labels=frame.textValues()
        fun visible(text:String)=frame.texts.any { !it.disputed && GameKnowledge.normalize(it.label)==GameKnowledge.normalize(text) &&
            (frame.modal==null || frame.clearAt(it.bounds.exactCenterX()/frame.width,it.bounds.exactCenterY()/frame.height)) }
        if(prior?.toString()!=op.toString()) {
            trail.clear(); pending=null; proofAt=0; preBalance=null; prior=op; awaitingResult=false
            recover(op,now)
            return null
        }
        if(awaitingResult && pending==null && trail.lastOrNull()?.optBoolean("final")!=true) return null
        val step=pending
        if(step!=null) {
            if(now<=sentAt) return null
            if(visible(step.getString("after"))) {
                val edge=transition(op,step)
                witnesses[edge]?.put("after",JSONArray().put(Mastery.visible(step.getString("after"))))
                trail.add(step)
                if(!step.optBoolean("final")) clearCheckpoint()
                pending=null
            } else {
                if(now-sentAt>step.optLong("timeoutMs",15000)) {
                    record(op,step,false,now)
                    pending=null
                    if(!step.optBoolean("final") && step.optBoolean("repeatableNavigation")) clearCheckpoint()
                    trail.clear()
                }
                return null
            }
        }
        if(trail.isNotEmpty() && visible(op.getString("proof")) && trail.last().optBoolean("final")) {
            val trial=op.optJSONObject("trial")
            val measurement=trial?.let { ticket ->
                val key=ticket.getString("output")
                val v=LiveUnderstanding.quantities(frame)[key]?:return null
                if(old==null || LiveUnderstanding.quantities(old)[key]!=v) { proofAt=now; return null }
                v
            }
            if(proofAt==0L) proofAt=now
            if(now-proofAt in 500..10000) {
                val receipt=obj("at" to now,"version" to op.optString("version","unknown"),"proof" to op.getString("proof"),"trial" to trial,"measured" to measurement,"route" to JSONArray(trail),
                    "operation" to op.getString("id"),"session" to session)
                if(op.getString("mode")=="FARM") {
                    val item=op.getString("item")
                    val ledger = FarmLedger(account, op, now)
                    val start = preBalance ?: return null
                    if (old == null || now - old.time !in 1..3500 ||
                        account.proofKey(op, now) != account.proofKey(op, sentAt)) return null
                    val observed = FarmCounters.read(labels, item) ?: return null
                    val delta = ledger.policy.verifiedYield(start, FarmCounters.read(old.textValues(), item), observed)
                        ?: return null
                    receipt.put("item", item).put("before", start.stock).put("after", observed.stock)
                        .put("energyBefore", start.energy).put("energyAfter", observed.energy)
                    val data = account.read("account").getJSONObject("data")
                    data.getJSONObject("inventory").put(item, observed.stock)
                    val record = obj("at" to now, "origin" to "Repeated live balance", "data" to data)
                    val edit = account.store.edit()
                    ledger.record(edit, delta)
                    check(edit.putString("account", record.toString())
                        .putString("history.$now", record.toString())
                        .putString("harvest.$now", receipt.toString())
                        .putString(account.proofKey(op, now), receipt.toString())
                        .remove(continuityKey).commit())
                    preBalance = null
                    awaitingResult = false
                } else {
                    check(account.store.edit().putString(account.proofKey(op, now), receipt.toString())
                        .remove(continuityKey).commit())
                    awaitingResult = false
                }
                if(initialScene.isNotBlank() && initialFacts.length()>0 && world!=null)
                    WorldEvidence.measured(account,op,initialFacts,JSONObject(world.direct),now,initialScene)
                initialFacts=JSONObject()
                if (account.resolved(op, now)) overlapping(op,receipt,now)
                trail.forEach { record(op,it,true,now) }
                val status = if (account.resolved(op, now)) "verified" else "harvest recorded, target pending"
                Events.record(account.context, "${game.title} · $status · " + op.getString("id"))
                trail.clear()
            } else if(now-proofAt>10000) proofAt=now
            return null
        }
        proofAt=0L
        if(awaitingResult) return null
        if(old==null || old.time>=now || now-old.time>3500 || frame.width<=0 || frame.height<=0 ||
            labels.any(AccountState::unsafe) || GameKnowledge.screenUnsafe(frame) ||
            DragonMineWars.requiresPlanner(game.gameId,labels) ||
            ShoujoKaisenResources.needsStructuredResourceDecision(game.gameId,labels)) return null
        if(op.getString("mode")=="EVENTS" && !visible(op.getString("liveTitle"))) return null
        if(op.getString("mode")=="FARM") {
            if(!visible(op.getString("stage"))) return null
            val item=op.getString("item")
            val ledger = FarmLedger(account, op, now)
            val observation = FarmCounters.read(labels, item)
            if (ledger.policy.check(ledger.usage, FarmCounters.read(old.textValues(), item),
                    observation, op.getLong("target"), op.getLong("yield")) != null) return null
            preBalance = observation
        }
        if(visible(op.getString("proof"))) return null
        op.optJSONObject("trial")?.let { trial ->
            if(trail.isEmpty() && (!MechanicInquiry.matches(trial,frame) || !MechanicInquiry.matches(trial,old))) return null
        }
        val ordered=StrategicPlanner.order(account,op,labels).sortedByDescending {
            account.read("path."+transition(op,it)).optBoolean("admitted")
        }
        val candidates=world?.order(ordered,setOf(SceneFacts.normalize(op.getString("proof"))))?:ordered
        for(candidate in candidates) {
            val key=transition(op,candidate)
            if(key in rejected || trail.any { transition(op,it)==key } || !visible(candidate.getString("screen")) ||
                visible(candidate.getString("after")) || !candidate.words("requires").all(::visible)) continue
            val label=GameKnowledge.normalize(candidate.getString("action"))
            val action=TacticalInput.resolve(frame,old,candidate,game.gameId) ?: run {
                if(!candidate.has("icon") || candidate.optString("control","TAP")!="TAP" ||
                    TacticalInput.protectedScene(game.gameId,frame) || label in labels ||
                    GameKnowledge.normalize(candidate.getString("screen")) !in old.textValues()) return@run null
                val icon=account.read("icon."+candidate.getString("icon"))
                if(icon.optString("screen")!=candidate.getString("screen") || icon.optString("action")!=label) return@run null
                val hit=IconMemory.locate(frame,icon.getJSONObject("descriptor"))?:return@run null
                val previousHit=lastIcons.put(key,frame.time to hit)?:return@run null
                if(previousHit.first!=old.time || !android.graphics.Rect.intersects(hit,previousHit.second) ||
                    frame.texts.any { android.graphics.Rect.intersects(it.bounds,hit) } ||
                    Movement.latest?.moving(hit,frame)==true) return@run null
                if(!frame.clearAt(hit.exactCenterX()/frame.width,hit.exactCenterY()/frame.height)) return@run null
                LiveInput.from(GameAction.Tap(hit.exactCenterX()/frame.width,hit.exactCenterY()/frame.height))
            } ?:continue
            val (x, y) = action.start
            witnesses[key]=obj("id" to digest("$session:$key:$now"),"source" to session,
                "before" to JSONArray().put(Mastery.visible(candidate.getString("screen"))),
                "action" to obj("select" to label))
            if(candidate.optBoolean("final") && !terminalAllowed()) return null
            if(candidate.optBoolean("final") && world!=null) {
                initialFacts=JSONObject(world.direct)
                initialScene=world.currentId.orEmpty()
            }
            sentAt=now
            pending=candidate
            awaitingResult=true
            checkpoint(op,candidate)
            account.save("lastAction",obj("at" to now,"operation" to op.getString("id"),"step" to candidate,
                "x" to x,"y" to y,"scene" to digest(frame.sceneKey()),"session" to session))
            return action
        }
        return null
    }
}

internal fun activeGoals(c:Context,g:GameProfile):List<GameGoal> {
    val account=AccountState(c,g)
    if(ScheduledJobs.eventOnly(c,g)) return emptyList()
    return GoalSettings.get(c,g.id).filter { goal ->
        goal.enabled && when(goal.type) {
            GoalType.FARMING -> g.gameId !in listOf(22,26) && account.enabled(PlayMode.FARM) &&
                account.entries("operation.").none { it.optString("mode")=="FARM" }
            else -> account.enabled(PlayMode.DAILIES)
        }
    }
}
