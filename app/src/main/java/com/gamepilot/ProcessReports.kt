package com.gamepilot

import android.graphics.Canvas
import android.graphics.Paint
import android.os.PowerManager
import android.view.View
import android.widget.LinearLayout
import com.gamepilot.StudioPage.Style
import java.math.BigDecimal
import java.math.MathContext
import java.util.concurrent.TimeUnit

/** The whiskers show the sampled range, the band covers the central 90%
 * and the dot marks the mean. Every mark has a textual equivalent. */
internal class DistributionPlot(private val ui:StudioPage,private val sample:ProcessStudy.Summary,
                                private val left:BigDecimal,private val right:BigDecimal):View(ui.activity) {
    private val pen=Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap=Paint.Cap.ROUND }
    init {
        minimumHeight=ui.dp(52)
        contentDescription="Minimum "+sample.minimum+", fifth percentile "+sample.low+", median "+sample.median+
            ", 95th percentile "+sample.high+", maximum "+sample.maximum+", mean "+sample.mean
    }
    override fun onDraw(canvas:Canvas) {
        super.onDraw(canvas)
        val y=height*.5f
        val span=right.subtract(left)
        val inset=ui.dp(10).toFloat()
        fun x(value:BigDecimal)=if(span.signum()==0) width*.5f
            else inset+value.subtract(left).divide(span,MathContext.DECIMAL64).toFloat()*(width-2*inset)
        pen.color=ui.base
        pen.strokeWidth=ui.dp(4).toFloat()
        canvas.drawLine(inset,y,width-inset,y,pen)
        pen.color=ui.quiet
        pen.strokeWidth=ui.dp(2).toFloat()
        canvas.drawLine(x(sample.minimum),y,x(sample.maximum),y,pen)
        pen.color=ui.mint
        pen.alpha=105
        pen.strokeWidth=ui.dp(14).toFloat()
        canvas.drawLine(x(sample.low),y,x(sample.high),y,pen)
        pen.color=ui.mint
        pen.strokeWidth=ui.dp(2).toFloat()
        canvas.drawLine(x(sample.median),y-ui.dp(12),x(sample.median),y+ui.dp(12),pen)
        pen.color=ui.base
        canvas.drawCircle(x(sample.mean),y,ui.dp(7).toFloat(),pen)
        pen.color=ui.ink
        canvas.drawCircle(x(sample.mean),y,ui.dp(5).toFloat(),pen)
    }
}

internal class ProcessReports(private val ui:StudioPage,private val edition:Edition,private val library:()->Unit) {
    private val context=ui.activity.applicationContext
    private fun show(n:BigDecimal):String {
        val rounded=n.round(MathContext(10)).stripTrailingZeros()
        val magnitude=rounded.precision()-rounded.scale()
        return if(magnitude in -5..16) rounded.toPlainString() else rounded.toEngineeringString()
    }
    private fun gate():()->Boolean {
        var next=0L
        var available=true
        return {
            val now=System.nanoTime()
            if(now-next>=0L || next==0L) {
                val power=context.getSystemService(PowerManager::class.java)
                val memory=android.app.ActivityManager.MemoryInfo()
                context.getSystemService(android.app.ActivityManager::class.java)?.getMemoryInfo(memory)
                available=GameAccessibilityService.instance?.playing!=true && !memory.lowMemory &&
                    (power?.currentThermalStatus ?: 0)<PowerManager.THERMAL_STATUS_MODERATE
                next=now+TimeUnit.SECONDS.toNanos(1)
            }
            if(!available) error("Pause gameplay and wait for the phone to cool or free memory, then retry.")
            true
        }
    }

    fun dependencies(source:ProcessDocument.Source,back:()->Unit) {
        ui.page("Rule dependencies",source.key,"Model",back)
        ui.work("Inspecting calculation",task={
            val engine=ProcessEngine(source.model)
            val state=engine.graph.start(source.model.initial.mapValues { NumericRule.decimal(it.value) }+
                (ProcessModel.CURRENT_TIME to BigDecimal.ZERO))
            engine.graph to state.values
        }) { (graph,initial) ->
            fun inspect(key:String) {
                ui.body.removeAllViews()
                ui.heading(key)
                val card=ui.card()
                ui.label("Initial value",card)
                ui.label(initial.getValue(key).toString(),card,19,ui.mint,true).setTextIsSelectable(true)
                val rule=graph.rules[key]
                if(rule==null) ui.label(if(key==ProcessModel.CURRENT_TIME) "Simulation clock" else "Initial input",card)
                else {
                    ui.label(rule.source,card,17,ui.ink).setTextIsSelectable(true)
                    ui.heading("Uses these values")
                    rule.references.forEach { ref -> ui.action(ref+"    "+show(initial.getValue(ref))) { inspect(ref) } }
                }
                val all=graph.dependencies(key)
                if(all.isNotEmpty()) ui.label("All upstream inputs and rules   ·   "+all.joinToString())
                val events=source.model.events.filter { e -> e.outcomes.any { key in it.assign } }
                if(events.isNotEmpty()) ui.label("Changed by   ·   "+events.joinToString { it.id })
                ui.action("Inspect another value",Style.LINK) {
                    val keys=graph.keys.sorted()
                    ui.choose("Choose a value",keys) { inspect(keys[it]) }
                }
            }
            inspect(source.model.metric)
        }
    }

    fun setup(source:ProcessDocument.Source,back:()->Unit) {
        ui.page("Experiment",source.key,"Model",back)
        val model=source.model
        val c=ui.card()
        ui.label("MEASURE",c,12,ui.mint,true)
        ui.heading(model.metric,c)
        ui.label(model.clock.name+"  ·  End "+model.horizon+"  ·  "+model.events.size+" event(s)",c)
        ui.label("Source   ·   "+source.origin+"  ·  "+source.version,c,13)
        ui.label("Predictions depend on the rules in this model. A good fit alone cannot establish the game mechanic.")
        ui.heading("Comparison")
        if(model.initial.isNotEmpty()) {
            ui.action("Vary an input") {
                val list=model.initial.keys.sorted()
                ui.choose("Input",list) { index -> settings(source,list[index],back) }
            }
            ui.label("The baseline and each alternative share the same trial seeds. Only the selected input changes.")
        }
        ui.action("Check against an observation") { observation(source) }
        ui.action("Review rule dependencies",Style.LINK) { dependencies(source) { setup(source,back) } }
        ui.primary("Run baseline") { settings(source,null,back) }
    }
    private fun settings(source:ProcessDocument.Source,key:String?,back:()->Unit) {
        val form=ui.Sheet(if(key==null) "Baseline" else "Vary $key")
        val values=if(key==null) null else {
            form.info("Baseline   ·   "+source.model.initial.getValue(key))
            form.text("Alternative values","",hint="Comma or line separated",lines=2)
        }
        val count=form.text("Trials per condition",if(source.model.events.any { it.outcomes.size>1 }) "100" else "1")
        val seed=form.text("Random seed","1")
        form.info("Runs locally. Results are saved in this edition and can be replayed.")
        form.show("Run") {
            val n=count().toIntOrNull()?.takeIf { it in 1..100000 } ?:error("Choose 1–100,000 trials")
            val start=seed().toLongOrNull() ?:error("Choose a whole number for the seed")
            val points=values?.invoke()?.split(',', '\n')?.map { NumericRule.decimal(it.trim()) }.orEmpty()
            require(points.size<128 && (points.size+1)*n<=200000) { "Reduce trials or comparison points" }
            val model=source.model
            ui.work("Running experiment",task={ progress ->
                val engine=ProcessEngine(model)
                val available=gate()
                val report=if(key!=null) ProcessStudy.sensitivity(engine,key,points,n,start,available,progress)
                    else ProcessStudy.compare(engine,listOf(ProcessStudy.Condition("Baseline",emptyMap())),n,start,available,progress)
                if(Thread.currentThread().isInterrupted) throw InterruptedException()
                GameBook.use(context,edition) { ProcessDocument.record(it,source,report) }
                report
            }) { study -> results(source.key,model,study,false) { setup(source,back) } }
        }
    }

    private fun observation(source:ProcessDocument.Source) {
        val form=ui.Sheet("Compare an observation")
        val model=source.model
        val measured=form.text("Observed "+model.metric,hint="Enter the measured number",max=128)
        val count=form.text("Prediction trials",if(model.events.any { it.outcomes.size>1 }) "200" else "1")
        form.info("Uses the baseline inputs. This one-off check does not save account data or change the model.")
        form.show("Compare") {
            val target=NumericRule.decimal(measured())
            val n=count().toIntOrNull()?.takeIf { it in 1..100000 } ?:error("Check trial count")
            ui.work("Comparing observation",task={
                ProcessStudy.validate(ProcessEngine(model),listOf(ProcessStudy.Observation("Manual",emptyMap(),target)),n,1,gate())
            }) { result ->
                val item=result.residuals.single()
                val c=ui.card()
                ui.heading(if(item.outsideCentralRange) "Outside the central range" else "Within the central range",c)
                ui.label("Observed   "+show(target)+"    ·    Predicted mean   "+show(item.expected.mean),c)
                ui.label("Mean error   "+show(item.error)+"    ·    Central 90%   "+show(item.expected.low)+" to "+show(item.expected.high),c)
                ui.label("$n trials  ·  Seed 1. Check conditions and repeat before drawing a conclusion.",c,13)
            }
        }
    }

    fun replay(key:String,back:()->Unit) {
        ui.work("Replaying saved study",task={ progress ->
            val snapshot=GameBook.use(context,edition) { book ->
                requireNotNull(book.read(Domain.EXPERIMENT,Authority.SIMULATION,key)).getJSONObject("data")
            }
            Triple(snapshot.getString("title"),ProcessDocument.decode(snapshot.getJSONObject("model")),
                ProcessDocument.replay(snapshot,gate(),progress))
        }) { (name,model,study) -> results(name,model,study,true,back) }
    }

    private fun results(title:String,model:ProcessModel,study:ProcessStudy.Comparison,replay:Boolean,back:()->Unit) {
        ui.page(model.metric,title,if(replay) "History" else "Experiment",back)
        ui.label(if(replay) "Saved results reproduced" else "Simulation saved",color=ui.mint,bold=true)
        ui.label(study.trials.toString()+" trials per condition   ·   Seed "+study.seed+"   ·   "+model.clock.name+" "+model.horizon)
        val left=study.results.minOf { it.distribution.minimum }
        val right=study.results.maxOf { it.distribution.maximum }
        ui.label("Shared scale "+show(left)+" to "+show(right)+". The band shows the central 90% of outcomes, the line marks the median and the dot marks the mean.",size=14)
        val results=LinearLayout(ui.activity).apply { orientation=LinearLayout.VERTICAL; ui.body.addView(this) }
        fun render(offset:Int) {
            results.removeAllViews()
            for((i,run) in study.results.withIndex().drop(offset).take(12)) {
                val c=ui.card(results)
                val label=run.condition.inputs.entries.joinToString { it.key+" = "+show(it.value) }
                ui.label(label.ifEmpty { run.condition.name },c,15,ui.mint,true)
                val s=run.distribution
                ui.label(show(s.mean),c,24,ui.ink,true)
                c.addView(DistributionPlot(ui,s,left,right),LinearLayout.LayoutParams(-1,ui.dp(50)))
                ui.label("Median   "+show(s.median)+"   ·   Central 90%   "+show(s.low)+" to "+show(s.high),c,14)
                if(i>0) {
                    val d=run.change
                    ui.label("Mean difference   "+show(d.mean),c,16,ui.ink,true)
                    ui.label("Higher   "+run.increased+"   ·   Lower   "+run.decreased+
                        "   ·   Tied   "+(study.trials-run.increased-run.decreased),c,14)
                    if(d.standardError?.signum()==0) ui.label("No variation in the paired differences sampled.",c,13)
                    else if(d.lower95!=null) ui.label("Approximate 95% interval for the mean difference    "+
                        show(d.lower95!!)+" to "+show(d.upper95!!),c,13)
                }
                ui.action("Inspect first trial",Style.LINK,c) {
                    trace(model,run) { results(title,model,study,replay,back) }
                }
            }
            if(offset>0) ui.action("Previous conditions",Style.LINK,results) { render(offset-12) }
            if(offset+12<study.results.size) ui.action("Next conditions",Style.LINK,results) { render(offset+12) }
        }
        render(0)
        if(study.trials>1) ui.label("Intervals use paired trial differences and a t approximation. Rare outcomes may be absent from the sample.",size=13)
        ui.primary("Return to models",library)
    }

    private fun trace(model:ProcessModel,run:ProcessStudy.Result,back:()->Unit) {
        ui.page("Trial details",run.condition.name,"Results",back)
        val first=run.first
        ui.label("Trial seed   "+first.seed+"   ·   "+first.fired+" of "+first.processed+" events fired")
        ui.heading("End state")
        val values=ui.card()
        ui.label(model.metric+"    "+first.score,values,18,ui.mint,true)
        ui.action("Inspect any variable",Style.LINK,values) {
            val keys=first.final.keys.sorted()
            ui.choose("End state",keys) {
                val key=keys[it]
                ui.label(key+"   =   "+first.final.getValue(key),values,15,ui.ink).setTextIsSelectable(true)
                model.derived[key]?.let { rule -> ui.label(rule,values) }
            }
        }
        if(first.trace.isNotEmpty()) ui.heading("Event trace")
        if(first.trace.size<first.processed) ui.label("Showing the first "+first.trace.size+" of "+first.processed+" events.")
        for(entry in first.trace) {
            val c=ui.card()
            ui.label(model.clock.name+" "+entry.time+"    ·    "+entry.event,c,14,ui.mint)
            ui.label(entry.result,c,16,if(entry.skipped) ui.quiet else ui.ink,true)
            if(entry.changes.isNotEmpty()) ui.label(entry.changes.entries.joinToString("    ") { it.key+" ← "+show(it.value) },c)
            ui.label(model.metric+"    "+show(entry.measurement),c,14)
        }
    }
}
