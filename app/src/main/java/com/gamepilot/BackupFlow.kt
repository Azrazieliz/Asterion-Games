package com.gamepilot

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Toast
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

/** Both Android entry points use the same validated restore and scoped
 * document grants. The activity never persists passphrases or grants. */
internal class BackupFlow(private val host: Activity, private val refresh: () -> Unit) {
    private val app=host.applicationContext
    private val alive get() = !host.isFinishing && !host.isDestroyed

    fun choose(export: Boolean) {
        if (GameDataVault.recovering) {
            AlertDialog.Builder(host).setTitle("Learning restore interrupted")
                .setMessage("Recover the previous local data before changing backups.")
                .setNegativeButton("Close",null).setPositiveButton("Recover") { _,_ ->
                    run("Recovering learning data",{
                        GameDataVault.recover(app)
                        Scheduler.all(app)
                    }) { done("Recovery complete") }
                }.show()
            return
        }
        if (export && AutomationControl.running(app)) {
            AlertDialog.Builder(host).setTitle("Pause before export?")
                .setMessage("Pausing protects the consistency of the learning record. Resume when you are ready.")
                .setNegativeButton("Cancel",null).setPositiveButton("Pause and continue") { _,_ ->
                    if (AutomationControl.setMode(app,AutomationControl.Mode.PAUSED)) choose(true)
                    else done("Could not pause automation")
                }.show()
            return
        }
        val intent=Intent(if(export) Intent.ACTION_CREATE_DOCUMENT else Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type=if(export) "application/octet-stream" else "*/*"
            if(export) putExtra(Intent.EXTRA_TITLE,"Asterion-learning.agbackup")
        }
        try {
            host.startActivityForResult(intent,if(export) EXPORT else IMPORT)
        } catch (_: android.content.ActivityNotFoundException) {
            done("A document provider is required")
        }
    }

    private fun done(message: String) {
        if (!alive) return
        Toast.makeText(host,message,Toast.LENGTH_LONG).show()
        refresh()
    }

    private fun <T> run(label: String, work: () -> T, completed: (T) -> Unit) {
        val progress=AlertDialog.Builder(host).setTitle(label).setView(ProgressBar(host)).setCancelable(false).show()
        executor.execute {
            val result=runCatching(work)
            host.runOnUiThread {
                if (!alive) return@runOnUiThread
                progress.dismiss()
                result.fold(completed) { problem ->
                    AlertDialog.Builder(host).setTitle("Backup operation stopped")
                        .setMessage(problem.message ?: problem.javaClass.simpleName)
                        .setPositiveButton("Close",null).show()
                    refresh()
                }
            }
        }
    }

    private fun password(export: Boolean, use: (CharArray) -> Unit) {
        fun field(label: String) = EditText(host).apply {
            hint=label
            inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine()
            isSaveEnabled=false
            importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }
        val first=field("Backup passphrase")
        val second=field("Confirm passphrase")
        val panel=LinearLayout(host).apply {
            orientation=LinearLayout.VERTICAL
            val pad=(resources.displayMetrics.density*18).toInt()
            setPadding(pad,0,pad,0)
            addView(first)
            if(export) addView(second)
        }
        val dialog=AlertDialog.Builder(host).setTitle(if(export) "Protect your learning data" else "Unlock backup")
            .setMessage(if(export) "Use at least 12 characters. Save this passphrase separately. It cannot be recovered."
                else "Enter the passphrase you used when exporting this file.")
            .setView(panel).setNegativeButton("Cancel",null)
            .setPositiveButton(if(export) "Encrypt and save" else "Unlock",null).create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnDismissListener { first.text.clear(); second.text.clear() }
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if(first.length()<12) { first.error="Enter at least 12 characters"; return@setOnClickListener }
            if(export && !android.text.TextUtils.equals(first.text,second.text)) {
                second.error="Passphrases differ"
                return@setOnClickListener
            }
            val passphrase=CharArray(first.length())
            first.text.getChars(0,first.length(),passphrase,0)
            dialog.dismiss()
            use(passphrase)
        }
    }

    private fun read(uri: Uri): ByteArray = app.contentResolver.openInputStream(uri)?.use { input ->
        val out=ByteArrayOutputStream()
        val block=ByteArray(32768)
        while(true) {
            val n=input.read(block)
            if(n<0) break
            require(out.size()+n<=BackupProtection.maxBytes) { "File exceeds the learning archive limit" }
            out.write(block,0,n)
        }
        out.toByteArray()
    } ?: error("Cannot read the selected document")

    private fun review(archive: LearningArchive) {
        val jobs=archive.preferences.getValue(LearningArchive.QUEUE)["jobs"] as String
        val count=org.json.JSONArray(jobs).length()
        val episodes=archive.episodes?.let { "${it.length()} journal entries" } ?: "current journal preserved"
        AlertDialog.Builder(host).setTitle("Replace local learning data?")
            .setMessage("${archive.trajectories.length()} learned routes, $episodes, $count suspended jobs.\n\n"+
                "This replaces profiles, goals, history and the queue. Only restore files you trust. "+
                "Automation will stay paused or off. Review schedules and pending jobs before resuming. "+
                "Game account links, permissions and Codex files stay on this device.")
            .setNegativeButton("Cancel",null).setPositiveButton("Restore") { _,_ ->
                if(AutomationControl.running(app) && !AutomationControl.setMode(app,AutomationControl.Mode.PAUSED)) {
                    done("Could not pause automation")
                    return@setPositiveButton
                }
                run("Restoring learning data",{ GameDataVault.restore(app,archive) }) {
                    done("Learning data restored. Review jobs before resuming.")
                }
            }.show()
    }

    fun result(request: Int, result: Int, data: Intent?) {
        if(result!=Activity.RESULT_OK) return
        val uri=data?.data ?: return
        if(request==EXPORT) password(true) { secret ->
            run("Encrypting learning data",{
                try {
                    val bytes=GameDataVault.export(app)
                    val encrypted=try { BackupProtection.seal(bytes,secret) } finally { bytes.fill(0) }
                    app.contentResolver.openOutputStream(uri,"wt")?.use { it.write(encrypted) }
                        ?: error("Cannot write the selected document")
                } finally { secret.fill('\u0000') }
            }) { done("Encrypted learning backup saved") }
        }
        if(request==IMPORT) run("Reading backup",{ read(uri) }) { bytes ->
            if(BackupProtection.encrypted(bytes)) password(false) { secret ->
                run("Checking backup",{
                    try {
                        val plain=BackupProtection.open(bytes,secret)
                        try { LearningArchive.decode(plain) } finally { plain.fill(0) }
                    } finally { secret.fill('\u0000') }
                },::review)
            } else run("Checking legacy backup",{
                try { LearningArchive.decode(bytes) } finally { bytes.fill(0) }
            },::review)
        }
    }

    companion object {
        private const val EXPORT=102
        private const val IMPORT=103
        private val executor=Executors.newSingleThreadExecutor()
    }
}
