package com.gamepilot

import android.app.Activity
import android.os.Bundle
import android.widget.LinearLayout
import com.gamepilot.StudioPage.Style
import org.json.JSONObject
import java.util.Date

/** Model designs are edition-scoped. No gameplay credentials or personal
 * history are copied into a design or used to generate a ranking. */
class MechanicsActivity:Activity() {
    private lateinit var ui:StudioPage
    private lateinit var edition:Edition
    private var name=""
    private var source:ProcessDocument.Source?=null
    private var model=blank()
    private var dirty=false
    private var offset=0
    private var query=""
    private val drafts by lazy { getSharedPreferences("laboratory.drafts.v1",MODE_PRIVATE) }
    private val editor by lazy { ProcessEditor(ui,{ model },::change,::design) }
    private val inquiries by lazy { InquiryPage(ui,edition,::library,::open) }
    private val reports by lazy { ProcessReports(ui,edition,::library) }
    private fun blank()=ProcessModel(ProcessModel.Clock.TURN,1,emptyMap(),emptyMap(),emptyList(),"")

    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        ui=StudioPage(this)
        val selected=runCatching { Edition(intent.getIntExtra("editionId",0),intent.getStringExtra("editionServer").orEmpty()) }
        if(selected.isFailure) { ui.message("Select a game in the laboratory"); finish(); return }
        edition=selected.getOrThrow()
        val key=intent.getStringExtra("model")
        val layer=runCatching { Authority.valueOf(intent.getStringExtra("layer").orEmpty()) }.getOrNull()
        when {
            savedInstanceState?.getBoolean("draft")==true && drafts.contains(edition.key) -> resumeDraft()
            savedInstanceState!=null && savedInstanceState.containsKey("key") -> open(savedInstanceState.getString("key")!!,
                Authority.valueOf(savedInstanceState.getString("layer")!!))
            key!=null && layer in ProcessDocument.layers -> open(key,requireNotNull(layer))
            intent.getBooleanExtra("inquiries",false) -> inquiries.list()
            else -> library()
        }
    }
    override fun onSaveInstanceState(outState:Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("draft",dirty)
        source?.let { outState.putString("key",it.key); outState.putString("layer",it.layer.name) }
    }
    override fun onDestroy() { ui.close(); super.onDestroy() }
    @Deprecated("For Android 12 and earlier")
    override fun onBackPressed()=ui.back()

    private fun library() {
        source=null
        dirty=false
        ui.page("Mechanics",edition.server,"Laboratory",::finish)
        ui.label("Use a local model to test a rule, compare alternatives or inspect changes over time.")
        if(drafts.contains(edition.key)) {
            val card=ui.card()
            ui.heading("Draft available",card)
            ui.action("Continue editing",Style.LINK,card,::resumeDraft)
            ui.action("Discard draft",Style.REMOVE,card) {
                ui.confirm("Discard draft?","Saved versions will be kept.","Discard") {
                    drafts.edit().remove(edition.key).apply()
                    library()
                }
            }
        }
        ui.action("Saved experiments",Style.SECONDARY,click={ history(0) })
        ui.action("Research inquiries",Style.SECONDARY,click=inquiries::list)
        ui.heading("Model library")
        ui.action(if(query.isEmpty()) "Search models" else "Search  ·  $query",Style.LINK) {
            val form=ui.Sheet("Find models")
            val field=form.text("Name or version",query)
            form.show("Search") { query=field(); offset=0; library() }
        }
        ui.primary("New model") {
            fun create() {
                val form=ui.Sheet("New model")
                val field=form.text("Model name",hint="What will you test?",max=128)
                form.show("Create") {
                    require(field().isNotBlank()) { "Name this model" }
                    name=field()
                    source=null
                    change(blank())
                    design()
                }
            }
            if(drafts.contains(edition.key)) ui.confirm("Replace your draft?","Only the current unfinished draft will be replaced.",
                "Continue",::create) else create()
        }
        val text=query
        val start=offset
        ui.work("Opening edition",task={
            GameBook.use(applicationContext,edition) { it.search(Domain.MECHANISM,null,text,start,20) }
        }) { result ->
            if(result.rows.isEmpty()) ui.label(if(text.isBlank()) "Create a model here or import one from Codex." else "No matching models.")
            for(entry in result.rows) {
                val c=ui.card()
                ui.label(entry.authority.name+"  ·  "+entry.version,c,13,ui.mint)
                ui.action(entry.title,Style.LINK,c) { open(entry.key,entry.authority) }
            }
            if(start>0) ui.action("Previous models") { offset=maxOf(0,start-20); library() }
            if(start+20<result.total) ui.action("Next models") { offset=start+20; library() }
        }
    }

    private fun open(key:String,layer:Authority) {
        ui.page("Opening model",edition.server,"Models",::library)
        ui.work("Reading definition",task={ GameBook.use(applicationContext,edition) { ProcessDocument.read(it,key,layer) } }) {
            name=it.title
            source=it
            model=it.model
            dirty=false
            design()
        }
    }
    private fun change(next:ProcessModel) {
        val content=obj("title" to name,"data" to ProcessDocument.encode(next),"pin" to source?.pin,
            "key" to source?.key,"layer" to source?.layer?.name)
        val stored=content.toString()
        require(stored.toByteArray().size<=ProcessDocument.MAX_BYTES) { "Split this model before adding more rules" }
        drafts.edit().putString(edition.key,stored).apply()
        model=next
        dirty=true
    }
    private fun resumeDraft() {
        ui.page("Restoring draft",edition.server,"Models",::library)
        ui.work("Checking the saved version",task={
            val draft=JSONObject(requireNotNull(drafts.getString(edition.key,null)))
            val previous=if(draft.has("pin")) GameBook.use(applicationContext,edition) { book ->
                val key=draft.getString("key")
                val layer=Authority.valueOf(draft.getString("layer"))
                val existing=book.read(Domain.MECHANISM,layer,key)
                if(existing?.getString("fingerprint")==draft.getString("pin")) ProcessDocument.read(book,key,layer) else null
            } else null
            Triple(draft.getString("title"),ProcessDocument.decode(draft.getJSONObject("data")),previous)
        }) { (title,definition,previous) ->
            name=title
            model=definition
            source=previous
            dirty=true
            design()
        }
    }

    private fun design() {
        ui.page(name,if(dirty) "DRAFT" else edition.server,"Models",::library)
        val previous=source
        if(previous!=null) ui.label(previous.layer.name+"  ·  "+previous.origin+"  ·  "+previous.version)
        if(!dirty) previous?.inquiry?.let { question ->
            ui.action("Evidence and alternatives",Style.LINK) { inquiries.detail(question,::design) }
        }
        if(previous!=null && previous.layer!=Authority.DESIGN && !dirty)
            ui.label("Your changes will be saved as a separate design.",color=ui.mint)
        if(!dirty && drafts.contains(edition.key)) {
            ui.label("Another draft is open. Resume or discard it before editing this model.",color=ui.coral)
            ui.action("Review draft",click=::resumeDraft)
            if(previous!=null) ui.primary("Run experiment") { reports.setup(previous,::design) }
            return
        }
        val summary=ui.card()
        ui.label(model.clock.name+"  ·  Ends at "+model.horizon,summary,15,ui.mint,true)
        ui.action("Time and duration",Style.LINK,summary,editor::timing)
        if(model.initial.isNotEmpty() || model.derived.isNotEmpty()) {
            ui.action("Measure  ·  "+model.metric.ifEmpty { "Choose output" },Style.SECONDARY,summary,editor::metric)
        }
        ui.heading("Initial values")
        if(model.initial.isEmpty()) ui.label("Add numbers that can change during a run. Use a short name for each one.")
        else variables(model.initial,false)
        ui.action("Add input") { editor.variable(false) }
        ui.heading("Calculated values")
        if(model.derived.isNotEmpty()) variables(model.derived,true)
        ui.action("Add formula") { editor.variable(true) }
        ui.action("Expression guide",Style.LINK,click=::guide)
        ui.heading("Timeline")
        if(model.events.isEmpty()) ui.label("A model without events evaluates once at the end of the clock.")
        val list=ui.card()
        fun events(start:Int) {
            list.removeAllViews()
            for((i,step) in model.events.withIndex().drop(start).take(16)) {
                val at=step.after?.let { "After $it" } ?: "Start"
                ui.label(at+"  +"+step.delay+"  ·  "+step.repetitions+" attempt(s)",list,13)
                ui.action(step.id+"   ·   "+step.outcomes.size+" outcome(s)",Style.LINK,list) { editor.showEvent(i) }
            }
            if(start>0) ui.action("Previous events",Style.LINK,list) { events(start-16) }
            if(start+16<model.events.size) ui.action("More events",Style.LINK,list) { events(start+16) }
        }
        if(model.events.isNotEmpty()) events(0) else list.visibility=android.view.View.GONE
        ui.action("Add event") {
            require(model.initial.isNotEmpty()) { "Add a starting value first" }
            editor.event()
        }
        ui.action("Save a copy",Style.LINK) { save(true) }
        if(dirty) {
            ui.action("Rename draft",Style.LINK) {
                val form=ui.Sheet("Rename draft")
                val field=form.text("Name",name,max=128)
                form.show { require(field().isNotBlank()); name=field(); change(model); design() }
            }
            ui.primary("Validate and save") { save(false) }
        } else if(previous!=null) {
            ui.action("Inspect dependencies",Style.LINK) { reports.dependencies(previous,::design) }
            ui.primary("Run experiment") { reports.setup(previous,::design) }
        }
    }

    private fun variables(entries:Map<String,String>,formula:Boolean) {
        val card=ui.card()
        fun render(start:Int) {
            card.removeAllViews()
            entries.asSequence().drop(start).take(18).forEach { (key,value) ->
                ui.action(key+"   =   "+value.take(128),Style.LINK,card) {
                    ui.choose(key,listOf("Edit","Use as measurement","Remove")) { choice ->
                        when(choice) {
                            0 -> editor.variable(formula,key)
                            1 -> { change(model.copy(metric=key)); design() }
                            else -> editor.removeVariable(key)
                        }
                    }
                }
            }
            if(start>0) ui.action("Previous variables",Style.LINK,card) { render(start-18) }
            if(start+18<entries.size) ui.action("More variables",Style.LINK,card) { render(start+18) }
        }
        render(0)
    }
    private fun save(copy:Boolean) {
        require(model.metric.isNotBlank()) { "Add a value and choose a measurement" }
        fun complete(title:String) {
            val selected=model
            val previous=source
            val pending=drafts.getString(edition.key,null)
            ui.work("Validating and saving",false,{
                GameBook.use(applicationContext,edition) { ProcessDocument.save(it,title,selected,previous) }
            }) { stored ->
                if(pending!=null && drafts.getString(edition.key,null)==pending) drafts.edit().remove(edition.key).apply()
                source=stored
                name=stored.key
                model=stored.model
                dirty=false
                design()
            }
        }
        if(copy) {
            val form=ui.Sheet("Save a copy")
            val field=form.text("New name",max=128)
            form.show("Save") { require(field().isNotBlank() && field()!=name); complete(field()) }
        } else complete(name)
    }
    private fun guide() {
        ui.page("Expression guide","FORMULAS","Design",::design)
        for((title,example,detail) in listOf(
            Triple("Arithmetic","(base + bonus) * 1.15","Use +, −, *, /, %, ^ and parentheses. Powers require whole exponents. Enter a standard minus sign for subtraction."),
            Triple("Conditions","if(cost > 0 && stock >= cost, stock - cost, stock)","Use <, >, <=, >=, ==, !=, &&, || and !. Zero is false. Only the chosen branch runs."),
            Triple("Rounding","round(value, 2)","Choose floor, ceil or round. Ties round to even with 34 significant digits for arithmetic."),
            Triple("Scaling","curve(level, 1, 10, 5, 20, 12, 100)","Enter ordered pairs of input and output after the variable. The curve interpolates linearly and holds the endpoint values."),
            Triple("Limits","clamp(health + gain, 0, cap)","Use abs, min, max or clamp. lerp(start, end, ratio) interpolates between two values."),
            Triple("Time","if(elapsed >= 100, 2, 1)","Use elapsed for the clock value at the current event or the end of the simulation."))) {
            val panel=ui.card()
            ui.heading(title,panel)
            ui.label(example,panel,16,ui.mint).setTextIsSelectable(true)
            ui.label(detail,panel)
        }
    }
    private fun history(start:Int) {
        ui.page("Experiments",edition.server,"Models",::library)
        ui.work("Reading experiment history",task={
            GameBook.use(applicationContext,edition) { book ->
                book.list(Domain.EXPERIMENT,Authority.SIMULATION).filter {
                    it.getJSONObject("data").optString("engine")==ProcessEngine.VERSION
                }.map {
                    Triple(it.getString("key"),it.getJSONObject("data").getString("title"),it.getLong("recorded"))
                }.sortedByDescending { it.third }.drop(start).take(21).toList()
            }
        }) { entries ->
            if(entries.isEmpty()) ui.label("Completed experiments will appear here with their exact rules and trial seeds.")
            entries.take(20).forEach { (key,title,at) ->
                val panel=ui.card()
                ui.label(Date(at).toString(),panel,13)
                ui.action(title,Style.LINK,panel) { reports.replay(key) { history(start) } }
            }
            if(start>0) ui.action("Newer experiments") { history(start-20) }
            if(entries.size>20) ui.action("Older experiments") { history(start+20) }
        }
    }
}
