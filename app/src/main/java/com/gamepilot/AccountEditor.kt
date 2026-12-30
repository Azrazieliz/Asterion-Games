package com.gamepilot

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

/** The owner may label an additional profile without giving the app credentials.
 * A declaration is only a selector and must match fresh live evidence. */
internal class AccountEditor(private val activity: Activity) {
    fun open(game: GameProfile, add: Boolean, onSaved: (GameProfile)->Unit) {
        val pad=(18*activity.resources.displayMetrics.density).toInt()
        val content=LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL
            setPadding(pad,pad/2,pad,pad)
        }
        fun info(value: String) {
            content.addView(TextView(activity).apply {
                text=value
                setTextColor(Color.rgb(187,207,229))
                textSize=15f
                setPadding(0,pad/2,0,pad/3)
            })
        }
        fun field(title: String, initial: String=""):EditText {
            info(title)
            return EditText(activity).apply {
                setText(initial)
                contentDescription=title
                isSingleLine=true
                inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
                isSaveEnabled=false
                content.addView(this)
            }
        }
        info("Use the public player ID displayed in the game. Keep login details and passwords private.")
        val label=if(add) field("Account nickname") else null
        val player=field("Player ID")
        val edition=Edition.of(activity,game)
        val server=if(add && game.gameId !in setOf(22,26)) field("Edition code",edition.server) else null
        val realm=if(add) field("Server name or number (optional)") else null
        info("Sign in to the correct account in the game. Asterion checks the visible player ID before using shared installations. Each player needs a distinct ID.")
        val dialog=AlertDialog.Builder(activity).setTitle(if(add) "Add account" else "Link player")
            .setView(ScrollView(activity).apply { addView(content) })
            .setPositiveButton("Save profile",null).setNegativeButton("Cancel",null).create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
        val save=dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        save.setOnClickListener {
            val uid=player.text.toString().trim()
            if(!AccountProfiles.validId(uid)) {
                player.error="Use 5–32 letters, digits, underscores or dashes"
                return@setOnClickListener
            }
            val name=label?.text?.toString()?.trim()
            val shard=realm?.text?.toString().orEmpty()
            val code=server?.text?.toString()?.trim() ?: edition.server
            save.isEnabled=false
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled=false
            dialog.setCancelable(false)
            val app=activity.applicationContext
            executor.execute {
                val result=runCatching { GameAccounts.enroll(app,game,uid,name,shard,code) }
                activity.runOnUiThread {
                    if(activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                    result.onSuccess {
                        dialog.dismiss()
                        onSaved(it)
                    }.onFailure {
                        dialog.setCancelable(true)
                        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled=true
                        save.isEnabled=true
                        Toast.makeText(activity,it.message ?: "Profile could not be saved",Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    companion object {
        private val executor=Executors.newSingleThreadExecutor()
    }
}
