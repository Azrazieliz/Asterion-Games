package com.gamepilot

import android.content.Context
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File

/** A learning archive never includes credentials, Android grants or game
 * account links. A device-local encrypted undo log spans the independent
 * preferences and SQLite transactions, including across process death. */
object GameDataVault {
    private const val KEY = "games.learning.undo.v1"
    @Volatile var recovering = false
        private set
    private fun file(context: Context) = File(context.noBackupFilesDir,"learning.undo")
    private fun pending(context: Context) = file(context).let { it.exists() || File(it.path+".bak").exists() }

    @Synchronized fun export(context: Context): ByteArray {
        check(!recovering) { "Wait for recovery to finish" }
        check(!AutomationControl.running(context)) { "Pause automation before exporting" }
        return snapshot(context).also { LearningArchive.decode(it,portable=false) }
    }

    private fun snapshot(context: Context): ByteArray {
        val json = JSONObject().put("format", 1)
            .put("project", "AsterionPilot")
            .put("createdAt", System.currentTimeMillis())
            .put("rosterSize", GameRoster.titles.size)
        val data = JSONObject()
        for (name in LearningArchive.stores) {
            val store = JSONObject()
            context.getSharedPreferences(name, 0).all.forEach { (key, value) ->
                require(value is String || value is Boolean || value is Int || value is Long) {
                    "Unsupported field in $name"
                }
                store.put(key, value)
            }
            data.put(name,store)
        }
        json.put("preferences", data)
        json.put("trajectories", ExperienceGraph(context).use { it.exportJson() })
        json.put("episodes", EpisodeJournal(context).use { it.exportJson() })
        val bytes=json.toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= LearningArchive.LIMIT) { "Learning archive exceeds 24 MiB" }
        return bytes
    }

    private fun apply(context: Context, archive: LearningArchive) {
        ExperienceGraph(context).use { it.importJson(archive.trajectories) }
        archive.episodes?.let { episodes -> EpisodeJournal(context).use { it.importJson(episodes) } }
        for ((name, fields) in archive.preferences) {
            val editor=context.getSharedPreferences(name,0).edit().clear()
            for ((key,value) in fields) when (value) {
                is String -> editor.putString(key,value)
                is Boolean -> editor.putBoolean(key,value)
                is Long -> editor.putLong(key,value)
                else -> error("Invalid field in $name")
            }
            check(editor.commit()) { "Storage write failed for $name" }
        }
    }

    private fun transaction(context: Context): RestoreTransaction<LearningArchive> {
        val journal=AtomicFile(file(context))
        return RestoreTransaction(
            remember={
                val encrypted=LocalProtection.seal(KEY,snapshot(context))
                val stream=journal.startWrite()
                try {
                    stream.write(encrypted)
                    stream.fd.sync()
                    journal.finishWrite(stream)
                } catch (e: Exception) {
                    journal.failWrite(stream)
                    throw e
                }
            },
            previous={
                if (!pending(context)) null
                else LearningArchive.decode(LocalProtection.open(KEY,journal.readFully()),portable=false)
            },
            apply={ apply(context,it) },
            clear={
                journal.delete()
                check(!pending(context)) { "Recovery journal could not be retired" }
            }
        )
    }

    /** The caller pauses the active controller on the main looper. Disk IO
     * and all database changes belong on the vault's worker. */
    @Synchronized internal fun restore(context: Context, archive: LearningArchive) {
        check(!AutomationControl.running(context)) { "Pause automation before restoring" }
        check(!recovering && !pending(context)) { "Finish data recovery first" }
        recovering=true
        try {
            transaction(context).replace(archive)
        } finally {
            recovering=pending(context)
        }
        Scheduler.all(context)
        Events.record(context,"Learning data restored. Review imported jobs before resuming.")
    }

    @Synchronized internal fun recover(context: Context) {
        recovering=pending(context)
        if (!recovering) return
        transaction(context).recover()
        recovering=false
        Events.record(context,"Reverted an interrupted learning restore")
    }

    internal fun onStartup(context: Context) {
        recovering=pending(context)
        if (recovering) kotlin.concurrent.thread(name="learning-recovery") {
            try {
                recover(context)
                Scheduler.all(context)
            } catch (_: Exception) {
                Events.record(context,"Recovery interrupted. Automation paused. Retry from Backups.")
            }
        }
    }
}
