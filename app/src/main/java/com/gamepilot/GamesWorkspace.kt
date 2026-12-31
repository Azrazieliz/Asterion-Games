package com.gamepilot

import android.app.Activity
import net.gamecodex.app.MainActivity as LegacyCodexActivity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Date
import java.util.concurrent.Executors

class GamesWorkspace:Activity() {
    private val worker=Executors.newSingleThreadExecutor()
    private lateinit var body:LinearLayout
    private lateinit var profile:GameProfile
    private val account get()=AccountState(this,profile)
    private var page="Codex"
    private var generation=0
    private fun dp(i:Int)=(i*resources.displayMetrics.density).toInt()
    private fun text(s:String,title:Boolean=false)=TextView(this).apply {
        text=s
        setTextColor(if(title) Color.rgb(118,216,214) else Color.rgb(230,235,246))
        textSize=if(title) 19f else 15f
        setPadding(dp(6),dp(10),dp(6),dp(10))
        setTextIsSelectable(true)
        body.addView(this)
    }
    private fun button(label:String,parent:LinearLayout=body,click:()->Unit) {
        parent.addView(Button(this).apply {
            isAllCaps=false
            text=label
            setOnClickListener { safe(click) }
        })
    }
    private fun toggle(label:String,initial:Boolean,update:(Boolean)->Unit) {
        body.addView(Switch(this).apply {
            text=label; isChecked=initial; minHeight=dp(52)
            setOnCheckedChangeListener { _,v -> safe { update(v) } }
        })
    }
    private fun safe(block:()->Unit) {
        try { block() } catch(e:Exception) { Toast.makeText(this,e.message?:e.javaClass.simpleName,Toast.LENGTH_LONG).show() }
    }
    private fun dialog(title:String,secret:Boolean=false,initial:String="",hint:String="",save:(String)->Unit) {
        val field=EditText(this).apply {
            this.hint=hint
            setText(initial)
            if(secret) {
                inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
                isSaveEnabled=false
            }
        }
        AlertDialog.Builder(this).setTitle(title).setView(field).setNegativeButton("Cancel",null)
            .setPositiveButton("Apply") { _,_ -> safe { save(field.text.toString().trim()) } }.show()
    }
    private fun choose(title:String,items:List<String>,selected:(String)->Unit) {
        AlertDialog.Builder(this).setTitle(title).setItems(items.toTypedArray()) { _,i -> safe { selected(items[i]) } }.show()
    }
    private fun <T> work(task:()->T,render:(T)->Unit) {
        val at=generation
        val status=text("Working locally…")
        worker.submit {
            val result=runCatching(task)
            runOnUiThread {
                if(at==generation && !isDestroyed) {
                    status.visibility=View.GONE
                    result.onSuccess { safe { render(it) } }.onFailure { text("Unavailable · "+(it.message?:it.javaClass.simpleName)) }
                }
            }
        }
    }
    private fun <T> book(task:(GameBook)->T,render:(T)->Unit) {
        val edition=account.edition
        work({ GameBook.use(applicationContext,edition,task) },render)
    }
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        val games=Profiles.all(this)
        val noWorld=GameProfile(-1,"NoWorld · False Horizon","",0,0,false,emptyList())
        val id=intent.getIntExtra("game",22)
        profile=games.firstOrNull { it.id==id }?:noWorld
        page=intent.getStringExtra("page")?:"Codex"
        val root=LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(13,20,33))
            fitsSystemWindows=true
            setPadding(dp(14),dp(10),dp(14),dp(12))
        }
        val choices=games+noWorld
        root.addView(Spinner(this).apply {
            adapter=ArrayAdapter(this@GamesWorkspace,android.R.layout.simple_spinner_dropdown_item,choices.map { it.title })
            setSelection(choices.indexOf(profile))
            onItemSelectedListener=object:AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent:AdapterView<*>?) {}
                override fun onItemSelected(parent:AdapterView<*>?,view:View?,position:Int,rowId:Long) {
                    if (profile.id != choices[position].id) {
                        profile = Profiles.all(this@GamesWorkspace).firstOrNull { it.id == choices[position].id } ?: noWorld
                        selectedDomain = Domain.CHARACTER
                        query = ""; layer = null; offset = 0
                        page="Codex"; show()
                    }
                }
            }
        })
        val nav=LinearLayout(this)
        listOf("Codex","Gameplay","Research","Laboratory","History").forEach { label ->
            button(label,nav) { page=label; show() }
        }
        root.addView(HorizontalScrollView(this).apply { addView(nav) })
        body=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply { addView(body) },LinearLayout.LayoutParams(-1,0,1f))
        setContentView(root)
        show()
    }
    override fun onResume() {
        super.onResume()
        if (!::profile.isInitialized || profile.id < 0) return
        val updated = Profiles.all(this).singleOrNull { it.id == profile.id } ?: return
        if (updated != profile) { profile = updated; show() }
    }
    override fun onDestroy() { generation++; worker.shutdownNow(); super.onDestroy() }
    private fun show() {
        generation++
        (body.parent as? ScrollView)?.scrollTo(0, 0)
        body.removeAllViews()
        val a=account
        text("$page   /   ${a.edition.server}",true)
        if(a.edition.server=="Unknown" && !profile.secondary) button("Set the game edition") {
            dialog("Edition code · separate knowledge and player records",hint="JP, Global, EU or a regional code") { code ->
                val edition=Edition(profile.gameId,code)
                require(edition.server!="Unknown")
                val all=Profiles.all(this)
                require(profile in all)
                require(GameAccessibilityService.instance?.playing!=true) { "Pause gameplay before changing editions" }
                val next=profile.copy(editionCode=edition.server,enabled=false)
                Profiles.save(this,all.map { if(it.id==profile.id) next else it })
                GameAccounts.foregroundChanged()
                Scheduler.schedule(this,next)
                profile=next
                show()
            }
        }
        if(profile.id == -1 && page !in listOf("Codex","Laboratory")) {
            text("Original source access only. NoWorld controls its own combat.")
            return
        }
        when(page) {
            "Gameplay" -> gameplay(a)
            "Research" -> research(a)
            "Laboratory" -> lab(a)
            "History" -> {
                text(SessionStatus.description(this))
                text(GoalLedger(this).report(profile.id))
                listOf("proof.","experience.","history.","path.").forEach { prefix ->
                    val rows=a.entries(prefix).sortedByDescending { it.optLong("at") }
                    if(rows.isNotEmpty()) button("$prefix · ${rows.size}") { text(JSONArray(rows).toString(2)) }
                }
                a.entries("learning.").sortedByDescending { it.optLong("at") }.forEach { revision ->
                    val path=revision.getString("path")
                    val current=a.read("path.$path")
                    button("Revision "+revision.getString("revision").take(12)+" · "+Date(revision.getLong("at"))) {
                        text(revision.toString(2))
                    }
                    if(current.optString("revision")==revision.getString("revision"))
                        button("Roll back route preference") { Mastery.revert(a,path); show() }
                    if(current.optBoolean("held")) button("Resume route evaluation") {
                        a.save("path.$path",current.put("held",false))
                        show()
                    }
                }
                text(a.read("lastAction").toString(2))
                text(Events.history(this))
            }
            else -> encyclopedia(a)
        }
    }
    private fun gameplay(a:AccountState) {
        button("Target strategy") { startActivity(Intent(this,PursuitActivity::class.java).putExtra("profile",profile.id).putExtra("scope",a.scope)) }
        text(SessionStatus.description(this))
        button("Give an instruction") {
            dialog("Instruction · "+profile.title,hint="Enable events, schedule daily at 07:00, 周回を有効にして") { input ->
                val request=Instructions.parse(this,profile,input)
                AlertDialog.Builder(this).setTitle("Review instruction").setMessage(request.explanation)
                    .setNegativeButton("Cancel",null).setPositiveButton("Apply") { _,_ -> safe {
                        val response=request.perform()
                        profile=Profiles.all(this).single { it.id==profile.id }
                        show()
                        AlertDialog.Builder(this).setMessage(response).setPositiveButton("OK",null).show()
                    } }.show()
            }
        }
        text("Routine · %02d:%02d · ${profile.zoneLabel} · %s".format(profile.hour,profile.minute,if(profile.enabled) "scheduled" else "manual"))
        if (profile.enabled) {
            val next = profile.calendar.next(java.time.Instant.now()).atZone(profile.calendar.zone)
            text("Next run · " + next.format(java.time.format.DateTimeFormatter.ofPattern("EEE d MMM, HH:mm z")))
        }
        button("Schedule and server resets") {
            startActivity(Intent(this, AdvancedSettingsActivity::class.java).putExtra("edit_game_id", profile.id))
        }
        PlayMode.entries.forEach { mode -> toggle(mode.name,a.enabled(mode)) {
            a.store.edit().putBoolean(mode.name,it).commit()
            Opportunity.restore(this)
        }}
        button("Run authorized objectives") {
            check(AutomationControl.running(this)) { "Resume automation first" }
            requireNotNull(GameAccessibilityService.instance) { "Accessibility controller unavailable" }.enqueue(profile)
        }
        val heldJobs = ScheduledJobs.held(this, profile)
        if (heldJobs == null) text("The saved queue is unreadable. Export a backup before using Off to clear pending work.")
        heldJobs.orEmpty().forEach { job ->
            val game = profile
            text("Suspended · " + Date(job.queuedAt) + if (job.eventOnly) " · Event" else " · Routine")
            button("Review suspended job") {
                AlertDialog.Builder(this).setTitle("Run current objectives for ${game.title}?")
                    .setMessage("The original installation or edition could not be matched. Requeue only if ${game.packageName} on ${a.edition.server} is correct. The current objectives and permissions will apply.")
                    .setPositiveButton("Requeue") { _, _ -> safe {
                        check(AutomationControl.enabled(this)) { "Enable automation first" }
                        ScheduledJobs.review(this, game, job, true)
                        if (AutomationControl.running(this)) GameAccessibilityService.instance?.enqueue(game)
                        show()
                    } }.setNeutralButton("Discard job") { _, _ -> safe {
                        ScheduledJobs.review(this, game, job, false)
                        show()
                    } }.setNegativeButton("Keep suspended", null).show()
            }
        }
        text("Account and inventory",true)
        val roster=AccountKnowledge.roster(a)
        text("${roster.size} owned entries · Personal and Codex declarations")
        button("Update item balance") {
            dialog("Item label") { name -> dialog("Current inventory") { value ->
                AccountKnowledge.inventory(a,name,value.toLong())
                show()
            } }
        }
        button("Record a character") {
            dialog("Character identity key") { id -> dialog("Name") { name ->
                AccountKnowledge.character(a,id,obj("owned" to true,"name" to name))
                show()
            } }
        }
        if(roster.isNotEmpty()) {
            val names=roster.map { (id,name) -> "$name · $id" }
            button("Edit progression and equipment") {
                choose("Character",names) { selected ->
                    val id=roster.keys.elementAt(names.indexOf(selected))
                    val old=a.read("account").optJSONObject("data")?.optJSONObject("characters")?.optJSONObject(id)
                        ?:obj("owned" to true,"name" to roster[id],"skills" to JSONObject(),"equipment" to JSONArray())
                    dialog("Progression · $id",initial=old.toString(2)) {
                        AccountKnowledge.character(a,id,JSONObject(it))
                        show()
                    }
                }
            }
            button("Compose personal team") {
                selectMany("Members",names) { selected ->
                    dialog("Team name") { title ->
                        AccountKnowledge.team(a,title,selected.map { roster.keys.elementAt(names.indexOf(it)) })
                        show()
                    }
                }
            }
        }
        button("Inspect account state") { text(a.read("account").toString(2)) }
        button("Edit personal progression, inventory and teams") {
            dialog("Local account data",initial=a.read("account").optJSONObject("data")?.toString(2)?:"{}") {
                a.updateInventory(JSONObject(it),"owner")
                show()
            }
        }
        if(profile.id in listOf(22,26)) button("Read embedded Codex roster") {
            text(GameCodexBridge.refresh(this,profile.id).toString())
            GameCodexBridge.latest(this,profile.id)?.let { text(it.toString(2)) }
        }
        toggle("Observe my labeled clicks for 15 minutes",a.store.getLong("demonstrate",0)>System.currentTimeMillis()) { enabled ->
            val edit=a.store.edit().putLong("demonstrate",if(enabled) System.currentTimeMillis()+900000L else 0L)
            if(enabled) edit.remove("demonstration")
            edit.commit()
        }
        val example=a.read("demonstration")
        if(example.has("steps")) button("Review demonstrated transitions") {
            RouteEditor(this,a,::show).open(demonstration=example)
        }
        button("Create daily or farm objective") { RouteEditor(this,a,::show).open() }
        button("Calculate minimum stamina plan") {
            dialog("Current stamina before reserves") { input ->
                work({ Economy.plan(a, input.toLong()) }) { result ->
                    if (result.has("status")) {
                        text(result.getString("status") + " · ${result.getLong("budget")} usable stamina")
                    } else {
                        val steps = result.words("actions")
                        text("Projected route · ${steps.size} runs", true)
                        text("${result.getLong("minimumStamina")} stamina · ${result.getLong("remaining")} left")
                        val groups = mutableListOf<Pair<String, Int>>()
                        for (step in steps) {
                            if (groups.lastOrNull()?.first == step) {
                                groups[groups.lastIndex] = step to (groups.last().second + 1)
                            } else groups.add(step to 1)
                        }
                        text(groups.joinToString("\n") { (stage, times) -> "$stage × $times" })
                        text(result.getString("assumption") + ". Live actions recheck inventory and stamina.")
                    }
                }
            }
        }
        a.entries("awaiting.").forEach { receipt ->
            val id=receipt.getString("operation")
            text("Unconfirmed action · $id · "+Date(receipt.getLong("at")))
            button("Review the pending action") {
                AlertDialog.Builder(this).setTitle("Allow a fresh attempt?").setMessage(receipt.toString(2))
                    .setPositiveButton("Allow retry without credit") { _,_ ->
                        if(GameAccessibilityService.instance?.playing!=true) {
                            a.store.edit().remove("awaiting.$id").commit()
                            show()
                        }
                    }.setNegativeButton("Keep suspended",null).show()
            }
        }
        val pending=a.pending(System.currentTimeMillis())
        text("Eligible now · "+pending.joinToString { it.getString("id") })
        a.entries("operation.").forEach { op ->
            val id=op.getString("id")
            toggle(id,!a.store.getBoolean("stop.$id",false)) {
                a.store.edit().putBoolean("stop.$id",!it).commit()
                Opportunity.restore(this)
            }
            if (op.optString("mode") == "FARM") {
                val ledger = runCatching { FarmLedger(a, op, System.currentTimeMillis()) }.getOrNull()
                if (ledger == null) text("Invalid farm limits. Review this route before running it.")
                else {
                    val used = ledger.usage
                    val sample = ledger.sample
                    val policy = ledger.policy
                    text("${op.getString("stage")} · ${op.getString("item")} · target ${op.getLong("target")}\n" +
                        "${used.attempts} attempts · ${used.committed} stamina committed · ${policy.reserve} reserved")
                    policy.exhausted(used)?.let { text(it.reason) }
                    if (sample.runs > 0) text("Drops on ${sample.drops} of ${sample.runs} verified runs · " +
                        "%.2f per run".format(sample.mean) +
                        (sample.standardError?.let { " · standard error %.2f".format(it) } ?: ""))
                }
            }
            button("Inspect or revise $id") { route(a,op) }
            button("Plan and inspect alternatives · $id") { work({ StrategicPlanner.advance(a,op) }) { text(it.toString(2)) } }
            if(op.optString("mode")=="EVENTS" && !op.has("mandate")) button("Allow recurring events for $id") {
                dialog("Exact title prefix · same publisher and conditions",initial=op.getString("liveTitle")) {
                    EventMandate.enable(a,op,it)
                    show()
                }
            }
        }
        a.entries("mandate.").forEach { rule ->
            button("Revoke future routes · "+rule.getString("prefix")) {
                a.store.edit().remove("mandate."+rule.getString("key")).commit()
                Opportunity.restore(this)
                show()
            }
        }
        text("Signed Control integration",true)
        if(a.store.getBoolean("accountConflict",false)) text("Different player ID observed. Return to the linked account profile to release the hold.")
        if(a.store.getBoolean("held",false)) button("Release Control pause") { a.store.edit().remove("held").commit(); show() }
        listOf("inspect","pause","resume","cancel","run").forEach { name ->
            toggle("Allow $name",a.store.getBoolean("bridge.$name",false)) {
                a.store.edit().putBoolean("bridge.$name",it).commit()
            }
        }
    }
    private fun route(a:AccountState,op:JSONObject?=null) {
        val form=op?:obj("id" to "","mode" to "DAILIES","cycle" to "daily","proof" to "",
            "steps" to JSONArray().put(obj("screen" to "","action" to "","after" to "","final" to true)))
        dialog("Approve exact labels and postconditions",initial=form.toString(2)) {
            a.authorize(JSONObject(it))
            Opportunity.restore(this)
            show()
        }
    }
    private fun research(a:AccountState) {
        text("Regional sources",true)
        if(profile.gameId in listOf(22,26)) {
            toggle("Crawl public Shoujo references and artwork",a.news.getBoolean("references",false)) { a.news.edit().putBoolean("references",it).commit() }
            text(a.news.getString("referenceStatus","No reference crawl yet").orEmpty())
            button("Index existing embedded pack") { book({ ShoujoResearch(a).importExisting(it) }) { text("$it catalogue entries") } }
        }
        button("Save X API bearer token · blank to remove") { dialog("Stored with Android Keystore",true) { XAccess.set(this,it) } }
        fun add(address:String) {
            OfficialAcquisition(a).register(address)
            show()
        }
        GameNewsDirectory.candidateSources(profile.gameId).filter {
            (a.edition.server=="JP" && it.locale=="ja") || (a.edition.server=="Global" && it.locale=="en")
        }.forEach { source ->
            button("Confirm official @${source.handle}") { add("@"+source.handle) }
        }
        button("Add trusted official profile, feed or patch page") {
            dialog("Confirm official source for ${a.edition.key}",hint="@handle or HTTPS URL",save=::add)
        }
        toggle("Observe repeated in-game announcement text",a.store.getBoolean("bulletins",false)) {
            a.store.edit().putBoolean("bulletins",it).commit()
        }
        button("Investigate measured mechanics") {
            startActivity(Intent(this,MechanicsActivity::class.java).putExtra("editionId",a.edition.id)
                .putExtra("editionServer",a.edition.server).putExtra("inquiries",true))
        }
        button("Research queue and unresolved questions") {
            work({ ResearchCatalog(a).use { it.progress() to it.questions() } }) { (progress,gaps) ->
                text("Source coverage",true)
                text(progress.completed.toString()+" linked documents  ·  "+progress.pending+" queued  ·  "+progress.failures+" retrying")
                text(progress.fragments.toString()+" active source fragments  ·  "+progress.waiting+" entities awaiting reconciliation")
                if(gaps.isEmpty()) text("No unresolved fields identified in indexed sources")
                for((subject,questions) in gaps.groupBy { it.subject }) {
                    text(subject,true)
                    text(questions.joinToString("\n") { it.request+"  ·  "+it.version })
                }
            }
        }
        button("Inspect captured announcement evidence") { browse(Domain.ANNOUNCEMENT) }
        a.news.all.filterKeys { it.startsWith("candidate.") }.values.forEach { raw ->
            val candidate=JSONObject(raw as String)
            text("Linked from "+candidate.getString("from"))
            button("Confirm regional source · "+candidate.getString("address")) { add(candidate.getString("address")) }
        }
        val sources=a.news.all.filterKeys { it.startsWith("source.") }
        if(sources.isEmpty()) text("No confirmed official source for this edition")
        sources.forEach { (key,value) ->
            val row=JSONObject(value as String)
            text(row.getString("address")+" · "+row.getString("status"))
            if(row.has("next")) text("Next eligible poll · "+Date(row.getLong("next")))
            button("Stop following") {
                val address=row.getString("address")
                work({
                    check(a.news.edit().remove(key).commit())
                    ResearchCatalog(a).use { it.stop(address) }
                    ResearchIntake.publish(a) { !Thread.currentThread().isInterrupted }
                }) { show() }
            }
        }
        button("Acquire due sources") {
            work({ check(ResearchResources.admit(this)); OfficialAcquisition(a).poll { ResearchResources.admit(this) } }) { show() }
        }
        text("Regional event calendar",true)
        a.news.all.filterKeys { it.startsWith("event.") }.values.map { JSONObject(it as String) }
            .sortedByDescending { it.optLong("start") }.forEach { e ->
                val title=e.optString("title")
                text(title+" · "+e.getString("status"))
                if(e.has("end")) text("${Date(e.getLong("start"))} – ${Date(e.getLong("end"))}")
                text(e.optString("source")+"\n"+e.words("conditions").joinToString("\n"))
                if(a.closed(e)) text("Suspended by a related cancellation or postponement")
                if(!a.closed(e) && e.optBoolean("confirmed") && e.getLong("end")>System.currentTimeMillis()) button("Authorize participation route") {
                    RouteEditor(this,a,::show).open(event=e)
                }
            }
    }
    private fun encyclopedia(a:AccountState) {
        if(profile.id in listOf(22,26)) button("Open legacy catalogue, artwork and personal roster") {
            startActivity(Intent(this,LegacyCodexActivity::class.java).putExtra("codex_account",GameCodexBridge.accountFor(profile.id)))
        }
        if(profile.id == -1) button("Inspect NoWorld original operational definitions") {
            val adapter=NoWorldSource(this)
            choose("Source operation",adapter.operations()) { op ->
                fun invoke(input:JSONObject) { book({ adapter.invoke(it,op,input) }) { text(it.toString(2)) } }
                if(op.endsWith(".knowledge")) invoke(JSONObject())
                else dialog("Captured NoWorld intelligence context") { invoke(JSONObject(it)) }
            }
        }
        button("Browse knowledge by domain") {
            choose("Knowledge",Domain.entries.map { it.name }) {
                selectedDomain = Domain.valueOf(it)
                query = ""; layer = null; offset = 0; show()
            }
        }
        button("Import sourced mechanics, kits or scenarios") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("application/json").addCategory(Intent.CATEGORY_OPENABLE),82)
        }
        browse(selectedDomain)
    }
    private var exportBytes: ByteArray? = null
    private var selectedDomain = Domain.CHARACTER
    private var query = ""
    private var layer: Authority? = null
    private var offset = 0

    private fun browse(domain: Domain) {
        val filter = layer
        val search = query
        val start = offset
        val window = 24
        val title = domain.name.lowercase().replaceFirstChar { it.uppercase() }
        text(title, true)
        val find = EditText(this).apply {
            hint = "Search names, aliases, identifiers or versions"
            setText(search)
            isSingleLine = true
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { _, action, _ ->
                if (action != android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) false
                else { query = text.toString().trim(); offset = 0; show(); true }
            }
        }
        body.addView(find)
        val row = LinearLayout(this)
        body.addView(row)
        button("Search", row) { query = find.text.toString().trim(); offset = 0; show() }
        button(filter?.name?.lowercase() ?: "All evidence", row) {
            choose("Evidence", listOf("All evidence") + Authority.entries.map { it.name.lowercase() }) { value ->
                layer = Authority.entries.singleOrNull { it.name.lowercase() == value }
                query = find.text.toString().trim()
                offset = 0
                show()
            }
        }
        book({ b -> b.revision to b.search(domain, filter, search, start, window) }) { (revision, result) ->
            if (result.total == 0) {
                text(if (filter != null || search.isNotBlank()) "No matches. Try another name or evidence type."
                    else "No $title records yet. Import a sourced file or add a source in Research.")
                if (filter != null || search.isNotBlank()) button("Clear filters") {
                    query = ""; layer = null; offset = 0; show()
                }
                return@book
            }
            text("${start + 1}–${start + result.rows.size} of ${result.total} · $title")
            if (start > 0) button("Previous page") { offset = (start - window).coerceAtLeast(0); show() }
            for (hit in result.rows) {
                button("${hit.title}  ·  ${hit.authority.name.lowercase()}  ·  ${hit.version}") {
                    detail(domain, hit.authority, hit.key, hit.title, revision)
                }
            }
            if (start + result.rows.size < result.total) button("Next page") { offset += window; show() }
            if (result.rows.any { it.authority in CodexTransfer.portable }) {
                button("Export portable records on this page") {
                    book({ b ->
                        check(b.revision == revision) { "Records changed. Refresh this page first." }
                        CodexTransfer.encode(b.edition, result.rows.asSequence()
                            .filter { it.authority in CodexTransfer.portable }.map { hit ->
                                val value = requireNotNull(b.read(domain, hit.authority, hit.key))
                                CodexTransfer.Record(domain, hit.authority, hit.key, hit.version,
                                    value.getString("source"), value.getJSONObject("data"))
                            })
                    }) { bytes ->
                        exportBytes = bytes
                        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/json")
                            .addCategory(Intent.CATEGORY_OPENABLE)
                            .putExtra(Intent.EXTRA_TITLE, "${account.edition.key}-$title-$start.json"), 83)
                    }
                }
            }
        }
    }

    private fun detail(domain: Domain, authority: Authority, key: String, title: String, revision: String) {
        generation++
        (body.parent as? ScrollView)?.scrollTo(0, 0)
        body.removeAllViews()
        button("‹ Back to results") { show() }
        text(title, true)
        book({ b ->
            check(b.revision == revision) { "Records changed. Return to the results to refresh." }
            val row = requireNotNull(b.read(domain, authority, key))
            val image = row.getJSONObject("data").optString("localArt")
            val bitmap = if (image.matches(Regex("[a-f0-9]{64}"))) {
                val file = File(filesDir, "art/$image")
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.path, options)
                options.inJustDecodeBounds = false
                options.inSampleSize = 1
                while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 1500)
                    options.inSampleSize *= 2
                BitmapFactory.decodeFile(file.path, options)
            } else null
            row to bitmap
        }) { (row, bitmap) ->
            if (bitmap != null) body.addView(ImageView(this).apply {
                adjustViewBounds = true; contentDescription = title; setImageBitmap(bitmap)
            })
            text("${authority.name.lowercase()} · ${row.getString("version")}")
            val data = row.getJSONObject("data")
            if (domain == Domain.MECHANISM && authority in ProcessDocument.layers) {
                button("Open in laboratory") { mechanics(account.edition,key,authority) }
            }
            if (domain == Domain.ACTIVITY && authority == Authority.NORMALIZED && profile.id > 0) {
                data.optJSONObject("route")?.let { template ->
                    button("Review activity before authorizing") {
                        route(account, JSONObject(template.toString()).put("ruleKey", key)
                            .put("rulePin", row.getString("fingerprint")).put("version", row.getString("version")))
                    }
                }
            }
            if (domain == Domain.CHARACTER && authority == Authority.NORMALIZED && profile.id > 0) {
                button("Add to personal roster") {
                    AccountKnowledge.character(account, key, obj("owned" to true, "name" to title))
                    text("Added to personal roster")
                }
            }
            val readable = data.keys().asSequence().filterNot { it in setOf("localArt", "name", "route") }.sorted()
            for (field in readable) {
                val value = data.get(field)
                val label = field.replace('_', ' ').replaceFirstChar { it.uppercase() }
                when (value) {
                    is JSONObject, is JSONArray -> button(label) {
                        val content = describe(value)
                        AlertDialog.Builder(this).setTitle(label).setMessage(content).setPositiveButton("Close", null).show()
                    }
                    else -> text("$label · $value")
                }
            }
            button("Source and revision") {
                AlertDialog.Builder(this).setTitle("Evidence").setMessage(row.getString("source") +
                    "\n\n" + Date(row.getLong("recorded")) + "\n" + row.getString("fingerprint"))
                    .setPositiveButton("Close", null).show()
            }
        }
    }

    private fun describe(value: Any): String = when (value) {
        is JSONObject -> value.keys().asSequence().joinToString("\n") { key ->
            key.replace('_', ' ').replaceFirstChar { it.uppercase() } + " · " + describe(value.get(key))
        }
        is JSONArray -> (0 until value.length()).joinToString("\n\n") { describe(value.get(it)) }
        else -> value.toString()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 83) {
            val bytes = exportBytes
            exportBytes = null
            if (resultCode != RESULT_OK) return
            val uri = data?.data ?: return
            if (bytes == null) { text("Export interrupted. Select the records again."); return }
            work({ requireNotNull(contentResolver.openOutputStream(uri, "wt")).use { it.write(bytes) } }) {
                text("Exported ${bytes.size} bytes")
            }
            return
        }
        if (requestCode != 82 || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        book({ b ->
            val records = requireNotNull(contentResolver.openInputStream(uri)).use { CodexTransfer.read(it, b.edition) }
            b.prepare(records)
        }) { batch ->
            if (batch.changed == 0) { text("All ${batch.unchanged} records are current."); return@book }
            AlertDialog.Builder(this).setTitle("Import into ${profile.title} · ${account.edition.server}?")
                .setMessage("${batch.additions.length()} new · ${batch.edits.length()} replacements · ${batch.unchanged} unchanged\n" +
                    "${batch.activities.size} activity definitions changed. Review affected routes before using them again.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Import") { _, _ ->
                    book({ it.applyBatch(applicationContext, batch) }) { count ->
                        offset = 0
                        show()
                        Toast.makeText(this, "Imported $count records", Toast.LENGTH_SHORT).show()
                    }
                }.show()
        }
    }
    private fun selectMany(title:String,options:List<String>,apply:(List<String>)->Unit) {
        val flags=BooleanArray(options.size)
        AlertDialog.Builder(this).setTitle(title).setMultiChoiceItems(options.toTypedArray(),flags) { _,i,b -> flags[i]=b }
            .setNegativeButton("Cancel",null).setPositiveButton("Continue") { _,_ ->
                safe { apply(options.filterIndexed { i,_ -> flags[i] }) }
            }.show()
    }
    private fun ranking(result:JSONObject) {
        text(result.getString("context")+" · "+result.getInt("trials")+" paired trials",true)
        val labels=result.rows("metrics").map { it.getString("name") }
        val means=result.getJSONObject("means")
        val errors=result.optJSONObject("standardErrors")
        val n=result.optJSONArray("evaluated")?.length()
        if(n!=null) {
            val method=when {
                !result.optBoolean("adaptive") -> "Supplied candidates"
                result.getBoolean("exhaustive") -> "All slot assignments"
                else -> "Adaptive sample · other assignments may rank higher"
            }
            text("$method\n$n of ${result.getString("space")} evaluated · ${means.length()} valid")
        }
        text("Simulated means ± standard error. Each tier groups tradeoffs across the chosen objectives. One trial cannot estimate uncertainty.")
        val tiers=result.rows("simulatedFronts").flatMap { front ->
            front.words("members").map { front.getString("tier") to it }
        }
        val exclusions=result.getJSONObject("excluded")
        val rows=tiers+exclusions.keys().asSequence().map { "" to it }.toList()
        fun display(start:Int) {
            val end=minOf(start+20,rows.size)
            for(i in start until end) {
                val (tier,name)=rows[i]
                if(tier.isEmpty()) {
                    text("Unranked · $name · "+exclusions.getString(name))
                    continue
                }
                text("$tier   $name",true)
                val values=means.getJSONArray(name)
                val se=errors?.optJSONArray(name)
                text(labels.mapIndexed { index,k ->
                    val uncertainty=if(se==null || se.isNull(index)) "" else " ± %.2f".format(se.getDouble(index))
                    "$k  %.2f".format(values.getDouble(index))+uncertainty
                }.joinToString("    "))
            }
            if(end<rows.size) {
                val more=Button(this).apply {
                    isAllCaps=false
                    text="Show more · $end of ${rows.size}"
                    setOnClickListener { body.removeView(this); safe { display(end) } }
                }
                body.addView(more)
            }
        }
        display(0)
        if(means.length()>=2) button("Measure substitutions and two-slot synergies") {
            book({ TeamEffects.study(it,result) { ResearchResources.admit(this) } }) { report ->
                if(report.rows("pairedInteractions").isEmpty()) text("No matched four-lineup comparison in this study")
                text(report.toString(2))
            }
        }
        if(means.length()<2) text("At least two comparable teams are required for tiers")
        else button("Compare two teams on the same seeds") {
            selectMany("Choose two teams",means.keys().asSequence().toList()) { members ->
                require(members.size==2)
                book({ ScenarioDesign.paired(it,result,members.first(),members.last()) }) { comparison ->
                    text("${members.first()} minus ${members.last()}",true)
                    comparison.rows("differences").forEach { delta ->
                        val metric=delta.getString("metric")
                        val se=if(delta.has("standardError")) " ± %.2f".format(delta.getDouble("standardError")) else ""
                        text("$metric   %+.2f".format(delta.getDouble("delta"))+se+"\n"+
                            "${delta.getInt("higher")} higher  ·  ${delta.getInt("equal")} equal  ·  ${delta.getInt("lower")} lower")
                    }
                }
            }
        }
    }
    private fun mechanics(edition:Edition,key:String?=null,layer:Authority?=null) {
        startActivity(Intent(this,MechanicsActivity::class.java).putExtra("editionId",edition.id)
            .putExtra("editionServer",edition.server).putExtra("model",key).putExtra("layer",layer?.name))
    }

    private fun lab(a:AccountState) {
        button("Mechanics and experiments") { mechanics(a.edition) }
        button("Inspect native engine and resource receipts") { work({ Kernel.request("foundation.inspect") }) { text(it.toString(2)) } }
        button("Infer linear scaling from observations") {
            dialog("Input and output pairs, one per line",hint="x,y") { raw ->
                val points=raw.lines().map { line -> line.split(",").map { it.trim().toLong() }.let { it.first() to it[1] } }
                work({ Kernel.inferScaling(points) }) { text(it.toString(2)) }
            }
        }
        if(profile.id == -1) button("NoWorld · critical resistance and overflow") {
            dialog("Base, bonus and resistance in basis points",initial=obj("rate" to 0,"rateBonus" to 0,
                "rateResistance" to 0,"damage" to 0,"damageBonus" to 0,"damageResistance" to 0).toString(2)) {
                val input=JSONObject(it)
                val values=input.keys().asSequence().associateWith { key -> input.getLong(key) }
                book({ b -> NoWorldSource(this).critical(b,values) }) { result -> text(result.toString(2)) }
            }
        }
        toggle("Recompute scenarios during idle research",a.store.getBoolean("research",false)) {
            a.store.edit().putBoolean("research",it).commit()
        }
        if(profile.id>0) button("Evaluate progression requirements") {
            book({ Progression.projects(it) }) { projects ->
                if(projects.isEmpty()) text("No normalized progression projects for this edition")
                else choose("Progression target",projects) { key ->
                    book({ Progression.needs(a,it,key) }) { report ->
                        report.rows("alternatives").forEachIndexed { index,approach ->
                            text("Alternative ${index+1}",true)
                            text(approach.toString(2))
                            button("Review suggested farming targets") {
                                AlertDialog.Builder(this).setTitle("Raise existing farming targets?")
                                    .setMessage(approach.getJSONObject("proposedTargets").toString(2))
                                    .setPositiveButton("Apply targets") { _,_ -> safe {
                                        text("Updated ${Progression.apply(a,report,index)} existing routes")
                                    } }.setNegativeButton("Cancel",null).show()
                            }
                        }
                    }
                }
            }
        }
        button("Build a team comparison") {
            book({ ScenarioDesign.designs(it) }) { encounters ->
                if(encounters.isEmpty()) text("A sourced encounter with a party layout and timeline is required")
                else choose("Encounter",encounters) { encounter ->
                    book({ ScenarioDesign.eligible(it,encounter) }) { roster ->
                        val owned=AccountKnowledge.roster(a).keys
                        choose("Roster scope",listOf("All eligible kits","My roster")) { scope ->
                        val options=if(scope=="My roster") roster.filter { it in owned } else roster
                        require(options.isNotEmpty()) { "No complete kits with matching identities" }
                        selectMany("Eligible roster",options) { team ->
                            selectMany("Objectives · minimize damage taken",listOf("damage","taken","hp","absorbed","healing")) { metrics ->
                                require(metrics.isNotEmpty()) { "Choose at least one objective" }
                                dialog("Paired trials per team",initial="8") { trials ->
                                    val count=trials.toInt()
                                    require(count>0)
                                    dialog("Maximum slot assignments",initial="64",hint="Search budget") { limit ->
                                        val budget=limit.toInt()
                                        require(budget>=2) { "Compare at least two assignments" }
                                        book({ b ->
                                            val study=ScenarioDesign.compose(b,encounter,team,metrics,count,budget)
                                            ComparativeResearch.compare(b,study) { ResearchResources.admit(this) }
                                        },::ranking)
                                    }
                                }
                            }
                            }
                        }
                    }
                }
            }
        }
        text("Scenario comparisons",true)
        book({ b -> b.list(Domain.SCENARIO,Authority.NORMALIZED).map { it.getString("key") }.toList() }) { keys ->
            if(keys.isEmpty()) text("No sourced scenarios for this server. Import one from Codex.")
            keys.forEach { key ->
                button("Compare teams · $key") {
                    book({ b -> ComparativeResearch.compare(b,key) { ResearchResources.admit(this) } },::ranking)
                }
            }
        }
        button("Investigate competing rules") {
            book({ b -> b.list(Domain.RULE,Authority.HYPOTHESIS).map { it.getString("key") }.toList() }) { keys ->
                if(keys.isEmpty()) text("No unresolved rule hypotheses in this edition")
                else choose("Investigate",keys) { key ->
                    book({ MechanicInquiry.investigate(it,key) }) { result ->
                        text(result.toString(2))
                        if(result.optInt("discriminating_points")>0 && a.game.id>0)
                            button("Prepare an observation with Gameplay") {
                                dialog("Exact numeric result label") { label ->
                                    book({ MechanicInquiry.proposal(it,key,label) }) { draft -> route(a,draft) }
                                }
                            }
                    }
                }
            }
        }
        button("Reconcile observations") {
            book({ MechanicInquiry.settle(a,it) }) { browse(Domain.EXPERIMENT) }
        }
        button("Inspect trials and evidence") { browse(Domain.EXPERIMENT) }
        button("View simulated tiers and source scenarios") { browse(Domain.SCENARIO) }
    }
}
