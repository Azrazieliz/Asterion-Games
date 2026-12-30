package com.gamepilot

import android.content.Context
import android.util.Base64
import org.json.JSONObject

/**
 * User declarations select a profile but never establish a live identity.
 * Only repeated labelled observations within the current foreground visit
 * can authorize input for a shared installation.
 */
object GameAccounts {
    data class Account(val gameId: Int, val packageName: String, val region: String,
                       val playerId: String?, val confirmedAt: Long, val evidence: String,
                       val expected: String? = playerId, val readable: Boolean = true)
    enum class Gate { READY, WAIT, MISMATCH }
    private const val KEY="games.account-links.v2"
    private val candidates = mutableMapOf<String, IdentityEvidence>()
    private val verified = mutableMapOf<String,String>()
    private val decrypted = mutableMapOf<String, Pair<String,Account>>()
    @Synchronized fun foregroundChanged() {
        candidates.clear()
        verified.clear()
    }

    fun region(gameId: Int): String = when(gameId) {
        22 -> "JP"
        26 -> "Global"
        else -> "Unknown"
    }
    private fun prefs(context: Context) =
        context.getSharedPreferences("game_account_links_v1", Context.MODE_PRIVATE)

    private fun scope(context: Context, game: GameProfile) =
        Edition.of(context,game).key + "." + digest(game.packageName) + game.binding

    @Synchronized fun current(context: Context, game: GameProfile): Account {
        val key=scope(context,game)
        val server=Edition.of(context,game).server
        val empty=Account(game.id,game.packageName,server,null,0,"")
        val links=prefs(context)
        val protected=links.getString("secure.$key",null)
        val raw=protected ?: if(!game.secondary)
            links.getString(key,links.getString(game.id.toString(),null)) else null
        if(raw==null) return empty
        decrypted[key]?.takeIf { it.first==raw && it.second.gameId==game.id }?.let { return it.second }
        return try {
            val text=if(protected==null) raw else
                String(LocalProtection.open(KEY,Base64.decode(raw,Base64.NO_WRAP)),Charsets.UTF_8)
            val json=JSONObject(text)
            if (protected!=null) require(json.getString("scope")==key && json.getInt("profile")==game.id)
            if(json.optString("package")!=game.packageName || json.optString("region")!=server) return empty
            val uid=json.optString("player_id").ifBlank { null }
            val expected=json.optString("expected").ifBlank { uid }
            require(expected!=null && AccountProfiles.validId(expected) && (uid==null || expected==uid))
            empty.copy(playerId=uid,confirmedAt=if(uid==null) 0L else json.optLong("confirmed_at"),
                evidence=json.optString("evidence"),expected=expected).also { decrypted[key]=raw to it }
        } catch (_:Exception) {
            empty.copy(readable=false)
        }
    }

    private fun write(context: Context, game: GameProfile, expected: String, at: Long?) {
        val key=scope(context,game)
        val doc=obj("scope" to key,"profile" to game.id,"package" to game.packageName,
            "region" to Edition.of(context,game).server,"expected" to expected)
        if(at!=null) doc.put("player_id",expected).put("confirmed_at",at).put("evidence","repeated_live_uid")
        val bytes=LocalProtection.seal(KEY,doc.toString().toByteArray())
        check(prefs(context).edit().putString("secure.$key",Base64.encodeToString(bytes,Base64.NO_WRAP)).commit()) {
            "Could not save player identity"
        }
        decrypted.remove(key)
    }

    /** Credentials and login automation are never part of profile enrollment. */
    @Synchronized fun enroll(context: Context, game: GameProfile, uid: String, label: String?, realm: String,
                             editionCode: String): GameProfile {
        check(!GameDataVault.recovering && GameAccessibilityService.instance?.playing!=true) {
            "Pause the active session before changing accounts"
        }
        val profiles=Profiles.all(context)
        require(game in profiles && game.packageName.isNotBlank())
        val group=profiles.filter { it.packageName==game.packageName }
        val owner=group.single { it.id==game.gameId }
        val player=uid.trim()
        require(AccountProfiles.validId(player)) { "Use the 5–32 character player ID shown in the game" }
        require(group.all { it.gameId==owner.id }) { "Resolve the duplicate package assignment first" }
        require(group.none { current(context,it).expected==player }) { "This player already has a profile" }
        val next=if(label==null) {
            val existing=current(context,game)
            require(existing.readable && existing.expected==null) { "A player is already linked to this profile" }
            game
        } else {
            require(current(context,owner).expected!=null) { "Link the primary player first" }
            val edition=if(editionCode.isBlank()) Edition.of(context,owner) else Edition(owner.id,editionCode.trim())
            AccountProfiles.create(profiles,owner,label,realm,edition)
        }
        write(context,next,player,null)
        if(next!=game) Profiles.save(context,profiles+next)
        foregroundChanged()
        return next
    }

    fun group(context:Context,game:GameProfile) = Profiles.all(context).filter { it.packageName==game.packageName }
    internal fun routable(context:Context,game:GameProfile,group:List<GameProfile> = group(context,game)) =
        current(context,game).readable && AccountProfiles.routable(game,group) { current(context,it).expected }

    @Synchronized fun ready(context:Context,game:GameProfile):Boolean {
        val group=group(context,game)
        if(!routable(context,game,group)) return false
        val owner=current(context,game)
        if(group.size==1 && owner.expected==null) return true
        // Previously linked single-player installations keep their established
        // routine behavior. Enrolled players always require a fresh live link.
        if(group.size==1 && owner.playerId!=null && !game.secondary) return true
        return verified[game.packageName]==scope(context,game) && owner.playerId!=null
    }

    @Synchronized fun passive(context:Context,group:List<GameProfile>,frame:LiveFrame):GameProfile? {
        val first=group.firstOrNull() ?: return null
        val ids=IdentityEvidence.identifiers(frame.texts.map { it.label })
        val target=if(group.size==1) first else if(ids.isEmpty()) {
            group.singleOrNull { verified[first.packageName]==scope(context,it) }
        } else group.singleOrNull { current(context,it).expected==ids.singleOrNull() }
        if(target==null) {
            if(ids.isNotEmpty()) foregroundChanged()
            return null
        }
        return target.takeIf { observe(context,it,frame)==Gate.READY }
    }

    @Synchronized fun observe(context: Context, game: GameProfile, frame: LiveFrame):Gate {
        if (game.packageName.isBlank()) return Gate.MISMATCH
        val identity=scope(context,game)
        val previous=current(context,game)
        if (!previous.readable) return Gate.MISMATCH
        val evidence=candidates.getOrPut(identity) { IdentityEvidence() }
        val result=evidence.inspect(frame.texts.map { it.label },frame.time,
            System.currentTimeMillis(),previous.expected)
        val store=AccountState(context,game).store
        when(result.decision) {
            IdentityEvidence.Decision.CONFLICT -> {
                foregroundChanged()
                // A different player in a shared app may legitimately be the
                // next queued job. Never credit or block that other profile.
                if (group(context,game).size==1 && !store.getBoolean("accountConflict",false)) {
                    store.edit().putBoolean("accountConflict",true).commit()
                }
                Events.record(context,"${game.title} · live player mismatch, no input or learning")
                return Gate.MISMATCH
            }
            IdentityEvidence.Decision.CONFIRMED -> {
                if (previous.playerId==null) {
                    try {
                        write(context,game,requireNotNull(result.player),frame.time)
                    } catch (_: Exception) {
                        Events.record(context,"${game.title} · identity storage unavailable")
                        return Gate.MISMATCH
                    }
                    Events.record(context,"${game.title} · verified player ID from two live observations")
                }
                if(store.contains("accountConflict") && !store.edit().remove("accountConflict").commit()) return Gate.MISMATCH
                verified[game.packageName]=identity
            }
            IdentityEvidence.Decision.CANDIDATE -> {
                if(verified[game.packageName]!=identity) verified.remove(game.packageName)
                if(previous.playerId==null) return Gate.WAIT
            }
            else -> Unit
        }
        return if(ready(context,game)) Gate.READY else Gate.WAIT
    }
}
