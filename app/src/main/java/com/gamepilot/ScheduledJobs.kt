package com.gamepilot

import android.content.Context

/** Jobs survive process death. Old entries lacking identity remain visible for
 * review, never bindings to whichever package happens to occupy an ID now. */
object ScheduledJobs {
    private const val KEY = "jobs"
    private fun prefs(context: Context) = context.getSharedPreferences("scheduled_jobs_v1", 0)

    internal fun identity(context: Context, game: GameProfile) =
        digest("${game.id}|${game.packageName}|${Edition.of(context,game).key}${game.binding}")

    private fun read(context: Context): List<PendingJob>? {
        val store = prefs(context)
        return try {
            PendingJob.decode(store.getString(KEY, "[]") ?: "[]",
                { store.getBoolean("eventOnly.$it", false) }, { store.getLong("lastAttempt_$it", 0L) })
        } catch (_: Exception) { null } // Preserve malformed records until explicit recovery.
    }

    private fun write(context: Context, jobs: List<PendingJob>): Boolean =
        prefs(context).edit().putString(KEY, PendingJob.encode(jobs)).commit()

    @Synchronized fun eventOnly(context: Context, game: GameProfile): Boolean {
        val jobs = read(context) ?: return true
        val scope = identity(context, game)
        return jobs.any { it.scope == scope && it.game == game.id && it.eventOnly }
    }

    @Synchronized fun enqueue(context: Context, game: GameProfile, eventOnly: Boolean? = null): Boolean {
        if (game.packageName.isBlank()) return false
        val jobs = read(context) ?: return false
        val scope = identity(context, game)
        val now = System.currentTimeMillis()
        val old = jobs.firstOrNull { it.game == game.id && it.scope == scope }
        val next = old?.coalesce(eventOnly, now) ?: PendingJob(game.id, scope, now, eventOnly == true)
        return old == next || write(context, jobs - listOfNotNull(old).toSet() + next)
    }

    @Synchronized fun started(context: Context, game: GameProfile): Boolean {
        if (!enqueue(context, game)) return false
        val jobs = read(context) ?: return false
        val scope = identity(context, game)
        val now = System.currentTimeMillis()
        if (!write(context, jobs.map { if (it.game == game.id && it.scope == scope) it.copy(attempt = now) else it }))
            return false
        Events.record(context, "${game.title}: job in progress, retained until verified")
        return true
    }

    @Synchronized fun finished(context: Context, game: GameProfile, verified: Boolean) {
        val scope = identity(context, game)
        if (verified) {
            val jobs = read(context)
            if (jobs == null || !write(context, jobs.filterNot { it.game == game.id && it.scope == scope })) {
                Events.record(context, "${game.title}: verified, unable to update queue")
                return
            }
        }
        Events.record(context, "${game.title}: ${if (verified) "verified and dequeued" else "unfinished, retained for retry"}")
    }

    @Synchronized fun cancel(context: Context, id: Int) {
        val game = Profiles.all(context).singleOrNull { it.id == id } ?: return
        val scope = identity(context, game)
        val jobs = read(context) ?: return
        if (!write(context, jobs.filterNot { it.game == id && it.scope == scope }))
            Events.record(context, "Unable to cancel pending work for ${game.title}")
    }

    @Synchronized fun cancelAll(context: Context) {
        if (!prefs(context).edit().clear().commit()) Events.record(context, "Queue clear failed")
    }

    @Synchronized fun recover(context: Context, ignoreCooldown: Boolean = false): List<GameProfile> {
        val profiles = Profiles.all(context).associateBy { it.id }
        val now = System.currentTimeMillis()
        return read(context).orEmpty().sortedBy { it.queuedAt }.mapNotNull { job ->
            val game = profiles[job.game] ?: return@mapNotNull null
            game.takeIf {
                it.packageName.isNotBlank() && job.ready(identity(context,it),now,ignoreCooldown) &&
                    (job.eventOnly || PursuitWake.due(AccountState(context,it),now)==null)
            }
        }.distinctBy { it.id }
    }

    fun pendingCount(context: Context) = read(context)?.size ?: 0

    internal fun held(context: Context, game: GameProfile): List<PendingJob>? {
        val scope = identity(context, game)
        return read(context)?.filter { it.game == game.id && it.scope != scope }
    }

    @Synchronized internal fun review(context: Context, game: GameProfile, job: PendingJob, resume: Boolean) {
        val current = Profiles.all(context).single { it.id == game.id }
        check(current == game && held(context, current)?.contains(job) == true) { "Profile or job changed. Refresh first." }
        val jobs = requireNotNull(read(context))
        val next = jobs - job
        if (!resume) { check(write(context, next)); return }
        require(game.packageName.isNotBlank())
        val scope = identity(context, game)
        require(next.none { it.scope == scope }) { "Finish the current job before resuming this one." }
        check(write(context, next + job.copy(scope = scope, queuedAt = System.currentTimeMillis(), attempt = 0)))
    }
}
