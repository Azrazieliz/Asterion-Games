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
}
