package com.gamepilot

import android.content.Context
import org.json.JSONObject

/**
 * Explicit, separate game-account identity. Links only from independently
 * repeated UID/player-ID text on a live game screen; not from guessed login
 * names, other game profiles or a Codex catalogue row.
 */
object GameAccounts {
    data class Account(val gameId: Int, val packageName: String, val region: String,
                       val playerId: String?, val confirmedAt: Long, val evidence: String)
    private val candidates = mutableMapOf<String, IdentityEvidence>()
    @Synchronized fun foregroundChanged() = candidates.clear()

    fun region(gameId: Int): String = when(gameId) {
        22 -> "JP"
        26 -> "Global"
        else -> "Unknown"
    }
    private fun prefs(context: Context) =
        context.getSharedPreferences("game_account_links_v1", Context.MODE_PRIVATE)

    private fun scope(context: Context, game: GameProfile) =
        Edition.of(context, game.id).key + "." + digest(game.packageName)

    fun current(context: Context, game: GameProfile): Account {
        val json = try {
            val links = prefs(context)
            val legacy = links.getString(game.id.toString(), "{}")
            JSONObject(links.getString(scope(context, game), legacy) ?: "{}")
        } catch (_: Exception) { JSONObject() }
        val matchesPackage = json.optString("package") == game.packageName &&
            json.optString("region") == Edition.of(context, game.id).server
        val uid = if (matchesPackage) json.optString("player_id").ifBlank { null } else null
        return Account(game.id, game.packageName, Edition.of(context,game.id).server, uid,
            if (uid == null) 0L else json.optLong("confirmed_at"),
            if (uid == null) "" else json.optString("evidence"))
    }
    /**
     * Only two observations of the SAME explicitly labeled identifier can
     * link an account. No passwords, auth tokens or cookies are read.
     */
    @Synchronized fun observe(context: Context, game: GameProfile, frame: LiveFrame) {
        if (game.packageName.isBlank()) return
        val identity = scope(context, game)
        val previous = current(context, game)
        val evidence = candidates.getOrPut(identity) { IdentityEvidence() }
        val result = evidence.inspect(frame.texts.map { it.label }, frame.time,
            System.currentTimeMillis(), previous.playerId)
        val store = AccountState(context, game).store
        when (result.decision) {
            IdentityEvidence.Decision.CONFLICT -> {
                if (!store.getBoolean("accountConflict", false)) {
                    store.edit().putBoolean("accountConflict", true).commit()
                    Events.record(context, "${game.title}: conflicting live player IDs, input and learning paused")
                }
            }
            IdentityEvidence.Decision.CONFIRMED -> {
                if (previous.playerId == null) {
                    val doc = JSONObject().put("package", game.packageName)
                        .put("player_id", requireNotNull(result.player)).put("confirmed_at", frame.time)
                        .put("region", previous.region).put("evidence", "repeated_live_uid")
                    if (!prefs(context).edit().putString(identity, doc.toString()).commit()) return
                    Events.record(context, "Verified account link for ${game.title}: labeled UID observed twice")
                }
                if (store.contains("accountConflict")) store.edit().remove("accountConflict").commit()
            }
            else -> Unit
        }
    }
}
