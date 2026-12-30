package com.gamepilot

import android.graphics.Rect
import android.util.AtomicFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class AndroidIntegrationTest: PlatformContract() {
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
