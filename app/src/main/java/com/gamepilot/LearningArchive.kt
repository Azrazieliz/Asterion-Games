package com.gamepilot

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

/** Decode every store before opening a database for writing. The v1 schema
 * intentionally has no provision for importing app permissions or account IDs. */
internal class LearningArchive private constructor(
    val preferences: Map<String, Map<String, Any>>,
    val trajectories: JSONArray,
    val episodes: JSONArray?
) {
    companion object {
        const val LIMIT = 24 * 1024 * 1024
        const val QUEUE = "scheduled_jobs_v1"
        val stores = listOf("profiles", "goal_settings_v1", "goal_ledger_v1", "mastery_policy_v2", LearningScope.STORE, QUEUE)

        private fun JSONObject.text(key: String) = opt(key) as? String ?: error("Invalid $key")
        private fun JSONObject.whole(key: String, range: LongRange = 0L..Long.MAX_VALUE): Long {
            val value = get(key)
            require(value is Int || value is Long) { "Expected integer for $key" }
            return (value as Number).toLong().also { require(it in range) { "Invalid $key" } }
        }

        private fun parse(s: String): Any {
            // Android's recursive JSON parser needs an explicit depth bound.
            var quoted=false
            var escape=false
            var depth=0
            for (c in s) when {
                escape -> escape=false
                quoted && c=='\\' -> escape=true
                c=='"' -> quoted=!quoted
                quoted -> Unit
                c=='{' || c=='[' -> require(++depth<=40)
                c=='}' || c==']' -> require(--depth>=0)
                c=='\'' || c=='/' || c=='#' -> error("Invalid archive encoding")
            }
            require(!quoted && depth==0)
            require('\u0000' !in s)
            val tokener=JSONTokener(s)
            val value=tokener.nextValue()
            require(tokener.nextClean()=='\u0000')
            return value
        }

        private fun profiles(rows: JSONArray) {
            val ids=hashSetOf<Long>()
            val profiles=mutableListOf<GameProfile>()
            repeat(rows.length()) { i ->
                val row=rows.getJSONObject(i)
                require(ids.add(row.whole("id",1L..1000000L))) { "Duplicate profile ID" }
                require(row.text("title").isNotBlank())
                if (row.has("package")) row.text("package")
                val id=row.getInt("id")
                val gameId=if(row.has("gameId")) row.whole("gameId",1L..1000000).toInt() else id
                profiles.add(GameProfile(id,row.text("title"),row.optString("package"),0,0,false,emptyList(),
                    gameId=gameId,accountToken=row.optString("accountToken"),realm=row.optString("realm"),
                    editionCode=row.optString("editionCode")))
                for (field in listOf("enabled","adaptive")) if (row.has(field)) require(row.get(field) is Boolean)
                for ((field, range) in mapOf("hour" to 0L..23L,"minute" to 0L..59L,
                    "resetHour" to 0L..23L,"resetMinute" to 0L..59L,"weekStart" to 1L..7L,
                    "daysMask" to 1L..127L, "maxMinutes" to 0L..Int.MAX_VALUE.toLong()))
                    if (row.has(field)) row.whole(field,range)
                if (row.has("serverZone")) row.text("serverZone").takeIf { it.isNotBlank() }?.let { java.time.ZoneId.of(it) }
                if (row.has("actions")) row.getJSONArray("actions")
                for (step in row.rows("actions")) {
                    when (step.text("type")) {
                        "tap","swipe" -> {
                            val coords=if (step.text("type")=="tap") listOf("x","y") else listOf("x1","y1","x2","y2")
                            coords.forEach { require(step.get(it) is Number && step.getDouble(it) in 0.0..1.0) }
                            if(step.has("ms")) step.whole("ms",1L..60000L)
                        }
                        "text" -> require(step.text("text").isNotBlank())
                        "wait" -> step.whole("ms",0L..600000L)
                        else -> error("Unknown saved gesture")
                    }
                }
            }
            AccountProfiles.validate(profiles)
        }

        private fun decodeStore(name: String, data: JSONObject, portable: Boolean): Map<String, Any> {
            if (name==QUEUE) {
                val raw=if(data.has("jobs")) data.text("jobs") else "[]"
                require(parse(raw) is JSONArray)
                val jobs=PendingJob.decode(raw,
                    { data.optBoolean("eventOnly.$it") }, { data.optLong("lastAttempt_$it") })
                // A portable backup cannot authorize resuming any installation.
                if (portable) return mapOf("jobs" to PendingJob.encode(jobs.map { it.copy(scope=null) }))
                return data.keys().asSequence().associateWith { key ->
                    when {
                        key=="jobs" -> raw
                        key.startsWith("lastAttempt_") -> data.whole(key)
                        key.startsWith("eventOnly.") -> data.getBoolean(key)
                        else -> error("Unexpected queue field")
                    }
                }
            }
            return data.keys().asSequence().associateWith { key ->
                val raw=data.text(key)
                if(name==LearningScope.STORE) {
                    require(key.toInt()>0 && raw.isNotBlank() && LearningScope.valid(raw))
                    return@associateWith raw
                }
                val value=parse(raw)
                when(name) {
                    "profiles" -> { require(key=="game_profiles"); profiles(value as JSONArray) }
                    "goal_settings_v1" -> {
                        require(key.substringBefore("@").toInt()>0 && LearningScope.valid(key.substringAfter("@","")) && value is JSONArray)
                        repeat(value.length()) {
                            val row=value.getJSONObject(it)
                            GoalType.valueOf(row.text("type"))
                            if (row.has("enabled")) require(row.get("enabled") is Boolean)
                            if (row.has("targetRuns")) row.whole("targetRuns",1L..999L)
                            if (row.has("cues")) row.getJSONArray("cues")
                        }
                    }
                    "goal_ledger_v1" -> GoalStatus.valueOf((value as JSONObject).text("status"))
                    "mastery_policy_v2" -> require(value is JSONObject)
                }
                raw
            }
        }

        fun decode(bytes: ByteArray, portable: Boolean = true): LearningArchive {
            require(bytes.size in 1..LIMIT) { "Empty backup or larger than 24 MiB" }
            val json=parse(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()) as JSONObject
            require(json.text("project")=="AsterionPilot" && json.whole("format")==1L) { "Unsupported backup format" }
            json.whole("rosterSize",1L..1000000)
            val prefs=json.getJSONObject("preferences")
            val stores=stores.associateWith {
                if(it==LearningScope.STORE && !prefs.has(it)) emptyMap() else decodeStore(it,prefs.getJSONObject(it),portable)
            }
            val trajectories=json.getJSONArray("trajectories")
            val episodes=if(json.has("episodes")) json.getJSONArray("episodes") else null
            require(trajectories.length()<=25000 && (episodes?.length() ?: 0)<=15000)
            val identities=hashSetOf<List<Any>>()
            repeat(trajectories.length()) { i ->
                val row=trajectories.getJSONObject(i)
                val game=row.whole("game",1L..1000000)
                require(LearningScope.valid(row.optString("namespace","")))
                require(identities.add(listOf(game,row.optString("namespace",""),row.text("goal"),row.text("scene"),row.text("action")))) {
                    "Duplicate trajectory at $i"
                }
                row.text("label")
                row.text("destination")
                for(axis in listOf("x","y")) require(row.get(axis) is Number && row.getDouble(axis) in 0.0..1.0)
                for(field in listOf("attempts","changes","verified")) row.whole(field,0L..Int.MAX_VALUE.toLong())
                if(row.has("updatedAt")) row.whole("updatedAt")
            }
            if (episodes!=null) repeat(episodes.length()) { i ->
                val row=episodes.getJSONObject(i)
                require(LearningScope.valid(row.optString("namespace","")))
                row.whole("game",1L..1000000)
                row.whole("at")
                listOf("goal","phase","scene","action","labels","details").forEach { row.text(it) }
            }
            return LearningArchive(stores,trajectories,episodes)
        }
    }
}
