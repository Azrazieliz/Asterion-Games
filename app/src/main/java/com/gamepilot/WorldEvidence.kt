package com.gamepilot

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.sqrt

/** Action and idle samples stay separate. Temporal association is a hypothesis.
 * Never infer a cost is zero from an absent counter. */
internal class WorldEvidence(private val account:AccountState) {
    data class Effect(val fact:String,val value:Long,val support:Int,val controls:Int,val error:Double,
                      val stale:Boolean,val assumptions:String)
    companion object {
        const val ATLAS="world.atlas"
        const val OBSERVATIONS="world.observations"
        fun key(operation:JSONObject)="world.effect."+digest(operation.toString())
        fun estimate(fact:String,document:JSONObject):Effect? {
            val rows=document.rows("samples")
            val actions=rows.filter { !it.getBoolean("idle") }.map { it.getLong("delta") }
            val idle=rows.filter { it.getBoolean("idle") }.map { it.getLong("delta") }
            if(actions.size<3 || idle.size<2) return null
            val change=actions.groupingBy { it }.eachCount().maxByOrNull { it.value }?:return null
            val control=idle.groupingBy { it }.eachCount().maxByOrNull { it.value }?:return null
            if(change.value*4<actions.size*3 || control.value*4<idle.size*3) return null
            val delta=runCatching { Math.subtractExact(change.key,control.key) }.getOrNull()?:return null
            if(delta==0L || delta==Long.MIN_VALUE) return null
            val stale=actions.takeLast(2).none { it==change.key } || idle.takeLast(2).none { it==control.key }
            fun variance(list:List<Long>):Double {
                val mean=list.average()
                return list.sumOf { (it-mean)*(it-mean) }/(list.size-1)/list.size
            }
            return Effect(fact,delta,actions.size,idle.size,sqrt(variance(actions)+variance(idle)),stale,
                "Repeated action minus idle change in the same scene. Other simultaneous causes remain possible.")
        }
        fun counters(account:AccountState):Map<String,Long> {
            val saved=account.read(OBSERVATIONS)
            return saved.keys().asSequence().filter { key -> !saved.getJSONObject(key).optBoolean("conflict") }
                .associateWith { saved.getJSONObject(it).getLong("n") }
        }
        fun learned(account:AccountState,op:JSONObject):List<Effect> {
            val evidence=account.read(key(op))
            return evidence.keys().asSequence().mapNotNull { name ->
                estimate(name,evidence.getJSONObject(name))
            }.filter { !it.stale && it.value>0 && it.error*2<abs(it.value.toDouble()) }.toList()
        }
        fun measured(account:AccountState,op:JSONObject,before:JSONObject,after:JSONObject,at:Long,screen:String) {
            val document=account.read(key(op))
            val idle=account.read("world.idle")
            for(fact in before.keys().asSequence().take(48)) {
                if(!after.has(fact)) continue
                val delta=after.getLong(fact)-before.getLong(fact)
                val entry=document.optJSONObject(fact)?:JSONObject()
                val actionRows=(entry.rows("samples").filterNot { it.getBoolean("idle") }+
                    obj("delta" to delta,"idle" to false,"at" to at)).takeLast(32)
                val baselines=idle.optJSONObject(fact)?.rows("samples").orEmpty().filter { it.optString("screen")==screen }.takeLast(32)
                val rows=actionRows+baselines
                entry.put("samples",JSONArray(rows))
                document.put(fact,entry)
            }
            account.store.edit().putString(key(op),document.toString()).apply()
            // Failure to store auxiliary learning must never trigger a
            // second copy of an already verified interaction.
            try {
                Practice(account).use { it.record(digest(op.toString()),screen,at,before,after,idle) }
            } catch(e:android.database.SQLException) {
                Events.record(account.context,"Could not retain action evidence · "+e.javaClass.simpleName)
            }
        }
    }

    private val atlas=SceneAtlas.read(account.read(ATLAS))
    private data class Issued(val from:String,val action:String,val at:Long)
    private var sent:Issued?=null
    private var previous:SceneFacts.View?=null
    private var priorId:String?=null
    private var firstAt=0L
    private var lastSave=0L
    private var atlasDirty=false
    private var lastBaseline=0L
    private val balances=account.read(OBSERVATIONS)
    private val idle=account.read("world.idle")
    data class Reading(val value:Long,val scene:String,val time:Long)
    // Only repeated, directly labelled observations from this live session
    // survive a read-only inspection. A purchase can never use these receipts.
    private val receipts=mutableMapOf<String,Reading>()
    fun proof(now:Long):Map<String,Reading> {
        if(latest?.at!=now) return emptyMap()
        val onScreen=direct.mapValues { Reading(it.value,currentId?:"current",now) }
        if(currentId==null || inFlight) return onScreen
        return receipts.filterValues { now-it.time in 0..45000 }+onScreen
    }
    private val avoided=mutableMapOf<String,MutableSet<String>>()
    var currentId:String?=null; private set
    var steady:Map<String,Long> = emptyMap(); private set
    var direct:Map<String,Long> = emptyMap(); private set
    var latest:SceneFacts.View?=null; private set
    var revision=0L; private set
    var changes:Map<String,Long> = emptyMap(); private set
    val inFlight get()=sent!=null

    fun issued(label:String,at:Long,inspection:Boolean=false) {
        if(!inspection) receipts.clear()
        val scene=currentId?:run {
            previous=null
            steady=emptyMap()
            direct=emptyMap()
            return
        }
        val normalized=SceneFacts.normalize(label.removePrefix("ocr:"))
        if(!SceneFacts.concept(normalized) || AccountState.unsafe(normalized)) return
        sent=Issued(scene,normalized,at)
        previous=null
        currentId=null
        steady=emptyMap()
        direct=emptyMap()
    }

    fun observe(frame:LiveFrame) {
        if(frame.conflictingCount || frame.transitioning) {
            if(frame.conflictingCount) receipts.clear()
            steady=emptyMap()
            direct=emptyMap()
            currentId=null
            previous=null
            return
        }
        val view=SceneFacts.from(frame)
        val old=previous
        if(old!=null && view.at<=old.at) return
        latest=view
        previous=view
        val description=SceneAtlas.Description.from(view)
        val id=atlas.identify(description)?:atlas.see(description,view.at)?.also { atlasDirty=true }
        steady=view.repeat(old)
        direct=steady.filterKeys { view.readings.getValue(it).direct }
        currentId=if(id!=null && id==priorId && old!=null && frame.time-old.at in 180..4200) id else null
        if(priorId!=id) firstAt=view.at
        for(name in view.conflicts) receipts.remove(name)
        for((name,reading) in view.readings) {
            if(!reading.direct || receipts[name]?.value!=reading.amount) receipts.remove(name)
        }
        if(id!=null && currentId==id) {
            for((name,n) in direct) receipts[name]=Reading(n,id,view.at)
        }
        priorId=id
        val updates=mutableMapOf<String,Long>()
        for(name in view.conflicts) {
            val entry=balances.optJSONObject(name)?:continue
            if(!entry.optBoolean("conflict")) {
                entry.put("conflict",true)
                revision++
            }
        }
        for((name,n) in steady) {
            val oldEntry=balances.optJSONObject(name)
            if(oldEntry==null && balances.length()>=512) continue
            if(oldEntry==null || oldEntry.getLong("n")!=n || oldEntry.optBoolean("conflict")) {
                updates[name]=n
                revision++
            }
            val reading=view.readings.getValue(name)
            balances.put(name,obj("n" to n,"at" to frame.time,"limit" to reading.limit,"direct" to reading.direct,
                "screen" to currentId,"meters" to view.meters[name]))
        }
        changes=updates
        val action=sent
        val now=view.at
        var routeChange=false
        if(action!=null && now-action.at>15000) { sent=null; avoided.getOrPut(action.from) { mutableSetOf() }.add(action.action) }
        else if(action!=null && id!=null && id==currentId && now-action.at>=300) {
            if(id!=action.from || now-action.at>=3000) {
                atlas.observe(action.from,action.action,id,now,now-action.at)
                atlas.see(description,now)
                avoided.getOrPut(action.from) { mutableSetOf() }.add(action.action)
                sent=null
                routeChange=true
            }
        } else if(action==null && currentId!=null && old!=null && now-lastBaseline>=1400 && now-firstAt>=900) {
            for((name,v) in view.readings) {
                val prior=old.readings[name]?:continue
                if(!v.direct || !prior.direct || !balances.has(name)) continue
                val rows=idle.optJSONObject(name)?.rows("samples").orEmpty()
                val row=obj("at" to now,"idle" to true,"delta" to v.amount-prior.amount,"screen" to currentId)
                idle.put(name,obj("samples" to JSONArray((rows+row).takeLast(32))))
            }
            lastBaseline=now
        }
        if(routeChange || atlasDirty || updates.isNotEmpty() || view.conflicts.isNotEmpty() || now-lastSave>=12000) {
            val edit=account.store.edit().putString(OBSERVATIONS,balances.toString()).putString("world.idle",idle.toString())
            if(routeChange || atlasDirty) { edit.putString(ATLAS,atlas.document().toString()); atlasDirty=false }
            val deadlines=view.deadlines(old)
            if(deadlines.isNotEmpty()) edit.putString("world.deadlines",JSONObject(deadlines).toString())
            edit.apply()
            lastSave=now
        }
    }

    /** Infer a safe next hop from an observed graph. Only navigation already
     * known to be read-only is permitted here. Terminal actions must come from
     * a separately authorized operation with its own proof and policy gates. */
    fun inspect(frame:LiveFrame,goals:Set<String>):SafeExploration.Hint? {
        val scene=currentId?:return null
        if(sent!=null || frame.transitioning || frame.conflictingCount || goals.isEmpty()) return null
        val excluded=avoided[scene].orEmpty()
        val paths=atlas.routes(scene,goals,SafeExploration::readOnly,excluded)
        for(path in paths) {
            val label=path.transitions.first().action
            val text=frame.texts.singleOrNull { !it.disputed && SceneFacts.normalize(it.label)==label } ?:continue
            val x=text.bounds.exactCenterX()/frame.width
            val y=text.bounds.exactCenterY()/frame.height
            if(frame.clearAt(x,y) && Movement.latest?.moving(text.bounds,frame)!=true)
                return SafeExploration.Hint(text.label,x,y)
        }
        return null
    }
    fun order(choices:List<JSONObject>,targets:Set<String>):List<JSONObject> {
        val scene=currentId ?: return choices
        if(choices.size<2) return choices
        val permitted=choices.mapTo(mutableSetOf()) { SceneFacts.normalize(it.getString("action")) }
        val rank=atlas.routes(scene,targets,{ it in permitted }).mapIndexed { i,r -> r.transitions.first().action to i }.toMap()
        if(rank.isEmpty()) return choices
        return choices.sortedBy { rank[SceneFacts.normalize(it.getString("action"))]?:Int.MAX_VALUE }
    }
}
