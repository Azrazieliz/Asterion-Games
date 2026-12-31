package com.gamepilot

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future

/** Receding-horizon controller. At most one asynchronous plan per session.
 * Execution remains with SemanticSession, which verifies actual outcomes.
 * A search result expires on observation, permission or contract changes. */
internal class PursuitSession(
    private val account:AccountState,private val world:WorldEvidence,private val executor:ExecutorService
) {
    private val contract=account.read(Pursuit.KEY)
    private val revision=contract.getString("revision")
    private val request=Pursuit.read(contract)
    private data class Forecast(val model:PursuitCompiler.Model,val report:WorldPlanner.Report)
    private var running:Future<Forecast>?=null
    private var selected:Forecast?=null
    private var inputs=""
    private var reconsider=0L
    private var lastResult=0L
    private var waitingSince=0L
    private var completedAt=0L
    private var diagnostic=""
    val confirmed get()=completedAt>0L
    sealed interface Decision {
        data class Use(val op:JSONObject):Decision
        data class Wait(val reason:String,val seek:Set<String> = emptySet()):Decision
        data class Stop(val reason:String,val retryAt:Long?=null):Decision
    }

    private fun current()=account.store.getString(Pursuit.KEY,null)?.let { JSONObject(it) }?.let {
        it.optString("revision")==revision && it.optBoolean("enabled")
    }==true
    fun close() { running?.cancel(true); running=null }
    fun invalidate() { close(); selected=null; inputs=""; reconsider=0L; waitingSince=0L }
    private fun status(text:String) {
        if(diagnostic==text) return
        diagnostic=text
        SessionStatus.set(account.context,account.game.id,account.game.title,SessionStatus.Stage.RUNNING,text)
    }

    fun select(now:Long,pending:List<JSONObject>):Decision {
        if(!current() || !Pursuit.active(account)) return Decision.Stop("Strategy or task scope changed")
        if(request.goals.any { it.deadline<now }) return Decision.Stop("Target deadline passed")
        // Interrupted terminal actions must settle before another operation
        // is selected. Never resolve a checkpoint with another route version.
        val outstanding=pending.filter { account.store.contains("awaiting."+it.getString("id")) }
        if(outstanding.size>1) return Decision.Stop("Multiple unsettled actions need review")
        if(outstanding.size==1) return Decision.Use(outstanding.single())
        val observations=world.proof(now).filterKeys { fact -> request.goals.any { it.fact==fact } }
        val measured=observations.mapValues { it.value.value }
        if(request.confirmed(measured,now)) {
            val proof=obj("at" to now,"revision" to revision,"measurements" to JSONObject(measured),
                "witnesses" to JSONObject(observations.mapValues { (_,r) -> obj("at" to r.time,"scene" to r.scene) }),
                "evidence" to "Repeated live readings with no intervening operational action")
            check(account.store.edit().putString("pursuit.outcome",proof.toString())
                .putString("pursuit.history.$now",proof.toString()).commit())
            completedAt=now
            return Decision.Stop("All target conditions observed twice")
        }
        val facts=world.steady
        val signature=world.revision.toString()+"/"+pending.joinToString("|") { it.getString("id")+
            ":"+it.optString("version")+":"+it.optString("rulePin") }
        if(inputs!=signature || now>=reconsider) {
            if(running?.isDone==false && inputs==signature) return Decision.Wait("Planning")
            close()
            selected=null
            inputs=signature
            reconsider=now+30000
            running=executor.submit<Forecast> {
                val sources=GameBook.use(account.context,account.edition,PursuitCompiler::sources)
                val model=PursuitCompiler.compile(account,request,now,sources,facts,true)
                Forecast(model,model.solve())
            }
            status("Comparing available strategies")
            return Decision.Wait("Planning")
        }
        running?.let { job ->
            if(!job.isDone) return Decision.Wait("Planning")
            val result=job.get()
            running=null
            selected=result
            lastResult=now
            val chosen=result.report.plan
            val receipt=obj("at" to now,"revision" to revision,"covered" to result.report.exhaustive,
                "considered" to result.report.considered,"steps" to JSONArray(chosen?.steps.orEmpty().take(80).map {
                    obj("id" to it.rule,"count" to it.times,"start" to it.start,"before" to JSONObject(it.before),"after" to JSONObject(it.after))
                }),"gaps" to JSONArray(result.report.gaps.take(32).map {
                    obj("fact" to it.fact,"cause" to it.cause.name,"rule" to it.rule)
                }))
            account.store.edit().putString("pursuit.plan",receipt.toString()).apply()
        }
        val projection=selected?:return Decision.Wait("Getting current state")
        val plan=projection.report.plan
        val step=plan?.steps?.firstOrNull()
        if(step==null) {
            if(waitingSince==0L) waitingSince=now
            val missing=if(plan!=null) request.goals.map { it.fact }.filter { it !in measured }.toSet()
                else projection.report.gaps.map { it.fact }.filter(Pursuit::valid).toSet()
            val reason=if(plan!=null) "Verify target balances on screen" else
                "Missing observations or approved sources for "+missing.ifEmpty { request.goals.map { it.fact }.toSet() }.take(4).joinToString()
            status(reason)
            return if(now-waitingSince>30000) Decision.Stop(reason) else Decision.Wait(reason,missing)
        }
        waitingSince=0
        val at=if(step.rule.isEmpty()) step.finish else step.start
        if(at>now) {
            if(at-now>15000) return Decision.Stop("Waiting for the next resource or activity window",at)
            return Decision.Wait("Waiting for the next opportunity")
        }
        if(step.rule.isEmpty()) {
            invalidate()
            return Decision.Wait("Recheck regenerated resources")
        }
        val op=pending.singleOrNull { it.getString("id")==step.rule }?:return Decision.Stop("No current authorization for "+step.rule)
        if(projection.model.allowed[step.rule]!=digest(op.toString())) {
            invalidate()
            return Decision.Wait("Authorization changed")
        }
        return Decision.Use(op)
    }

    /** Check the pre-state again at the actual point of commitment. Past
     * account values can guide navigation but never prove spending capacity. */
    fun permits(op:JSONObject,now:Long):Boolean {
        if(!current() || now-lastResult !in 0..30000 || request.goals.any { it.deadline<now }) return false
        val forecast=selected?:return false
        val first=forecast.report.plan?.steps?.firstOrNull()?:return false
        if(first.rule!=op.getString("id") || forecast.model.allowed[first.rule]!=digest(op.toString())) return false
        val rule=forecast.model.problem.rules.single { it.id==first.rule }
        if(now !in rule.opens until rule.closes || !account.available(op,now)) return false
        forecast.model.contexts[first.rule]?.let { expected ->
            if(expected!=world.currentId) { status("Recheck the observed action context"); return false }
        }
        val visible=world.direct
        for((fact,quantity) in first.before) {
            if(fact.startsWith("#done/")) continue
            if(visible[fact]!=quantity) { status("Verify current $fact before continuing"); return false }
        }
        for((key,n) in rule.consume) {
            val observed=visible[key]?:return false
            if(observed-n<(forecast.model.problem.reserves[key]?:0)) return false
            // A cost inferred from research or a counterfactual cannot
            // introduce new permission to use resources.
            if(!(op.optString("mode")=="FARM" && key=="stamina" && op.getLong("stamina")==n) &&
                op.optJSONObject("approvedCosts")?.optLong(key,-1)!=n) return false
        }
        if(rule.assign.any { (key,_) -> (first.after[key]?:0)<(first.before[key]?:0) }) return false
        return true
    }
}
