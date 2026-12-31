package com.gamepilot

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.graphics.Rect
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import java.io.File
import java.util.UUID

/** Exercise the real packaged engines and Android persistence in a fresh
 * namespace, without touching any installed game, account or alarm. */
abstract class PlatformContract {
    private val app=InstrumentationRegistry.getInstrumentation().targetContext
    private val prefix="qa-"+UUID.randomUUID().toString()+"-"
    private val root=File(app.cacheDir,prefix).apply { mkdirs() }
    private val stores=mutableSetOf<String>()
    protected val context: Context=object:ContextWrapper(app) {
        override fun getDatabasePath(name:String):File=File(File(root,"db").apply { mkdirs() },name)
        override fun getApplicationContext():Context=this
        override fun getFilesDir():File=File(root,"files").apply { mkdirs() }
        override fun getNoBackupFilesDir():File=File(root,"private").apply { mkdirs() }
        override fun getSharedPreferences(name:String,mode:Int)=
            super.getSharedPreferences((prefix+name).also { stores.add(it) },mode)
        override fun openOrCreateDatabase(name:String,mode:Int,factory:SQLiteDatabase.CursorFactory?,
                                          errorHandler:DatabaseErrorHandler?):SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath,factory,errorHandler)
    }

    @org.junit.After fun cleanup() {
        stores.forEach { app.deleteSharedPreferences(it) }
        root.deleteRecursively()
    }

    @Test fun packagedCodexPersistsAtomicBatchesInTheCorrectEditionAndExecutesFormulas() {
        val edition=Edition(927,"JP")
        val item=CodexTransfer.Record(Domain.CHARACTER,Authority.NORMALIZED,"Cloud","v1","synthetic",
            obj("name" to "雲", "released" to true))
        val stage=CodexTransfer.Record(Domain.ACTIVITY,Authority.NORMALIZED,"Pond","v1","synthetic",
            obj("yield" to 8))
        GameBook.use(context,edition) { book ->
            val batch=book.prepare(listOf(item,stage))
            assertEquals(2,book.applyBatch(context,batch))
            assertEquals(0,book.prepare(listOf(item,stage)).changed)
            assertTrue(runCatching { book.applyBatch(context,batch) }.isFailure)
            assertEquals(38L,book.calculate("a * 3 + b", mapOf("a" to 12L, "b" to 2L)))
        }
        GameBook.use(context,edition) { book ->
            val stored=book.read(item.domain,item.authority,item.key)!!
            assertEquals("雲",stored.getJSONObject("data").getString("name"))
            val pin=book.read(stage.domain,stage.authority,stage.key)!!.getString("fingerprint")
            assertEquals(pin,context.getSharedPreferences("official."+edition.key,0).getString("activity.Pond",null))
            assertEquals(11L,book.calculate("a * 3 + b", mapOf("a" to 2L, "b" to 5L)))
        }
        GameBook.use(context,Edition(927,"Unknown")) { book ->
            assertNull(book.read(item.domain,item.authority,item.key))
        }
    }

    @Test fun rulesRunInAnActualBattleAndRefuseImplicitTruncation() {
        val effect=obj("kind" to "DAMAGE","target" to "ENEMY","id" to "hit",
            "variables" to obj("力量" to "actor.attack","armor" to "target.armor"),
            "decimalFormula" to "ceil(max(0,力量*1.25-armor))")
        val skill=obj("id" to "strike","cooldown" to 0,"effects" to JSONArray().put(effect))
        val actor=obj("id" to "a","side" to "L","stats" to obj("hp" to 42,"attack" to 10),
            "skills" to JSONArray().put(skill))
        val enemy=obj("id" to "b","side" to "R","stats" to obj("hp" to 40,"armor" to 2))
        val encounter=obj("units" to JSONArray().put(actor).put(enemy),"timeline" to JSONArray().put(
            obj("turn" to 1,"actor" to "a","target" to "b","priority" to JSONArray().put("strike"))))
        GameBook.use(context,Edition(927,"JP")) { book ->
            assertEquals(29L,BattleLab(book,encounter,801L).run().rows("state")[1].getLong("hp"))
            effect.put("decimalFormula","力量 * 1.25")
            assertTrue(runCatching { BattleLab(book,encounter,801L).run() }.exceptionOrNull() is ArithmeticException)
        }
    }

    @Test fun modelsStayVersionedAndReproducibleAfterSourceChanges() {
        val edition=Edition(928,"Global")
        val model=ProcessModel(ProcessModel.Clock.TICK,5L,mapOf("speed" to "0.5","x" to "0"),
            mapOf("metric" to "x/elapsedSafe","elapsedSafe" to "max(1,elapsed)"),
            listOf(ProcessModel.Event("move",listOf(ProcessModel.Outcome("jump",mapOf("x" to "x+speed"),"0.75"),
                ProcessModel.Outcome("stop",emptyMap(),"0.25")),delay=1,period=1,repetitions=5)),"metric")
        val source=GameBook.use(context,edition) { book ->
            val spec=ProcessDocument.encode(model)
            for(bad in listOf(Authority.OPINION,Authority.SOURCE,Authority.EMPIRICAL)) {
                assertTrue(runCatching { book.publish(Domain.MECHANISM,bad,"test","v1","test",spec) }.isFailure)
            }
            val invalid=CodexTransfer.Record(Domain.MECHANISM,Authority.DESIGN,"test","v1","test",
                ProcessDocument.encode(model.copy(metric="not_defined")))
            assertTrue(runCatching { book.prepare(listOf(invalid)) }.isFailure)
            ProcessDocument.save(book,"Speed",model,null)
        }
        val study=ProcessStudy.sensitivity(ProcessEngine(source.model),"speed",listOf(10.toBigDecimal()),14,-33L)
        val trial=GameBook.use(context,edition) { book ->
            val id=ProcessDocument.record(book,source,study)
            ProcessDocument.save(book,"Speed",model.copy(horizon=3),source)
            assertTrue(runCatching { ProcessDocument.record(book,source,study) }.isFailure)
            assertTrue(runCatching { ProcessDocument.save(book,"Speed",model,source) }.isFailure)
            id
        }
        GameBook.use(context,edition) { book ->
            val saved=book.read(Domain.EXPERIMENT,Authority.SIMULATION,trial)!!.getJSONObject("data")
            assertEquals(study,ProcessDocument.replay(saved))
            saved.rows("conditions").first().getJSONObject("distribution").put("mean","999")
            assertTrue(runCatching { ProcessDocument.replay(saved) }.isFailure)
        }
    }

    @Test fun accessibilityAndVisionAreCombinedOnlyAtEquivalentGeometry() {
        val visual=LiveFrame(8_000,300,600,IntArray(96),listOf(SeenText("Claim",Rect(5,5,45,24))))
        val tree=LiveFrame(8_100,600,1200,IntArray(96),listOf(SeenText("CLAIM",Rect(11,10,90,49))))
        assertEquals(1,LiveUnderstanding.fuse(visual,tree)!!.texts.size)
        assertNull(LiveUnderstanding.fuse(visual,tree.copy(width=1200,height=600)))
        val disputed=tree.copy(texts=listOf(SeenText("Cost 15",Rect(10,10,90,48))))
        assertTrue(LiveUnderstanding.fuse(visual,disputed)!!.conflictingCount)
    }
    @Test fun v1DatabasesUpgradeWithoutLeakingRoutesOrCreditingAnotherInstallation() {
        val game=GameProfile(930,"Original","org.example.game",6,30,false,emptyList())
        Profiles.save(context,listOf(game))
        val goal=GameGoal(GoalType.REWARDS)
        val f=LiveFrame(System.currentTimeMillis(),100,100,IntArray(96),listOf(SeenText("mail",Rect(10,10,40,40))))
        fun old(name:String,sql:String,insert:String,values:Array<out Any>) {
            context.openOrCreateDatabase(name,0,null,null).use { db ->
                db.execSQL(sql)
                db.execSQL(insert,values)
                db.version=1
            }
        }
        old("pilot_experience_v1.db","CREATE TABLE trajectory(game INTEGER,goal TEXT,scene TEXT,action TEXT,label TEXT,x REAL,y REAL,destination TEXT,attempts INTEGER,changes INTEGER,verified INTEGER,updatedAt INTEGER,PRIMARY KEY(game,goal,scene,action))",
            "INSERT INTO trajectory VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
            arrayOf<Any>(game.id,goal.id,f.sceneKey(),"mail-action","mail",0.25,0.25,"inbox",3,2,1,100))
        old("pilot_episodes_v1.db","CREATE TABLE episode(id INTEGER PRIMARY KEY AUTOINCREMENT,at INTEGER,game INTEGER,goal TEXT,phase TEXT,scene TEXT,action TEXT,labels TEXT,details TEXT)",
            "INSERT INTO episode VALUES(?,?,?,?,?,?,?,?,?)",arrayOf<Any>(1,100,game.id,goal.id,"earlier",f.sceneKey(),"mail","mail","legacy"))
        val ledger=GoalLedger(context)
        ledger.write(game.id,goal,GoalProgress(GoalStatus.VERIFIED,1))
        val replacement=game.copy(packageName="org.example.another")
        ExperienceGraph(context).use { graph ->
            val oldRows=graph.exportJson()
            assertEquals(1,oldRows.length())
            assertEquals("",oldRows.getJSONObject(0).getString("namespace"))
            Profiles.save(context,listOf(replacement))
            assertNull(graph.recommend(replacement,goal,f.sceneKey()))
            assertEquals(0,ledger.read(game.id,goal).verifiedRuns)
            EpisodeJournal(context).use { assertFalse(it.recent(game.id).contains("legacy")) }
            graph.observe(replacement,Brain.Choice(GameAction.Tap(.25f,.25f),"mail-action",f.sceneKey(),goal,"mail"),f,f,true)
            assertEquals(2,graph.exportJson().length())
            Profiles.save(context,listOf(game))
            assertEquals(1,ledger.read(game.id,goal).verifiedRuns)
            EpisodeJournal(context).use { assertTrue(it.recent(game.id).contains("legacy")) }
        }
    }

    @Test fun liveTwoStagePursuitReplansAfterUnexpectedYieldAndRequiresFreshEvidence() {
        val game=GameProfile(925,"Synthetic","org.example.kites",7,20,false,emptyList())
        Profiles.save(context,listOf(game))
        val account=AccountState(context,game)
        fun route(id:String,action:String,proof:String,output:String,yield:Int,need:Int=0,priority:Int=0) {
            val conditions=if(need==0) JSONObject() else obj("silk" to need)
            account.authorize(obj("id" to id,"cycle" to "once","mode" to "DAILIES","proof" to proof,
                "priority" to priority,"dynamics" to obj("outputs" to obj(output to yield),"minimum" to conditions),
                "steps" to JSONArray().put(obj("screen" to "Dock","action" to action,"after" to proof,"final" to true))))
        }
        route("A","Weave","Spun","silk",3)
        route("B","Untangle","Loose","silk",2)
        route("C","Raise","Airborne","altitude",1,3)
        route("unrelated","Paint","Done","pigment",7,priority=100)
        val objective=Pursuit(listOf(WorldPlanner.Goal("altitude",WorldPlanner.Range(1))))
        objective.store(account,true)
        var at=System.currentTimeMillis()
        val atlas=WorldEvidence(account)
        val executor=java.util.concurrent.Executors.newSingleThreadExecutor()
        val controller=PursuitSession(account,atlas,executor)
        val session=SemanticSession(account,atlas)
        fun frame(silk:Int,alt:Int,extra:String="",shift:Int=0):LiveFrame {
            at+=700
            val rows=listOf("Dock","Weave","Untangle","Raise","Paint","Silk: $silk","Altitude: $alt","Pigment: 0",extra)
                .filter { it.isNotBlank() }.mapIndexed { i,text -> SeenText(text,Rect(20+shift,10+40*i,155+shift,34+40*i)) }
            return LiveFrame(at,400,700,IntArray(96),rows).also(atlas::observe)
        }
        fun select():PursuitSession.Decision {
            val end=System.nanoTime()+20_000_000_000L
            while(System.nanoTime()<end) {
                val d=controller.select(at,account.pending(at))
                if(d !is PursuitSession.Decision.Wait || d.reason!="Planning") return d
                java.util.concurrent.locks.LockSupport.parkNanos(8_000_000L)
            }
            error("Search did not return")
        }
        fun execute(expected:String,silk:Int,newSilk:Int,newAltitude:Int,proof:String) {
            val next=select() as PursuitSession.Decision.Use
            val op=next.op
            assertEquals(expected,op.getString("id"))
            assertNull(session.next(frame(silk,0),op) { controller.permits(op,at) })
            val moved=frame(silk,0,shift=170)
            assertNull(session.next(moved,op) { controller.permits(op,at) })
            val stable=frame(silk,0,shift=170)
            val action=session.next(stable,op) { controller.permits(op,at) }
            assertNotNull(action)
            assertTrue(action!!.start.x>.45f)
            atlas.issued(op.rows("steps").single().getString("action"),at)
            assertFalse(account.store.contains(account.proofKey(op,at)))
            assertNull(session.next(frame(newSilk,newAltitude,proof),op))
            assertFalse(account.store.contains(account.proofKey(op,at)))
            assertNull(session.next(frame(newSilk,newAltitude,proof),op))
            assertTrue(account.store.contains(account.proofKey(op,at)))
            controller.invalidate()
        }
        try {
            frame(0,0); frame(0,0)
            execute("A",0,1,0,"Spun")
            assertFalse(controller.confirmed)
            execute("B",1,3,0,"Loose")
            execute("C",3,3,1,"Airborne")
            assertTrue(select() is PursuitSession.Decision.Stop)
            assertTrue(controller.confirmed)
            assertEquals(1L,account.read("pursuit.outcome").getJSONObject("measurements").getLong("altitude"))
            assertFalse(account.store.contains("proof.unrelated.once"))
            assertFalse(WorldEvidence(AccountState(context,game)).steady.isNotEmpty())
            assertFalse(Pursuit.active(AccountState(context,game.copy(packageName="org.example.another"))))
        } finally { controller.close(); executor.shutdownNow() }
    }

    @Test fun automaticResearchRetiresChangedEvidenceAcrossReopenAndResumesCrawl() {
        val game=GameProfile(949,"Synthetic","org.example.vessel",7,20,false,emptyList(),editionCode="EU")
        Profiles.save(context,listOf(game))
        val account=AccountState(context,game)
        val root="https://one.example/wiki"
        val other="https://another.test/site"
        val html="""<main><h1>Characters</h1><p>Patch 8.4</p>
            <table><tr><th>Name</th><th>Flux</th></tr><tr><td>Oriel</td><td>12</td></tr></table>
            <a href="/wind">Wind</a><a href="/amber">Amber</a></main>"""
        fun report()=GameBook.use(context,account.edition) { book ->
            book.list(Domain.CHARACTER,Authority.NORMALIZED).single().getJSONObject("data")
        }
        ResearchIntake.ingest(account,root,root,html,null,"e1")
        ResearchIntake.ingest(account,other,other,html+" ",null,"e2")
        assertEquals(0,ResearchIntake.publish(account){false})
        assertEquals(1L,ResearchCatalog(account).use { it.progress().waiting })
        assertEquals(1,ResearchIntake.publish(account){true})
        assertEquals(12,report().getJSONObject("properties").getInt("flux"))
        val now=System.currentTimeMillis()
        ResearchCatalog(account).use {
            it.prioritize(listOf("wind"))
            assertEquals("https://one.example/wind",it.next(root,now)!!.url)
            assertTrue(it.questions().isEmpty())
        }
        ResearchCatalog(account).use {
            assertEquals("https://one.example/amber",it.next(root,now)!!.url)
            assertNull(it.next(root,now))
            assertEquals("https://one.example/wind",it.next(root,now+180001)!!.url)
        }
        ResearchIntake.ingest(account,other,other,html.replace(">12<",">13<"),null,"e3")
        ResearchIntake.publish(account){true}
        assertFalse(report().getJSONObject("properties").has("flux"))
        assertEquals(listOf("flux"),report().words("conflicts"))
        assertEquals(2,report().rows("references").size)
        ResearchCatalog(account).use {
            assertTrue(it.questions().single().request.contains("conflicting"))
            it.stop(other)
        }
        ResearchIntake.publish(account){true}
        assertTrue(report().words("conflicts").isEmpty())
        assertFalse(report().getJSONObject("properties").has("flux"))
        ResearchCatalog(account).use { it.stop(root) }
        ResearchIntake.publish(account){true}
        assertTrue(report().getBoolean("archived"))
    }
}
