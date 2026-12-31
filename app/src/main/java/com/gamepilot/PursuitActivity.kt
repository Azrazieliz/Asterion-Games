package com.gamepilot

import android.app.Activity
import android.os.Bundle
import com.gamepilot.StudioPage.Style
import org.json.JSONObject
import java.util.Date

/** Declarative, account-scoped targets and strategy explanations. */
class PursuitActivity:Activity() {
    private lateinit var ui:StudioPage
    private lateinit var account:AccountState
    private lateinit var request:Pursuit
    private val armed get()=account.read(Pursuit.KEY).optBoolean("enabled")

    override fun onCreate(state:Bundle?) {
        super.onCreate(state)
        ui=StudioPage(this)
        val profile=Profiles.all(this).singleOrNull { it.id==intent.getIntExtra("profile",0) }
        if(profile==null) { finish(); return }
        account=AccountState(this,profile)
        if(account.scope!=intent.getStringExtra("scope")) { ui.message("Account or edition changed"); finish(); return }
        runCatching { Pursuit.read(account.read(Pursuit.KEY)) }.onSuccess { request=it; home() }.onFailure {
            ui.page("Strategy unavailable",profile.title,"Gameplay",::finish)
            ui.label("The saved conditions could not be read. Existing records have been kept.",color=ui.coral)
        }
    }
    @Deprecated("For earlier Android versions")
    override fun onBackPressed()=ui.back()
    override fun onDestroy() { ui.close(); super.onDestroy() }

    private fun save(next:Pursuit) {
        next.store(account,false)
        request=next
        home()
    }
    private fun target(prior:WorldPlanner.Goal?=null,initial:String="") {
        val form=ui.Sheet(if(prior==null) "New target" else "Edit target")
        val key=form.text("Visible measurement",prior?.fact?:initial,"Exact label on the game screen",96)
        val minimum=form.text("Reach at least",prior?.range?.minimum?.toString()?:"1")
        val maximum=form.text("No more than",prior?.range?.maximum?.takeIf { it<Long.MAX_VALUE }?.toString().orEmpty(),"Optional")
        val priority=form.text("Priority",prior?.priority?.toString()?:"1")
        val due=form.text("Deadline in minutes",hint="Optional")
        prior?.deadline?.takeIf { it<Long.MAX_VALUE }?.let { form.info("Current deadline "+Date(it)+". Enter 0 to remove it.") }
        form.show("Save target") {
            val label=Pursuit.name(key())
            require(Pursuit.valid(label)) { "Use a public game measurement without account identifiers" }
            val lower=minimum().toLongOrNull() ?:error("Choose a non-negative minimum")
            val upper=maximum().ifEmpty { Long.MAX_VALUE.toString() }.toLongOrNull() ?: error("Choose a maximum")
            require(lower>=0 && upper>=lower)
            val deadline=if(due().isBlank()) prior?.deadline?:Long.MAX_VALUE else {
                val minutes=due().toLongOrNull()?:error("Enter whole minutes")
                require(minutes>=0)
                if(minutes==0L) Long.MAX_VALUE else Math.addExact(System.currentTimeMillis(),Math.multiplyExact(minutes,60000))
            }
            val rank=priority().toIntOrNull()?.takeIf { it in 1..10000 }?:error("Choose priority from 1 to 10,000")
            val others=request.goals.filterNot { it==prior }
            require(others.none { it.fact==label }) { "Edit the existing target for $label" }
            save(request.copy(goals=others+WorldPlanner.Goal(label,WorldPlanner.Range(lower,upper),rank,deadline)))
        }
    }

    private fun policy(original:String?=null) {
        val form=ui.Sheet("Resource policy")
        val key=form.text("Resource label",original.orEmpty(),max=96)
        val floor=form.text("Keep at least",request.reserves[original]?.toString()?:"0")
        val cap=form.text("Capacity",request.capacities[original]?.toString().orEmpty(),"Optional")
        val regen=request.recovery[original]
        val rate=form.text("Seconds per unit",regen?.period?.div(1000)?.toString().orEmpty(),"Optional")
        val offset=form.text("Next unit in seconds",hint="Defaults to one period")
        form.info("Regeneration is a forecast. A live reading is required before a cost can be committed.")
        form.show {
            val label=Pursuit.name(key())
            require(Pursuit.valid(label))
            val minimum=floor().toLongOrNull()?.takeIf { it>=0 }?:error("Check reserve")
            val limit=if(cap().isBlank()) null else cap().toLongOrNull()?.takeIf { it>=minimum }?:error("Check capacity")
            val reserves=request.reserves.toMutableMap()
            val capacities=request.capacities.toMutableMap()
            val recovery=request.recovery.toMutableMap()
            original?.let { reserves.remove(it); capacities.remove(it); recovery.remove(it) }
            require(label !in reserves.keys+capacities.keys+recovery.keys) { "Edit the existing policy" }
            reserves[label]=minimum
            if(limit!=null) capacities[label]=limit
            if(rate().isNotBlank()) {
                require(limit!=null) { "Enter capacity for a recovering resource" }
                val period=Math.multiplyExact(rate().toLong(),1000L)
                val first=if(offset().isBlank() && regen!=null && regen.period==period) regen.first else
                    Math.addExact(System.currentTimeMillis(),Math.multiplyExact(offset().ifEmpty { rate() }.toLong(),1000L))
                require(period>0 && first>=0)
                recovery[label]=WorldPlanner.Regeneration(first,period,limit)
            }
            save(request.copy(reserves=reserves,capacities=capacities,recovery=recovery))
        }
    }

    private fun home() {
        ui.page("Target strategy",account.game.title,"Gameplay",::finish)
        val panel=ui.card()
        ui.label(if(armed) "FOCUS ENABLED" else "PLANNING ONLY",panel,12,ui.mint,true)
        ui.label("Choose end conditions. Asterion works backward through known sources and checks each result in the game.",panel,16,ui.ink)
        if(armed) ui.label("Routine sessions pursue these conditions. Editing them returns to planning only. Event-only sessions keep their own scope.",panel,14)
        val proof=account.read("pursuit.outcome")
        if(proof.has("at")) ui.label("Last verified   "+Date(proof.getLong("at")),panel,14,ui.mint)
        ui.heading("Targets")
        val known=WorldEvidence.counters(account)
        for(g in request.goals.sortedByDescending { it.priority }) {
            val c=ui.card()
            ui.label("PRIORITY "+g.priority,c,12,ui.mint,true)
            ui.heading(g.fact,c)
            ui.label("Observed   "+(known[g.fact]?.toString()?:"Unknown")+"     Goal   "+g.range.minimum+
                (if(g.range.maximum==Long.MAX_VALUE) " or more" else " to "+g.range.maximum),c,16,ui.ink)
            if(g.deadline<Long.MAX_VALUE) ui.label("Due   "+Date(g.deadline),c)
            ui.action("Edit target",Style.LINK,c) {
                ui.choose(g.fact,listOf("Edit conditions","Remove target")) {
                    if(it==0) target(g) else save(request.copy(goals=request.goals-g))
                }
            }
        }
        ui.action("Add target") {
            if(known.isEmpty()) target() else {
                val names=known.keys.sorted()
                ui.choose("Measurement",listOf("Another measurement")+names) { if(it==0) target() else target(initial=names[it-1]) }
            }
        }
        ui.heading("Limits and recovery")
        (request.reserves.keys+request.capacities.keys+request.recovery.keys).sorted().forEach { label ->
            val summary=listOfNotNull(request.reserves[label]?.let { "reserve $it" },request.capacities[label]?.let { "capacity $it" },
                request.recovery[label]?.let { "one per "+it.period/1000+"s" }).joinToString("  ·  ")
            ui.action("$label   ·   $summary",Style.LINK) {
                ui.choose(label,listOf("Edit limits","Remove limits")) {
                    if(it==0) policy(label) else ui.confirm("Remove limits?","This also disables focus until you review the strategy again.","Remove") {
                        save(request.copy(reserves=request.reserves-label,capacities=request.capacities-label,recovery=request.recovery-label))
                    }
                }
            }
        }
        ui.action("Add resource policy") { policy() }
        ui.heading("Knowledge")
        ui.action("Review observed screens and values",click=::world)
        ui.action("Action forecasts",click=::forecasts)
        if(request.goals.isEmpty()) return
        if(armed) {
            ui.action("Disable focus",Style.REMOVE) { save(request) }
            ui.action("Run focused session") {
                require(AutomationControl.running(this)) { "Resume automation in Gameplay first" }
                val service=requireNotNull(GameAccessibilityService.instance) { "Enable the accessibility controller first" }
                require(!account.held && !ScheduledJobs.eventOnly(this,account.game)) { "An identity or event-only hold is active" }
                service.enqueue(account.game)
                ui.message("Session requested. Check live status in Gameplay.")
            }
        }
        ui.primary("Compare strategies",::preview)
    }

    private fun preview() {
        ui.work("Searching for strategies",task={
            val now=System.currentTimeMillis()
            val sources=GameBook.use(applicationContext,account.edition,PursuitCompiler::sources)
            fun run(execute:Boolean):Pair<PursuitCompiler.Model,WorldPlanner.Report> {
                val model=PursuitCompiler.compile(account,request,now,sources,executable=execute)
                return model to model.solve()
            }
            run(true) to if(sources.isNotEmpty()) run(false) else null
        }) { (operational,hypothetical) ->
            ui.page("Strategy comparison",account.game.title,"Targets",::home)
            val (model,report)=operational
            fun render(m:PursuitCompiler.Model,plan:WorldPlanner.Plan) {
                if(plan.steps.isEmpty()) ui.label("Current estimates meet the targets. Confirm all measurements in the game.")
                for((i,step) in plan.steps.take(56).withIndex()) {
                    val card=ui.card()
                    val label=step.rule.removePrefix("#model/").ifEmpty { "Wait for recovery" }
                    ui.label("STEP "+(i+1)+"   ·   "+Date(step.start),card,12,ui.mint)
                    ui.heading(label+if(step.times>1) "   × "+step.times else "",card)
                    m.origins[step.rule]?.let { ui.label(it,card,13) }
                    for((key,value) in step.after) if(!key.startsWith("#"))
                        ui.label(key+"    "+(step.before[key]?:"?")+"  →  "+value,card,16,ui.ink)
                }
                if(plan.steps.size>56) ui.label("Showing the first 56 steps of "+plan.steps.size+".")
                ui.label("End estimate   "+Date(plan.finish)+"   ·   Weighted cost   "+String.format("%.2f",plan.cost))
            }
            ui.heading("Available routes")
            ui.label("Costs include effort, observed reliability and waiting time. Every step still needs live authorization.")
            if(!report.exhaustive) ui.label("Search budget reached. A better route may exist.",color=ui.coral)
            if(report.plan!=null) render(model,report.plan)
            else {
                ui.label("No complete path in the current evidence.",color=ui.coral)
                for(gap in report.gaps.take(14)) ui.label(gap.fact.removePrefix("#done/")+"   ·   "+gap.cause.name.lowercase().replace('_',' '))
            }
            model.warnings.take(8).forEach { ui.label(it,color=ui.coral) }
            if(hypothetical?.second?.plan!=null && hypothetical.second.plan!!.steps.any { it.rule.startsWith("#model/") }) {
                ui.heading("With additional Codex sources")
                render(hypothetical.first,hypothetical.second.plan!!)
                ui.label("This projection includes transformations without a corresponding approved action.")
            }
            if(!armed) ui.primary("Enable focus for this account") {
                ui.confirm("Use these targets in routine sessions?",
                    "Routine sessions will pursue these conditions through existing authorizations. Unmet prerequisites hold execution. You can disable focus in Target strategy.","Enable") {
                    request.store(account,true)
                    home()
                }
            }
        }
    }

    private fun world() {
        ui.page("Observed world",account.game.title,"Targets",::home)
        val data=account.read(WorldEvidence.OBSERVATIONS)
        val atlas=SceneAtlas.read(account.read(WorldEvidence.ATLAS))
        ui.label(atlas.screens.size.toString()+" recognized screens   ·   "+atlas.routes.size+" observed transitions")
        val keys=data.keys().asSequence().sorted().toList()
        if(keys.isEmpty()) ui.label("Start a live session. Counters appear here when two observations agree.")
        val list=ui.card()
        fun render(start:Int) {
            list.removeAllViews()
            for(key in keys.drop(start).take(16)) {
                val record=data.getJSONObject(key)
                val certainty=when {
                    record.optBoolean("conflict") -> "Conflicting readings"
                    record.optBoolean("direct") -> "Repeated label"
                    else -> "Spatial match"
                }
                ui.action(key+"    "+record.getLong("n"),Style.LINK,list) { target(initial=key) }
                ui.label(certainty+"   ·   "+Date(record.getLong("at")),list,13)
            }
            if(start>0) ui.action("Previous values",Style.LINK,list) { render(start-16) }
            if(start+16<keys.size) ui.action("More values",Style.LINK,list) { render(start+16) }
        }
        render(0)
        if(atlas.routes.isEmpty()) return
        ui.heading("Learned paths")
        val descriptions=atlas.screens.associate { it.id to it.description.anchors.take(2).joinToString(" / ").ifEmpty { it.id } }
        for(edge in atlas.routes.sortedByDescending { it.at }.take(30)) {
            val c=ui.card()
            ui.label(descriptions.getValue(edge.from)+"  →  "+descriptions.getValue(edge.to),c)
            ui.heading(edge.action,c)
            ui.label(edge.support.toString()+" observations   ·   "+edge.contradictions+" different outcomes",c)
            if(edge.stale) ui.label("Held after a change",c,14,ui.coral)
        }
    }
    private fun observations(op:JSONObject) {
        val pin=digest(op.toString())
        ui.page("Action evidence",op.getString("id"),"Forecasts",::forecasts)
        ui.label("Measured changes from this account. A forecast needs stable idle readings and a separate validation sample.")
        ui.work("Opening local trials",task={ Practice(account).use { it.recent(pin) } }) { records ->
            if(records.isEmpty()) ui.label("No variable effects evaluated yet. Observe the same route under different conditions.")
            ui.action("Review new observations") {
                require(GameAccessibilityService.instance?.playing!=true) { "Pause gameplay before running a review." }
                ui.work("Checking observed effects",task={
                    Practice(account).use { it.advance(16) { ResearchResources.admit(applicationContext) } }
                }) { count ->
                    if(count==0) ui.message("No pending trials or analysis is paused for device conditions")
                    observations(op)
                }
            }
            for(effect in records) {
                val report=effect.report
                val card=ui.card()
                ui.label(Date(effect.at).toString(),card,13)
                ui.heading(effect.metric,card)
                val status=when {
                    effect.active -> "Available in this context"
                    report.optString("status")=="CONTRADICTION" -> "The same inputs gave different outcomes"
                    report.optString("status")=="AMBIGUOUS" -> "Several rules fit"
                    report.optInt("controls")<report.optInt("observations") -> "Awaiting controlled observations"
                    else -> "Excluded from current plans"
                }
                ui.label(status,card,15,if(effect.active) ui.mint else ui.coral,true)
                ui.label(report.optInt("observations").toString()+" observed  ·  "+report.optInt("controls")+
                    " with idle comparison  ·  "+report.optInt("test")+" reserved",card,14)
                val names=report.optJSONObject("inputs")
                report.rows("candidates").firstOrNull()?.let { best ->
                    val translated=Regex("""\bv\d+\b""").replace(best.getString("rule")) { token ->
                        names?.optString(token.value,token.value)?:token.value
                    }
                    ui.label("Predicted change = "+translated,card,16,ui.ink)
                }
                if(effect.active) for((name,bound) in effect.limits)
                    ui.label(name+"   ·   "+bound.minimum+" to "+bound.maximum,card,14)
                report.optJSONObject("probe")?.let { experiment ->
                    val key=experiment.optString("variable")
                    ui.label("Observe variation in "+(names?.optString(key,key)?:key),card,14,ui.mint)
                }
            }
        }
    }

    private fun forecasts() {
        ui.page("Action forecasts",account.game.title,"Targets",::home)
        ui.label("Only confirmed results change your account. Forecasts guide search and never permit spending.")
        val operations=account.entries("operation.")
        if(operations.isEmpty()) ui.label("Authorize a route in Gameplay or review a Codex activity first.")
        for(op in operations) {
            val id=op.getString("id")
            val c=ui.card()
            ui.heading(id,c)
            ui.label("Proof   ·   "+op.getString("proof"),c)
            ui.action("Observed effects",Style.LINK,c) { observations(op) }
            if(op.optString("mode")=="FARM") {
                ui.label(op.getLong("yield").toString()+" × "+op.getString("item")+" per "+op.getLong("stamina")+" stamina",c)
                continue
            }
            val predicted=account.read("prediction.$id")
            val current=predicted.takeIf { it.optString("pin")==digest(op.toString()) }
            val outputs=current?.optJSONObject("definition")?.optJSONObject("outputs")
            for((name,n) in Pursuit.amounts(outputs)) ui.label("Forecast   ·   $name +$n",c)
            for(e in WorldEvidence.learned(account,op)) ui.label("Observed association   ·   "+e.fact+" +"+e.value+" across "+e.support+" outcomes",c)
            ui.action("Add expected gain",Style.LINK,c) {
                val form=ui.Sheet("Expected gain")
                val field=form.text("Visible counter label",max=96)
                val n=form.text("Units gained per verified action","1")
                form.show {
                    require(GameAccessibilityService.instance?.playing!=true)
                    val key=Pursuit.name(field())
                    require(Pursuit.valid(key))
                    val amount=n().toLongOrNull()?.takeIf { it>0 }?:error("Enter a positive quantity")
                    val values=(outputs?:JSONObject()).put(key,amount)
                    val next=obj("pin" to digest(op.toString()),"definition" to obj("outputs" to values))
                    account.save("prediction.$id",next)
                    forecasts()
                }
            }
            if(current!=null) ui.action("Clear forecast",Style.REMOVE,c) {
                require(GameAccessibilityService.instance?.playing!=true)
                check(account.store.edit().remove("prediction.$id").commit())
                forecasts()
            }
        }
    }
}
