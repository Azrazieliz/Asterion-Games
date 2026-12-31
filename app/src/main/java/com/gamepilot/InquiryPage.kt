package com.gamepilot

import com.gamepilot.StudioPage.Style
import org.json.JSONObject

/** Edition research only. Private action samples are presented separately
 * inside the account and are never exported with this library. */
internal class InquiryPage(private val ui:StudioPage,private val edition:Edition,
                           private val back:()->Unit,private val open:(String,Authority)->Unit) {
    private val context=ui.activity.applicationContext
    private var query=""
    private var start=0
    private fun account()=Profiles.all(context).firstOrNull { Edition.of(context,it)==edition }?.let { AccountState(context,it) }
    private data class Item(val key:String,val name:String,val status:String,val version:String)
    private fun state(code:String)=when(code) {
        "PREDICTIVE" -> "Fits reserved observations"
        "AMBIGUOUS" -> "Several explanations"
        "SPARSE" -> "Needs more examples"
        "CONSTANT" -> "No variation observed"
        "CONTRADICTION" -> "Conflicting outcomes"
        "ARCHIVED" -> "Source withdrawn"
        else -> "No verified prediction"
    }
    fun list() {
        ui.page("Inquiries",edition.server,"Mechanics",back)
        ui.label("Research checks how columns in a table vary together. An association on its own cannot establish cause.")
        ui.action(query.ifBlank { "Find a measurement" },Style.LINK) {
            val form=ui.Sheet("Find inquiries")
            val field=form.text("Subject or measurement",query)
            form.show("Find") { query=field(); start=0; list() }
        }
        val text=query
        val from=start
        ui.work("Checking evidence",task={
            val current=account()
            val n=current?.let { a -> ResearchCatalog(a).use { StudyQueue(it.readableDatabase,edition).pending() } }?:0
            val rows=GameBook.use(context,edition) { book ->
                StudyQueue.queries(book).map { row ->
                    if(Thread.currentThread().isInterrupted) throw InterruptedException()
                    val data=row.getJSONObject("data")
                    Item(row.getString("key"),data.optString("name"),data.optString("status"),row.getString("version"))
                }.filter { it.name.contains(text,true) }.sortedBy { it.name }.toList()
            }
            Triple(current,n,rows)
        }) { (a,pending,rows) ->
            if(a!=null && pending>0) {
                val count=minOf(pending,12)
                ui.label("$pending questions queued for local analysis",color=ui.mint)
                ui.primary("Investigate  ·  $count") {
                    ui.work("Testing explanations",task={ progress ->
                        var n=0
                        while(n<count && StudyQueue.advance(a,1) { ResearchResources.admit(context) }==1) {
                            n++
                            progress(n,count)
                        }
                        n
                    }) { done ->
                        if(done==0) ui.message("Analysis paused. Check battery, temperature and active gameplay.")
                        list()
                    }
                }
            }
            if(rows.isEmpty() && pending==0) ui.label(if(text.isBlank())
                "Add a source with measured values in Research. Each numeric table can lead to several testable questions."
                else "No inquiries match this search.")
            for(row in rows.drop(from).take(16)) {
                val card=ui.card()
                ui.label(state(row.status)+"  ·  "+row.version,card,13,if(row.status=="CONTRADICTION") ui.coral else ui.mint)
                ui.action(row.name,Style.LINK,card) { detail(row.key,::list) }
            }
            if(from>0) ui.action("Previous inquiries") { start=maxOf(0,from-16); list() }
            if(from+16<rows.size) ui.action("More inquiries") { start=from+16; list() }
        }
    }

    private fun assignments(values:JSONObject)=values.keys().asSequence().joinToString("   ·   ") { it+" = "+values.getString(it) }
    fun detail(key:String,returnTo:()->Unit) {
        ui.page("Evidence",edition.server,"Return",returnTo)
        ui.work("Opening inquiry",task={
            GameBook.use(context,edition) { book ->
                requireNotNull(book.read(Domain.EXPERIMENT,Authority.HYPOTHESIS,key)) { "Inquiry unavailable" }
                    .getJSONObject("data")
            }
        }) { data ->
            ui.heading(data.optString("name"))
            ui.label(state(data.optString("status")),color=ui.mint,bold=true)
            if(data.optBoolean("archived")) return@work
            val stats=ui.card()
            ui.label(data.optInt("train").toString()+" training  ·  "+data.optInt("test")+" reserved  ·  "+
                data.optInt("duplicates")+" repeated",stats,15,ui.ink)
            ui.label("Compared "+data.optInt("examined")+" fits. Error is measured against the training range.",stats,14)
            if(data.optBoolean("sampled")) ui.label("Only a sample fit in this run. No model was published.",stats,14,ui.coral)
            for(c in data.rows("contradictions")) {
                ui.label(c.optString("row"),size=13,color=ui.coral)
                ui.label(assignments(c.getJSONObject("inputs"))+"  →  "+c.getString("output"))
            }
            val candidates=data.rows("candidates")
            val target=data.getString("target")
            if(candidates.isNotEmpty()) ui.heading("Candidate rules")
            for((index,c) in candidates.withIndex()) {
                val card=ui.card()
                ui.label(if(c.optBoolean("reported")) "Reported in the source" else "Inferred from observations",card,13,ui.mint)
                ui.label(target+" = "+c.getString("rule"),card,17,ui.ink,true)
                fun err(k:String)="%.3g%%".format(java.util.Locale.ROOT,c.getDouble(k)*100)
                ui.label("Fit "+err("fit")+"   ·   Reserved "+err("test")+"   ·   Worst "+err("max"),card,14)
                if(index==0 && data.has("model")) ui.action("Open in laboratory",Style.LINK,card) {
                    open(data.getString("model"),Authority.HYPOTHESIS)
                }
            }
            data.optJSONObject("probe")?.let { p ->
                val card=ui.card()
                ui.heading("Next observation",card)
                ui.label(p.getString("reason"),card,14,ui.mint)
                ui.label(assignments(p.getJSONObject("inputs")),card)
                ui.label("Expected "+target+"  ·  "+p.words("outcomes").distinct().joinToString(" or "),card,16,ui.ink)
                ui.label("These are simulated alternatives. No game action has been requested.",card,13)
            }
            ui.heading("Source tables")
            for(s in data.rows("sources")) {
                ui.label(s.getString("id")+"  ·  "+s.getString("url"),size=14,color=ui.ink)
                ui.label(s.getString("locator")+"  ·  "+s.getString("pin").take(12),size=13)
            }
        }
    }
}
