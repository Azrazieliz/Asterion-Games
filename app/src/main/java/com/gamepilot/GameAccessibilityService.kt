package com.gamepilot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.ArrayDeque

/** Direct input controller, sequential queue and adaptive live-scene agent. */
class GameAccessibilityService : AccessibilityService() {
    companion object { @Volatile var instance: GameAccessibilityService? = null; private set }
    private val main = Handler(Looper.getMainLooper())
    private val queue = ArrayDeque<GameProfile>()
    private lateinit var brain: Brain
    private var semantic:SemanticSession?=null
    private var world:WorldEvidence?=null
    private val planning=java.util.concurrent.Executors.newSingleThreadExecutor()
    private var pursuit:PursuitSession?=null
    private fun closePursuit() { pursuit?.close(); pursuit=null; world=null; dispatchFrame=null; semantic=null }
    private var dispatchFrame:LiveFrame?=null
    private val obligations=mutableMapOf<String,org.json.JSONObject>()
    private var operationStarted=false
    private var foregroundSince=0L
    private var generation = 0
    @Volatile var playing=false; private set
    private var active: GameProfile? = null
    private var expiry = 0L
    private var actionCount = 0
    private var sessionStartedAt = 0L
    private var startGoalCounts = emptyMap<String, Int>()
    private var sessionObjectiveSignature = ""
    private var sessionAccount = ""
    private var sessionScope = ""
    private var sessionTargetGoals = 0
    private var lastAction: Brain.Choice? = null
    private var lastBefore: LiveFrame? = null
    private var lastFrameTime = 0L
    private var lastGestureAt=0L
    private var isDispatching = false
    private var missingFramesSince = 0L
    private var noCandidatesSince = 0L
    private var wrongAppChecks = 0
    private var launchStartedAt = 0L
    private var foregroundConfirmed = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastRecoveryTime = 0L
    private val exploredScenes = mutableSetOf<String>()
    @Volatile private var lastWindowPackage: String? = null

    override fun onServiceConnected() {
        GameAccounts.foregroundChanged()
        instance = this
        if (::brain.isInitialized) brain.close()
        brain = Brain(this)
        if (!GameDataVault.recovering) Profiles.migrateGame26NoFixedTimeout(this)
        Events.record(this, "Accessibility controller connected")
        AutomationNotification.refresh(this)
        if (AutomationControl.running(this)) ScheduledJobs.recover(this).forEach(::enqueue)
    }
    private val bulletins=BulletinReader()
    private val demonstrations by lazy { Demonstrations(this) }
    private var accountLastScanAt = 0L
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (GameDataVault.recovering) return
        val pkg = event?.packageName?.toString()
        if(!playing && event!=null && pkg==lastWindowPackage) demonstrations.observe(event)
        if (event != null && pkg != null &&
            (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
             event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) &&
            pkg != packageName) {
            val now = System.currentTimeMillis()
            // Passive identity observation also works during manual gameplay.
            // It must never click or attempt to run a daily routine.
            if (!playing && now - accountLastScanAt >= 1200L) {
                accountLastScanAt = now
                val candidates = Profiles.all(this).filter { it.packageName == pkg }
                if (candidates.isNotEmpty()) {
                    val live = VisionBus.latest
                    val frame = LiveUnderstanding.fuse(live?.takeIf { now-it.time in 0..2500L && it.time>=foregroundSince },
                        UiTreePerception.snapshot(rootInActiveWindow, resources.displayMetrics, pkg))
                    if (frame != null && frame.time>=foregroundSince && pkg==lastWindowPackage) {
                        val owner=GameAccounts.passive(this,candidates,frame)
                        if(owner!=null && !frame.conflictingCount && !AccountState(this,owner).held) {
                            demonstrations.after(owner,frame)
                            bulletins.observe(AccountState(this,owner),frame)
                        }
                    }
                }
            }
        }
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (pkg!=lastWindowPackage) {
                GameAccounts.foregroundChanged()
                foregroundSince=System.currentTimeMillis()
                VisionBus.reset()
                lastWindowPackage=pkg
            }
            val now = System.currentTimeMillis()
            if (AutomationControl.running(this) && now - lastRecoveryTime > 20_000 &&
                getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != true) {
                lastRecoveryTime = now
                ScheduledJobs.recover(this).forEach(::enqueue)
            }
        }
    }
    override fun onInterrupt() { stopAll() }
    override fun onDestroy() {
        stopAll()
        if (::brain.isInitialized) brain.close()
        planning.shutdownNow()
        if (instance===this) instance=null
        super.onDestroy()
    }

    fun interruptGame(gameId:Int) {
        queue.removeAll { it.id==gameId }
        if(active?.id!=gameId) return
        generation++
        closePursuit()
        active=null
        playing=false
        isDispatching=false
        releaseWakeLock()
        brain.resetSession()
        SessionStatus.set(this,gameId,"",SessionStatus.Stage.PAUSED,"Interrupted by signed Control command")
        main.post { startNext() }
    }
    fun enqueue(p: GameProfile) {
        if (!AutomationControl.enabled(this)) return
        if (!ScheduledJobs.enqueue(this, p)) {
            Events.record(this, "${p.title}: unable to retain job, no input scheduled")
            return
        }
        val scope = ScheduledJobs.identity(this, p)
        if (!AutomationControl.running(this)) return
        main.post {
            if (!AutomationControl.running(this) || scope != ScheduledJobs.identity(this, p) ||
                !ScheduledJobs.recover(this, true).any { it.id == p.id }) return@post
            val current=Profiles.all(this).singleOrNull { it.id==p.id && it.packageName==p.packageName }?:return@post
            if (queue.none { it.id == p.id } && active?.id != p.id) queue.addLast(current)
            if (active == null) startNext()
        }
    }
    /** Immediately invalidates queued callbacks; keeps active and queued jobs persistent. */
    fun pauseAndRetain() {
        active?.let {
            SessionStatus.set(this,it.id,it.title,SessionStatus.Stage.PAUSED)
            ScheduledJobs.enqueue(this, it)
        }
        queue.forEach { ScheduledJobs.enqueue(this, it) }
        stopAll(cancelPending = false)
    }
    /** No blind continuation from stale coordinates; restart from live screen state. */
    fun recoverPending() {
        if (!AutomationControl.running(this)) return
        ScheduledJobs.recover(this, ignoreCooldown = true).forEach(::enqueue)
    }
    fun stopAll(cancelPending: Boolean = false) {
        if (cancelPending)
            SessionStatus.set(this,-1,"",SessionStatus.Stage.IDLE)
        generation++
        closePursuit()
        main.removeCallbacksAndMessages(null)
        queue.clear()
        active = null
        playing=false
        sessionTargetGoals = 0
        sessionObjectiveSignature = ""
        lastAction = null
        lastBefore = null
        isDispatching = false
        if (::brain.isInitialized) brain.resetSession()
        releaseWakeLock()
        if (cancelPending) ScheduledJobs.cancelAll(this)
        Events.record(this, if (cancelPending) "User stopped all jobs" else "Controller stopped")
    }
    private fun startNext() {
        if (!AutomationControl.running(this)) { stopAll(); return }
        if (active != null || queue.isEmpty()) return
        val p = queue.minByOrNull { profile ->
            val account=AccountState(this,profile)
            account.pending(System.currentTimeMillis()).minOfOrNull {
                account.event(it.optString("event"))?.optLong("end")?:Long.MAX_VALUE
            }?:Long.MAX_VALUE
        } ?: return
        queue.remove(p)
        val configured=Profiles.all(this)
        if (ScheduledJobs.recover(this, true).none { it.id == p.id }) { main.post { startNext() }; return }
        if(!GameAccounts.routable(this,p,configured.filter { it.packageName==p.packageName })) {
            Events.record(this,"${p.title}: ambiguous or changed package assignment")
            main.post { startNext() }
            return
        }
        val account=AccountState(this,p)
        if(account.held || account.maintenance(System.currentTimeMillis())) { startNext(); return }
        obligations.clear()
        val focused=Pursuit.active(account)
        if(!focused) account.pending(System.currentTimeMillis()).forEach { obligations[account.proofKey(it,System.currentTimeMillis())]=it }
        operationStarted=focused || obligations.isNotEmpty()
        if (!operationStarted && activeGoals(this,p).isEmpty()) {
            if(ScheduledJobs.eventOnly(this,p)) ScheduledJobs.cancel(this,p.id)
            Events.record(this,"No authorized objectives for ${p.title}")
            startNext()
            return
        }
        world=runCatching { WorldEvidence(account) }.getOrElse {
            Events.record(this,"Stored interface model unavailable. Input held for review.")
            ScheduledJobs.finished(this,p,false)
            main.post { startNext() }
            return
        }
        dispatchFrame=null
        semantic=SemanticSession(account,world)
        pursuit=if(focused) runCatching { PursuitSession(account,requireNotNull(world),planning) }.getOrElse {
            Events.record(this,"Strategy unavailable. Review target conditions.")
            closePursuit()
            main.post { startNext() }
            return
        } else null
        if (FailureRecoveryLab.held(this,p.id)) {
            Events.record(this,"${p.title}: review hold, game launch skipped until user clears failed procedure")
            startNext()
            return
        }
        if (getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true) {
            Events.record(this, "${p.title}: device locked; cannot interact")
            startNext()
            return
        }
        if (p.packageName.isBlank()) {
            Events.record(this, "${p.title}: no Android package configured")
            startNext()
            return
        }
        val launch = packageManager.getLaunchIntentForPackage(p.packageName)
        if (launch == null) {
            Events.record(this, "${p.title}: package unavailable or not launchable")
            startNext()
            return
        }
        if (GameCodexBridge.accountFor(p.id) != null) {
            val sync = GameCodexBridge.refresh(this, p.id)
            Events.record(this, "${p.title}: codex " + sync.state.name + " (" +
                sync.ownedCount + " character entries)")
        }
        GameAccounts.foregroundChanged()
        active = p
        sessionScope = ScheduledJobs.identity(this, p)
        playing=true
        SessionStatus.set(this,p.id,p.title,SessionStatus.Stage.RUNNING,
            "Launching and reading game")
        sessionStartedAt = System.currentTimeMillis()
        sessionAccount = GameAccounts.current(this, p).playerId ?: "local-unverified:${p.id}"
        val trackingGoals = if(focused) emptyList() else activeGoals(this,p).filter { it.enabled }
        sessionObjectiveSignature = trackingGoals.joinToString("|") { "${it.id}:${it.targetRuns}" }
        val ledger = GoalLedger(this)
        startGoalCounts = trackingGoals.associate { it.id to ledger.read(p.id,it).verifiedRuns }
        sessionTargetGoals = trackingGoals.count { goal ->
            ledger.read(p.id,goal).verifiedRuns < goal.targetRuns
        }
        actionCount = 0
        exploredScenes.clear()
        lastAction = null
        lastBefore = null
        lastFrameTime = 0
        lastGestureAt=0L
        isDispatching = false
        wrongAppChecks = 0
        foregroundConfirmed = false
        launchStartedAt = System.currentTimeMillis()
        missingFramesSince = 0L
        noCandidatesSince = 0L
        brain.resetSession()
        GoalLedger(this).reopenForNextSession(p.id)
        expiry = if (p.maxMinutes == 0) Long.MAX_VALUE
            else System.currentTimeMillis() + p.maxMinutes.toLong() * 60_000L
        generation++
        val id = generation
        try {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            check(ScheduledJobs.started(this, p)) { "Unable to persist attempt" }
            startActivity(launch)
            acquireWakeLock(if (p.maxMinutes == 0) 3_600_000L
                else p.maxMinutes.toLong() * 60_000L + 10_000L)
            Events.record(this, "Launching ${p.title}")
            main.postDelayed({ if (generation == id) {
                if (p.adaptive || operationStarted) adapt(p, id) else scripted(p, 0, id)
            } }, 5_000)
        } catch (error: Exception) {
            Events.record(this, "${p.title}: Android blocked app launch: ${error.javaClass.simpleName}")
            finish(id)
        }
    }
    private fun finish(id: Int) {
        if (id != generation) return
        active?.let { game ->
            Events.record(this, "Session ended ${game.title}. VERIFIED goals only: ${brain.summary(game)}")
            val hasObjectives = activeGoals(this,game).isNotEmpty() || operationStarted
            val context=AccountState(this,game)
            val now=System.currentTimeMillis()
            val done=pursuit?.confirmed ?: (hasObjectives && brain.complete(game) && context.pending(now).isEmpty() &&
                obligations.all { (key,op) -> context.store.contains(key) && context.resolved(op,now) })
            val completed=sameInstallation(game) && GameAccounts.ready(this,game) && !context.held && done
            ScheduledJobs.finished(this, game, completed)
            SessionStatus.set(this,game.id,game.title,
                if (completed)
                    SessionStatus.Stage.VERIFIED else SessionStatus.Stage.BLOCKED,
                if (completed) "Objectives confirmed" else "Unfinished goals remain")
            val tracked = activeGoals(this,game).filter { it.enabled }
            val newlyCompleted = tracked.count { goal ->
                val start = startGoalCounts[goal.id] ?: 0
                val now = GoalLedger(this).read(game.id,goal).verifiedRuns
                now >= goal.targetRuns && start < goal.targetRuns
            }
            if (sameInstallation(game) && GameAccounts.ready(this,game) && !context.held && sessionTargetGoals > 0 && sessionObjectiveSignature.isNotBlank()) {
                val result = StrategyExperiment.Run(
                    game.id, sessionAccount, if (game.adaptive) "adaptive" else "scripted",
                    sessionObjectiveSignature, sessionStartedAt,
                    System.currentTimeMillis(), newlyCompleted, sessionTargetGoals, actionCount)
                StrategyExperiment.record(this, result)
            }
        }
        closePursuit()
        active = null
        playing=false
        lastAction = null
        lastBefore = null
        releaseWakeLock()
        generation++
        main.post { startNext() }
    }
    private fun acquireWakeLock(maxDuration: Long) {
        releaseWakeLock()
        try {
            val manager = getSystemService(PowerManager::class.java)
            wakeLock = manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AsterionPilot:game-session")
                .apply { setReferenceCounted(false); acquire(maxDuration.coerceIn(1000L, 7_300_000L)) }
        } catch (error: Exception) {
            Events.record(this, "CPU wakelock unavailable: ${error.javaClass.simpleName}")
        }
    }
    private fun releaseWakeLock() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        wakeLock = null
    }
    private fun sameInstallation(p: GameProfile): Boolean =
        ScheduledJobs.identity(this, p) == sessionScope &&
            GameAccounts.routable(this,p)

    private fun currentPackageMatches(p: GameProfile): Boolean {
        if (!sameInstallation(p)) return false
        val node = rootInActiveWindow
        if (node == null) return lastWindowPackage == p.packageName && foregroundSince>=launchStartedAt
        return try { node.packageName?.toString() == p.packageName } finally { node.recycle() }
    }
    private fun identify(p: GameProfile,frame: LiveFrame,id: Int,retry: () -> Unit): Boolean {
        return when(GameAccounts.observe(this,p,frame)) {
            GameAccounts.Gate.READY -> {
                sessionAccount=GameAccounts.current(this,p).playerId ?: sessionAccount
                true
            }
            GameAccounts.Gate.MISMATCH -> {
                finish(id)
                false
            }
            GameAccounts.Gate.WAIT -> {
                // Yield an unverified installation to the rest of the queue.
                // No attempt to submit credentials or switch the game account.
                if (frame.time-launchStartedAt>=30_000L) {
                    Events.record(this,"${p.title} · waiting for visible player ID. Open this player's profile and retry.")
                    finish(id)
                } else main.postDelayed({ if (id==generation) retry() },900)
                false
            }
        }
    }

    private fun adapt(p: GameProfile, id: Int) {
        if (id != generation) return
        if (System.currentTimeMillis() >= expiry) {
            brain.unresolved(p, "Session limit; no verified completion")
            finish(id)
            return
        }
        if (p.maxMinutes == 0 && wakeLock?.isHeld != true) acquireWakeLock(3_600_000L)
        if (isDispatching) { main.postDelayed({ adapt(p, id) }, 400); return }
        if (!currentPackageMatches(p)) {
            wrongAppChecks++
            if ((!foregroundConfirmed && System.currentTimeMillis() - launchStartedAt < 90_000L) ||
                wrongAppChecks <= 3) {
                main.postDelayed({ adapt(p, id) }, 1500)
                return
            }
            Events.record(this, "${p.title}: foreground app mismatch; no input dispatched")
            brain.unresolved(p, "Wrong foreground app")
            finish(id); return
        }
        wrongAppChecks = 0
        foregroundConfirmed = true
        val live = VisionBus.latest
        val visual = if (live != null && live.time>=maxOf(foregroundSince,launchStartedAt) &&
            System.currentTimeMillis() - live.time in 0..2500) live
            else null
        val frame=LiveUnderstanding.fuse(visual,UiTreePerception.snapshot(rootInActiveWindow,resources.displayMetrics,p.packageName))
        if (frame?.conflictingCount == true) GameAccounts.observe(this, p, frame)
        if (frame == null || frame.transitioning || frame.conflictingCount || System.currentTimeMillis() - frame.time !in 0..3_000) {
            if (missingFramesSince == 0L) {
                missingFramesSince = System.currentTimeMillis()
                Events.record(this, if (frame?.conflictingCount == true)
                    "${p.title} · conflicting numeric observations, waiting for agreement"
                    else "${p.title} · waiting for a fresh view of the game")
            }
            if (System.currentTimeMillis() - missingFramesSince >= 30_000) {
                brain.unresolved(p, "Live perception unavailable for 30 seconds")
                finish(id)
            } else main.postDelayed({ adapt(p, id) }, 1500)
            return
        }
        if (!AutomationControl.running(this)) { stopAll(cancelPending = !AutomationControl.enabled(this)); return }
        missingFramesSince = 0L
        if (frame.time <= maxOf(lastFrameTime,lastGestureAt)) { main.postDelayed({ adapt(p, id) }, 500); return }
        lastFrameTime = frame.time
        if (!identify(p,frame,id) { adapt(p,id) }) return
        val account = AccountState(this, p)
        if (account.held || account.maintenance(frame.time)) { finish(id); return }
        dispatchFrame=frame
        world?.observe(frame)
        val previous = lastAction
        val before = lastBefore
        if (previous != null && before != null) brain.learn(p, previous, before, frame)
        lastAction = null
        lastBefore = null
        if (brain.confirmPending(p, frame)) {
            main.postDelayed({ adapt(p, id) }, 750)
            return
        }
        bulletins.observe(account,frame)
        if(account.maintenance(frame.time) || account.held) { finish(id); return }
        val pending=account.pending(frame.time)
        val activeOperation=semantic?.inProgress
        val focus=pursuit
        val objective=when {
            activeOperation!=null -> pending.singleOrNull { it.toString()==activeOperation.toString() }
                ?:run { finish(id); return }
            focus==null -> pending.firstOrNull()
            else -> {
                val decision=try { focus.select(frame.time,pending) } catch(e:Exception) {
                    Events.record(this,"Planning failed · "+(e.cause?.message?:e.message?:e.javaClass.simpleName))
                    finish(id); return
                }
                when(decision) {
                    is PursuitSession.Decision.Stop -> {
                        Events.record(this,p.title+" · "+decision.reason)
                        decision.retryAt?.let { due ->
                            runCatching { PursuitWake.arm(account,due) }.onFailure { Events.record(this,"Android deferred the retry alarm") }
                        }
                        finish(id); return
                    }
                    is PursuitSession.Decision.Wait -> {
                        val inspect=if(p.gameId !in setOf(22,26) && !GameKnowledge.screenUnsafe(frame) &&
                            frame.textValues().none(AccountState::unsafe)) world?.inspect(frame,decision.seek) else null
                        if(inspect==null) main.postDelayed({ adapt(p,id) },550)
                        else {
                            isDispatching=true
                            dispatch(GameAction.Tap(inspect.x,inspect.y)) { worked ->
                                if(id!=generation) return@dispatch
                                isDispatching=false
                                if(worked) world?.issued(inspect.label,lastGestureAt,inspection=true)
                                main.postDelayed({ adapt(p,id) },800)
                            }
                        }
                        return
                    }
                    is PursuitSession.Decision.Use -> decision.op
                }
            }
        }
        if(semantic?.canYield==true && objective?.optString("mode")!="EVENTS" &&
            queue.any { other -> AccountState(this,other).pending(frame.time).any { it.optString("mode")=="EVENTS" } } &&
            (objective?.optString("mode")=="FARM" || (objective==null && activeGoals(this,p).all {
                it.type==GoalType.FARMING || GoalLedger(this).read(p.id,it).status==GoalStatus.VERIFIED
            }))) {
            Events.record(this,"${p.title}: farming deferred for a live event window")
            queue.addLast(p)
            finish(id)
            return
        }
        if(objective!=null) {
            obligations[account.proofKey(objective,frame.time)]=objective
            operationStarted=true
            val previousCommit=semantic?.inProgress!=null
            val action=semantic?.next(frame,objective) { focus?.permits(objective,frame.time)?:true }
            if(focus!=null && previousCommit && semantic?.canYield==true) focus.invalidate()
            if(action==null) {
                if(noCandidatesSince==0L) noCandidatesSince=frame.time
                if(frame.time-noCandidatesSince>90000L) {
                    val reason="Unresolved live preconditions: "+objective.getString("id")
                    Events.record(this,reason)
                    FailureRecoveryLab.failure(this,p.id,reason,digest(frame.sceneKey()))
                    finish(id)
                } else main.postDelayed({ adapt(p,id) },500)
                return
            }
            if(!account.available(objective,System.currentTimeMillis())) { finish(id); return }
            noCandidatesSince=0L
            isDispatching=true
            actionCount++
            SessionStatus.set(this,p.id,p.title,SessionStatus.Stage.RUNNING,objective.getString("id"))
            dispatch(action) { accepted ->
                if(id==generation) {
                    isDispatching=false
                    if(accepted) {
                        val label=account.read("lastAction").optJSONObject("step")?.optString("action")
                        if(label!=null) world?.issued(label,lastGestureAt)
                        main.postDelayed({ adapt(p,id) },550)
                    } else finish(id)
                }
            }
            return
        }
        if (brain.complete(p)) { finish(id); return }
        val choice = brain.choose(p, frame)
        if (choice == null) {
            if (noCandidatesSince == 0L) noCandidatesSince = System.currentTimeMillis()
            val now = System.currentTimeMillis()
            val scene = frame.sceneKey()
            val canInspect = p.adaptive && p.gameId != 22 && p.gameId != 26 &&
                now - noCandidatesSince > 25_000L &&
                now - launchStartedAt > 35_000L &&
                !GameKnowledge.screenUnsafe(frame) &&
                !ShoujoKaisenResources.needsStructuredResourceDecision(p.gameId,frame.textValues())
            if (canInspect) {
                val attempted = exploredScenes.filter { it.startsWith("$scene:") }
                    .map { it.substringAfterLast(':') }.toSet()
                val hints = frame.texts.filter { !it.disputed && !it.bounds.isEmpty && frame.width > 0 && frame.height > 0 }
                    .map { seen ->
                        SafeExploration.Hint(seen.label,
                            seen.bounds.centerX().toFloat() / frame.width,
                            seen.bounds.centerY().toFloat() / frame.height)
                    }
                val desired=activeGoals(this,p).flatMap { GameKnowledge.candidates(p,it) }.map(SceneFacts::normalize).toSet()
                val inspect = world?.inspect(frame,desired) ?: SafeExploration.select(hints, attempted)
                if (inspect != null) {
                    exploredScenes.add("$scene:${GameKnowledge.normalize(inspect.label)}")
                    isDispatching = true
                    dispatch(GameAction.Tap(inspect.x,inspect.y)) { worked ->
                        isDispatching = false
                        if (id != generation) return@dispatch
                        if(worked) world?.issued(inspect.label,lastGestureAt,inspection=true)
                        EpisodeJournal(this).use { it.record(p.id, "exploration",
                            if(worked) "READ_ONLY_INSPECTION" else "INSPECTION_FAILED",
                            frame, inspect.label,
                            "Read-only inspection. No completion assumed.") }
                        main.postDelayed({ adapt(p,id) }, 1200)
                    }
                    return
                }
            }
            val startupGrace = System.currentTimeMillis() - launchStartedAt < 120_000L
            if (!startupGrace && System.currentTimeMillis() - noCandidatesSince >= 45_000L) {
                brain.unresolved(p, "No relevant or safe action found after startup grace")
                finish(id)
            } else main.postDelayed({ adapt(p, id) }, 1_000)
            return
        }
        noCandidatesSince = 0L
        lastAction = choice
        lastBefore = frame
        actionCount++
        isDispatching = true
        dispatch(choice.action) { worked ->
            isDispatching = false
            if (id != generation) return@dispatch
            if (!worked) {
                Events.record(this, "${p.title}: gesture dispatch failed")
                brain.unresolved(p, "Gesture dispatch failed")
                finish(id)
            } else {
                world?.issued(choice.label,lastGestureAt)
                brain.actionSent(p, choice)
                main.postDelayed({ adapt(p, id) }, 1_200)
            }
        }
    }
    private fun scripted(p: GameProfile, index: Int, id: Int) {
        if (id != generation) return
        if (System.currentTimeMillis() >= expiry || index >= p.actions.size) {
            // Script execution is not evidence of completion.
            Events.record(this, "${p.title}: scripted steps ended without goal verification")
            finish(id)
            return
        }
        if(!AutomationControl.running(this) || !currentPackageMatches(p) || AccountState(this,p).held ||
            getSystemService(KeyguardManager::class.java)?.isKeyguardLocked!=false) { finish(id); return }
        val step = p.actions[index]
        if(step !is GameAction.Wait) {
            val observation=LiveUnderstanding.fuse(VisionBus.latest?.takeIf {
                it.time>=foregroundSince && System.currentTimeMillis()-it.time in 0..2000
            },UiTreePerception.snapshot(rootInActiveWindow,resources.displayMetrics,p.packageName))
            if(observation!=null && observation.time<=lastGestureAt) {
                main.postDelayed({ scripted(p,index,id) },300)
                return
            }
            dispatchFrame=observation
            if(observation!=null) lastFrameTime=observation.time
            if (observation != null && !identify(p,observation,id) { scripted(p,index,id) }) return
            if(AccountState(this,p).held || observation==null || observation.conflictingCount || observation.texts.any { it.disputed } || TacticalInput.protectedScene(p.gameId,observation) || observation.texts.isEmpty() || observation.textValues().any(AccountState::unsafe) ||
                ShoujoKaisenResources.needsStructuredResourceDecision(p.gameId,observation.textValues())) { finish(id); return }
        }
        if (step is GameAction.Wait) {
            main.postDelayed({ scripted(p, index + 1, id) }, step.milliseconds.coerceIn(0, 600000))
        } else if (step is GameAction.ClickText) {
            if (!AccountState.unsafe(step.text) && clickText(rootInActiveWindow, step.text)) {
                lastGestureAt=System.currentTimeMillis()
                main.postDelayed({ scripted(p,index+1,id) },350)
            }
            else { Events.record(this, "${p.title}: text missing: ${step.text}"); finish(id) }
        } else dispatch(step) { worked ->
            if (id == generation) {
                if (worked) main.post { scripted(p, index + 1, id) }
                else finish(id)
            }
        }
    }
    private fun clickText(node: AccessibilityNodeInfo?, text: String): Boolean {
        if (node == null) return false
        try {
            val p=active?:return false
            if(node.packageName?.toString()!=p.packageName) return false
            val matches=node.findAccessibilityNodeInfosByText(text)
            try {
                val match=matches.singleOrNull { it.isVisibleToUser && it.isEnabled && !it.isPassword &&
                    (it.text?.toString()?.equals(text,true)==true || it.contentDescription?.toString()?.equals(text,true)==true)
                }?:return false
                var candidate:AccessibilityNodeInfo?=match
                while(candidate!=null) {
                    if(candidate.packageName?.toString()!=p.packageName || !candidate.isEnabled) return false
                    if(candidate.isClickable) return candidate.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    candidate=candidate.parent
                }
            } finally { matches.forEach { it.recycle() } }
            return false
        } finally { node.recycle() }
    }
    private fun dispatch(action: GameAction, done: (Boolean) -> Unit) {
        val input = LiveInput.from(action)
        if (input == null) done(false) else dispatch(input, done)
    }
    private fun dispatch(action: LiveInput, done: (Boolean) -> Unit) {
        val target=active
        if(target==null || !GameAccounts.ready(this,target) || AccountState(this,target).held || !AutomationControl.running(this) || !currentPackageMatches(target) ||
            getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false ||
            (lastFrameTime>0 && lastFrameTime<foregroundSince) ||
            (target.adaptive && System.currentTimeMillis()-lastFrameTime !in 0..3000)) {
            done(false); return
        }
        val observed=dispatchFrame
        if(observed!=null) {
            val points=if(action is LiveInput.Gesture) action.contacts.flatMap { listOf(it.from,it.to) } else listOf(action.start)
            if(observed.time!=lastFrameTime || !points.all { observed.clearAt(it.x,it.y) }) { done(false); return }
        }
        val dispatchGeneration = generation
        if (action is LiveInput.Accessible) {
            val accepted = try { performInput(target, action) } catch (_: RuntimeException) { false }
            if (dispatchGeneration == generation) {
                if (accepted) lastGestureAt = System.currentTimeMillis()
                done(accepted)
            }
            return
        }
        val gesture = action as LiveInput.Gesture
        if (!gesture.fits(GestureDescription.getMaxStrokeCount(), GestureDescription.getMaxGestureDuration())) {
            done(false); return
        }
        val metrics = resources.displayMetrics
        val builder = GestureDescription.Builder()
        for (finger in gesture.contacts) {
            val path = Path().apply {
                moveTo(finger.from.x * metrics.widthPixels, finger.from.y * metrics.heightPixels)
                lineTo(finger.to.x * metrics.widthPixels, finger.to.y * metrics.heightPixels)
            }
            builder.addStroke(GestureDescription.StrokeDescription(path, finger.delay, finger.duration))
        }
        val accepted = try { dispatchGesture(builder.build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if(dispatchGeneration!=generation) return
                    lastGestureAt=System.currentTimeMillis()
                    done(true)
                }
                override fun onCancelled(gestureDescription: GestureDescription?) { if(dispatchGeneration==generation) done(false) }
            }, main) } catch (_: RuntimeException) { false }
        if (!accepted) done(false)
    }
}
