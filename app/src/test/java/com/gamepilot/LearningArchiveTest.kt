package com.gamepilot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LearningArchiveTest {
    private fun archive(): JSONObject {
        val stores=JSONObject()
        LearningArchive.stores.forEach { stores.put(it, JSONObject()) }
        stores.getJSONObject("profiles").put("game_profiles",JSONArray().put(obj(
            "id" to 29,"title" to "異世界", "hour" to 4, "serverZone" to "Asia/Tokyo",
            "actions" to JSONArray().put(obj("type" to "tap","x" to 0.6,"y" to 0.8)))).toString())
        stores.getJSONObject(LearningArchive.QUEUE).put("jobs", PendingJob.encode(
            listOf(PendingJob(29,"original-scope",1000L,true,1050L))))
        val route=obj("game" to 29,"goal" to "rewards","scene" to "mail",
            "action" to "letter","label" to "Open","x" to 0.5,"y" to 0.7,
            "destination" to "Inbox","attempts" to 3,"changes" to 2,"verified" to 1)
        val episode=obj("game" to 29,"goal" to "rewards","at" to 1000L,"scene" to "mail",
            "phase" to "observed","action" to "open","labels" to "Inbox","details" to "A sample")
        return obj("project" to "AsterionPilot","format" to 1,"rosterSize" to 26,
            "preferences" to stores,"trajectories" to JSONArray().put(route),
            "episodes" to JSONArray().put(episode))
    }
    private fun decode(doc: JSONObject, portable: Boolean=true) =
        LearningArchive.decode(doc.toString().toByteArray(),portable)

    @Test fun encryptedBackupsAuthenticateEnvelopeAndPayload() {
        val raw=archive().toString().toByteArray()
        val key="long passphrase こんにちは".toCharArray()
        val payload=BackupProtection.seal(raw,key)
        assertTrue(BackupProtection.encrypted(payload))
        assertArrayEquals(raw, BackupProtection.open(payload,key))
        assertFalse(BackupProtection.seal(raw,key).contentEquals(payload))
        assertThrows(IllegalArgumentException::class.java) {
            BackupProtection.open(payload,"wrong passphrase".toCharArray())
        }
        for (index in listOf(0,27,payload.lastIndex)) {
            val damaged=payload.copyOf()
            damaged[index]=(damaged[index].toInt() xor 1).toByte()
            assertThrows(IllegalArgumentException::class.java) { BackupProtection.open(damaged,key) }
        }
        assertThrows(IllegalArgumentException::class.java) { BackupProtection.open(payload.copyOf(20),key) }
    }

    @Test fun localRecoveryRestoresScopesButPortableFilesCannotAuthorizeJobs() {
        fun job(portable:Boolean):PendingJob {
            val result=decode(archive(),portable)
            val raw=result.preferences.getValue(LearningArchive.QUEUE).getValue("jobs") as String
            return PendingJob.decode(raw,{ false },{ 0L }).single()
        }
        assertEquals("original-scope",job(false).scope)
        assertNull(job(true).scope)
        assertTrue(job(true).eventOnly)
        assertEquals(1050L,job(true).attempt)
    }

    @Test fun oldPreferencesRemainReadableWithoutEpisodes() {
        val old=archive()
        old.remove("episodes")
        val queue=old.getJSONObject("preferences").getJSONObject(LearningArchive.QUEUE)
        queue.put("jobs","""[{"id":29,"queuedAt":50}]""")
            .put("eventOnly.29",true).put("lastAttempt_29",60)
        val doc=decode(old,false)
        assertNull(doc.episodes)
        assertEquals(60L,doc.preferences.getValue(LearningArchive.QUEUE)["lastAttempt_29"])
        val portable=decode(old).preferences.getValue(LearningArchive.QUEUE)["jobs"] as String
        assertTrue(JSONArray(portable).getJSONObject(0).getBoolean("eventOnly"))
    }

    @Test fun invalidEndOfArchiveCannotReachMutation() {
        val changes=listOf<(JSONObject)->Unit>(
            { it.getJSONObject("preferences").getJSONObject("goal_ledger_v1").put("goal",false) },
            { it.getJSONObject("preferences").getJSONObject("profiles").put("game_profiles","""[{"id":2,"title":"Bad","hour":24}]""") },
            { it.getJSONObject("preferences").getJSONObject("profiles").put("game_profiles","[".repeat(5000)) },
            { it.getJSONArray("trajectories").getJSONObject(0).put("x",1.01) },
            { it.getJSONArray("trajectories").put(it.getJSONArray("trajectories").get(0)) },
            { it.getJSONArray("episodes").getJSONObject(0).remove("details") },
            { it.getJSONArray("episodes").getJSONObject(0).put("game",29.1) },
            { it.getJSONObject("preferences").getJSONObject(LearningArchive.QUEUE).put("jobs","[") })
        changes.forEach { change ->
            val bad=archive().also(change)
            assertTrue(runCatching { decode(bad) }.isFailure)
        }
        for (raw in listOf("[".repeat(30000),archive().toString()+"\u0000corruption",archive().toString()+" {}")) {
            assertTrue(runCatching { LearningArchive.decode(raw.toByteArray()) }.isFailure)
        }
    }

    @Test fun everyStoreWriteCanFailOrBeInterruptedTwiceWithoutLosingOriginal() {
        class ProcessDeath: Error()
        val stores=LearningArchive.stores.size+2
        for (cut in 1..stores) for (crash in listOf(false,true)) {
            val before=List(stores) { "old-$it" }
            val after=List(stores) { "new-$it" }
            val live=before.toMutableList()
            var journal:List<String>?=null
            fun process(fail:Boolean)=RestoreTransaction<List<String>>(
                remember={journal=live.toList()}, previous={journal}, clear={journal=null},
                apply={ input -> input.forEachIndexed { index,value ->
                    live[index]=value
                    if(fail && index+1==cut) {
                        if(crash) throw ProcessDeath()
                        if(input==after) throw IllegalStateException("I/O")
                    }
                } })
            assertTrue(runCatching { process(true).replace(after) }.isFailure)
            if(crash) {
                assertThrows(ProcessDeath::class.java) { process(true).recover() }
                assertEquals(before,journal)
                assertTrue(process(false).recover())
            }
            assertEquals(before,live)
            assertNull(journal)
            assertFalse(process(false).recover())
            process(false).replace(after)
            assertEquals(after,live)
            assertNull(journal)
        }
    }
}
