package com.gamepilot

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** All names come from the supplied launcher image. Truncated labels remain marked as such. */
object GameRoster {
    val titles = listOf(
        "Honkai Impact 3rd", "Arknights: Endfield", "GODDESS OF VICTORY: NIKKE",
        "Bleach", "ONE PIECE…", "Honkai: Star Rail", "Chaos Zero Nightmare",
        "Arknights", "放置少女", "リバ×リバ", "Azur Lane", "Wuthering Waves",
        "Reverse: 1999", "E.T.E Chronicle", "Goddess P…", "Stellar Affin…",
        "TenkafuMA!", "Mirrors High", "Yu-Gi-Oh! Duel Links", "Dokkan",
        "SLIME IM", "少女廻戦", "7DS", "Fate/GO", "Echocalypse", "Attack on Time"
    )
}

data class GameProfile(
    val id: Int, val title: String, val packageName: String,
    val hour: Int, val minute: Int, val enabled: Boolean,
    val actions: List<GameAction>, val adaptive: Boolean = true,
    val maxMinutes: Int = 0,
    val resetHour: Int = 0,
    val resetMinute: Int = 0,
    val serverZone: String = "",
    val weekStart: Int = 1,
    val daysMask: Int = ServerCalendar.EVERY_DAY,
    // id remains the unique opaque scheduling and learning profile ID.
    // gameId owns mechanics, source records and title-specific safety rules.
    val gameId: Int = id,
    val accountToken: String = "",
    val realm: String = "",
    val editionCode: String = ""
) {
    val secondary get() = id != gameId
    val binding get() = if (secondary) ".$accountToken" else ""
    val displayTitle get() = when (id) {
        22 -> "Shoujo Kaisen · JP"
        26 -> "Shoujo Kaisen · Global"
        else -> title
    }
}

sealed class GameAction {
    data class Tap(val x: Float, val y: Float, val duration: Long = 80) : GameAction()
    data class Swipe(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val duration: Long = 450) : GameAction()
    data class Wait(val milliseconds: Long) : GameAction()
    data class ClickText(val text: String) : GameAction()
}

object Profiles {
    private const val KEY = "game_profiles"
    private val initial by lazy { defaults() }
    // Several live safety checks can read the same profile collection within
    // one observation. Invalidate by the complete persisted representation.
    @Volatile private var decoded: Pair<String,List<GameProfile>>?=null
    fun defaults() = GameRoster.titles.mapIndexed { index, name ->
        GameProfile(index + 1, name, "", 6, 0, false, emptyList())
    }
    fun all(context: Context): List<GameProfile> {
        val raw = context.getSharedPreferences("profiles", 0).getString(KEY, null) ?: return initial
        decoded?.takeIf { it.first==raw }?.let { return it.second }
        return try {
            val array = JSONArray(raw)
            val saved = (0 until array.length()).map { i ->
                val o = array.getJSONObject(i)
                val steps = o.optJSONArray("actions") ?: JSONArray()
                GameProfile(
                    o.getInt("id"), o.getString("title"), o.optString("package"),
                    o.optInt("hour", 6), o.optInt("minute", 0), o.optBoolean("enabled"),
                    (0 until steps.length()).mapNotNull { idx -> parseAction(steps.getJSONObject(idx)) },
                    o.optBoolean("adaptive", true), o.optInt("maxMinutes", 0).coerceAtLeast(0),
                    o.optInt("resetHour", 0).coerceIn(0, 23),
                    o.optInt("resetMinute", 0), o.optString("serverZone", ""),
                    o.optInt("weekStart", 1), o.optInt("daysMask", ServerCalendar.EVERY_DAY),
                    o.optInt("gameId", o.getInt("id")), o.optString("accountToken", ""),
                    o.optString("realm", ""), o.optString("editionCode", "")
                ).let { profile ->
                    // Keep the profile editable, but never schedule using a guessed zone or invalid time.
                    if (runCatching { profile.calendar }.isSuccess) profile
                    else profile.copy(enabled = false, serverZone = "", hour = 6, minute = 0,
                        resetMinute = 0, weekStart = 1, daysMask = ServerCalendar.EVERY_DAY)
                }
            }
            val known = initial.map { default -> saved.find { it.id == default.id } ?: default }
            val combined=known + saved.filter { it.id > initial.size }.sortedBy { it.id }
            AccountProfiles.validate(combined)
            combined.also { decoded=raw to it }
        } catch (_: Exception) { initial }
    }
    /** One-time upgrade from the old default; later explicit user changes are preserved. */
    fun migrateGame26NoFixedTimeout(context: Context) {
        val migration = context.getSharedPreferences("policy_migrations", 0)
        if (migration.getBoolean("game26_unlimited_v1", false)) return
        val old = all(context)
        val updated = old.map { p ->
            if (p.id == 26 && p.maxMinutes == 20) p.copy(maxMinutes = 0) else p
        }
        if (updated != old) save(context, updated)
        migration.edit().putBoolean("game26_unlimited_v1", true).apply()
    }
    fun save(context: Context, profiles: List<GameProfile>) {
        val all = JSONArray()
        check(!GameDataVault.recovering) { "Finish learning recovery first" }
        AccountProfiles.validate(profiles)
        LearningScope.bindExisting(context,Profiles.all(context))
        profiles.sortedBy { it.id }.forEach { p ->
            val o = JSONObject().put("id", p.id).put("title", p.title).put("package", p.packageName)
                .put("hour", p.hour).put("minute", p.minute).put("enabled", p.enabled)
                .put("adaptive", p.adaptive).put("maxMinutes", p.maxMinutes)
                .put("resetHour", p.resetHour).put("resetMinute", p.resetMinute)
                .put("serverZone", p.serverZone).put("weekStart", p.weekStart).put("daysMask", p.daysMask)
                .put("gameId", p.gameId).put("accountToken", p.accountToken)
                .put("realm", p.realm).put("editionCode", p.editionCode)
            val actions = JSONArray()
            p.actions.forEach { step ->
                val s = when (step) {
                    is GameAction.Tap -> JSONObject().put("type", "tap").put("x", step.x.toDouble()).put("y", step.y.toDouble()).put("ms", step.duration)
                    is GameAction.Swipe -> JSONObject().put("type", "swipe").put("x1", step.x1.toDouble()).put("y1", step.y1.toDouble()).put("x2", step.x2.toDouble()).put("y2", step.y2.toDouble()).put("ms", step.duration)
                    is GameAction.Wait -> JSONObject().put("type", "wait").put("ms", step.milliseconds)
                    is GameAction.ClickText -> JSONObject().put("type", "text").put("text", step.text)
                }
                actions.put(s)
            }
            o.put("actions", actions)
            all.put(o)
        }
        check(context.getSharedPreferences("profiles", 0).edit().putString(KEY, all.toString()).commit()) {
            "Could not save profile changes"
        }
    }
    private fun parseAction(o: JSONObject): GameAction? = when (o.optString("type")) {
        "tap" -> GameAction.Tap(o.getDouble("x").toFloat(), o.getDouble("y").toFloat(), o.optLong("ms", 80))
        "swipe" -> GameAction.Swipe(o.getDouble("x1").toFloat(), o.getDouble("y1").toFloat(), o.getDouble("x2").toFloat(), o.getDouble("y2").toFloat(), o.optLong("ms", 450))
        "wait" -> GameAction.Wait(o.getLong("ms"))
        "text" -> GameAction.ClickText(o.getString("text"))
        else -> null
    }
}
