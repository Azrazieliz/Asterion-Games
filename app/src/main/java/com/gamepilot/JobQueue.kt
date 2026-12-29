package com.gamepilot

import org.json.JSONArray
import org.json.JSONObject

/** The queue and all retry state are encoded as a single preference value.
 * A null scope is reserved for v1 rows whose original package cannot be proven. */
internal data class PendingJob(
    val game: Int, val scope: String?, val queuedAt: Long, val eventOnly: Boolean, val attempt: Long = 0
) {
    init { require(game > 0 && queuedAt > 0 && attempt >= 0) }

    fun coalesce(trigger: Boolean?, at: Long): PendingJob {
        // A newly due event may preempt a cooling-down routine. A duplicate
        // recovery or pause must never widen an event-only authorization.
        val wake = trigger != null && trigger != eventOnly
        return copy(eventOnly = eventOnly && trigger != false,
            queuedAt = if (wake) at else queuedAt, attempt = if (wake) 0 else attempt)
    }

    fun ready(identity: String, now: Long, ignoreCooldown: Boolean): Boolean {
        if (scope != identity || now < queuedAt) return false
        return ignoreCooldown || attempt == 0L || now - attempt >= 600_000L
    }

    companion object {
        fun decode(raw: String, oldEvent: (Int) -> Boolean, oldAttempt: (Int) -> Long): List<PendingJob> {
            val rows = JSONArray(raw)
            return List(rows.length()) { i ->
                val row = rows.getJSONObject(i)
                val id = row.getInt("id")
                PendingJob(id, if (row.has("scope")) row.getString("scope") else null,
                    row.getLong("queuedAt"), if (row.has("eventOnly")) row.getBoolean("eventOnly") else oldEvent(id),
                    if (row.has("attempt")) row.getLong("attempt") else oldAttempt(id))
            }
        }

        fun encode(jobs: List<PendingJob>): String {
            val rows = JSONArray()
            for (job in jobs) rows.put(JSONObject().put("id", job.game).put("scope", job.scope)
                .put("queuedAt", job.queuedAt).put("eventOnly", job.eventOnly).put("attempt", job.attempt))
            return rows.toString()
        }
    }
}
