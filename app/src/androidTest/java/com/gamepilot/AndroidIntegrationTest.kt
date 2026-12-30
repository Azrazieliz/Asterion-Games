package com.gamepilot

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.graphics.Rect
import android.util.AtomicFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Exercise the real packaged engines and Android persistence in a fresh
 * namespace, without touching any installed game, account or alarm. */
@RunWith(AndroidJUnit4::class)
class AndroidIntegrationTest {
    private val app=InstrumentationRegistry.getInstrumentation().targetContext
    private val prefix="qa-"+UUID.randomUUID().toString()+"-"
    private val root=File(app.cacheDir,prefix).apply { mkdirs() }
    private val stores=mutableSetOf<String>()
    private val dbNames=mutableSetOf<String>()
    private val context=object:ContextWrapper(app) {
        override fun getApplicationContext():Context=this
        override fun getFilesDir():File=File(root,"files").apply { mkdirs() }
        override fun getNoBackupFilesDir():File=File(root,"private").apply { mkdirs() }
        override fun getSharedPreferences(name:String,mode:Int)=
            super.getSharedPreferences((prefix+name).also { stores.add(it) },mode)
        override fun openOrCreateDatabase(name:String,mode:Int,factory:SQLiteDatabase.CursorFactory?,
                                          errorHandler:DatabaseErrorHandler?):SQLiteDatabase =
            super.openOrCreateDatabase((prefix+name).also { dbNames.add(it) },mode,factory,errorHandler)
    }

    @org.junit.After fun cleanup() {
        dbNames.forEach { app.deleteDatabase(it) }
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

    @Test fun encryptedJournalRevertsPartialChangesAndPreservesOriginalOrdering() {
        context.getSharedPreferences("automation_control_v1",0).edit().putString("mode_v2","PAUSED").commit()
        val game=GameProfile(911,"Synthetic","org.example.game",6,30,false,emptyList())
        Profiles.save(context,listOf(game))
        val g=GameGoal(GoalType.REWARDS)
        val frame=LiveFrame(System.currentTimeMillis(),100,100,IntArray(96),listOf(SeenText("mail",Rect(10,10,40,40))))
        val choice=Brain.Choice(GameAction.Tap(0.25f,0.25f),"mail-action",frame.sceneKey(),g,"mail")
        ExperienceGraph(context).use { it.observe(game,choice,frame,frame,true) }
        EpisodeJournal(context).use {
            it.record(game.id,g.id,"earlier",frame)
            it.record(game.id,g.id,"later",frame)
        }
        val original=GameDataVault.export(context)
        val undo=AtomicFile(File(context.noBackupFilesDir,"learning.undo"))
        val stream=undo.startWrite()
        stream.write(LocalProtection.seal("games.learning.undo.v1",original))
        undo.finishWrite(stream)
        Profiles.save(context,emptyList())
        EpisodeJournal(context).use { it.importJson(org.json.JSONArray()) }
        ExperienceGraph(context).use { it.importJson(org.json.JSONArray()) }
        GameDataVault.recover(context)
        assertFalse(undo.baseFile.exists())
        assertEquals(game,Profiles.all(context).single { it.id==game.id })
        val restored=JSONObject(String(GameDataVault.export(context)))
        assertEquals(1,restored.getJSONArray("trajectories").length())
        val episodes=restored.getJSONArray("episodes")
        assertEquals("later",episodes.getJSONObject(0).getString("phase"))
        assertEquals("earlier",episodes.getJSONObject(1).getString("phase"))
        assertFalse(AutomationControl.running(context))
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
            arrayOf(game.id,goal.id,f.sceneKey(),"mail-action","mail",0.25,0.25,"inbox",3,2,1,100))
        old("pilot_episodes_v1.db","CREATE TABLE episode(id INTEGER PRIMARY KEY AUTOINCREMENT,at INTEGER,game INTEGER,goal TEXT,phase TEXT,scene TEXT,action TEXT,labels TEXT,details TEXT)",
            "INSERT INTO episode VALUES(?,?,?,?,?,?,?,?,?)",arrayOf(1,100,game.id,goal.id,"earlier",f.sceneKey(),"mail","mail","legacy"))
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

    @Test fun sharedInstallationRequiresRepeatedLiveIdentityAndRevokesItOnConflict() {
        val base=GameProfile(934,"Two players","org.example.shared",6,0,false,emptyList())
        Profiles.save(context,listOf(base))
        GameAccounts.enroll(context,base,"UID-A1",null,"","Unknown")
        val second=GameAccounts.enroll(context,base,"UID-B2","Secondary","World 1","Unknown")
        assertTrue(GameAccounts.routable(context,second))
        assertNotEquals(AccountState(context,base).scope,AccountState(context,second).scope)
        val now=System.currentTimeMillis()
        fun frame(player:String,time:Long) = LiveFrame(time,100,100,IntArray(96),
            listOf(SeenText("Player ID: $player",Rect(1,5,80,40))))
        assertEquals(GameAccounts.Gate.WAIT,GameAccounts.observe(context,second,frame("UID-B2",now-1600)))
        assertEquals(GameAccounts.Gate.READY,GameAccounts.observe(context,second,frame("UID-B2",now-400)))
        assertFalse(GameAccounts.ready(context,base))
        assertTrue(GameAccounts.ready(context,second))
        assertEquals(GameAccounts.Gate.MISMATCH,GameAccounts.observe(context,second,frame("UID-A1",now)))
        assertFalse(GameAccounts.ready(context,second))
        assertFalse(GameAccounts.ready(context,base))
        assertFalse(ScheduledJobs.identity(context,base)==ScheduledJobs.identity(context,second))
        GameAccounts.foregroundChanged()
    }
}
