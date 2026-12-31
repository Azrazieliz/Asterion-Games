package com.gamepilot

import android.graphics.Rect
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt

internal object TacticalInput {
    private val arena=Regex("(?i)^(arena|pvp|闘技場|競技場)$")
    private val afk=Regex("(?i)^(afk rewards?|idle rewards?|放置報酬)$")
    private val draw=Regex("(?i)(gacha|summon|draw|ガチャ|召喚|抽選)")
    private val ownRank=Regex("""^(?:my rank|your rank|current rank)[:： ]+#?([0-9]+)$""")
    private val elapsed=Regex("""^(?:afk time|elapsed time|idle time)[:： ]+([0-9]{1,3}):([0-5][0-9])(?::[0-5][0-9])?$""")
    private val zero=Regex("""^(?:free once|free draw|無料1回) [(]?(?:cost[: ]+)?0[)]?$""")
    fun protectedScene(game:Int,frame:LiveFrame):Boolean {
        if(game !in setOf(22,26)) return false
        return frame.textValues().any { arena.matches(it) || afk.matches(it) || draw.containsMatchIn(it) }
    }
    fun allowed(game:Int,frame:LiveFrame,label:String,box:Rect):Boolean {
        if(!protectedScene(game,frame)) return true
        val words=frame.textValues()
        if(words.any { draw.containsMatchIn(it) }) return zero.matches(label) &&
            AttackOnTimePolicy.draw(true,0)==AttackOnTimePolicy.Decision.FREE_DRAW
        if(game!=26) return false
        if(words.any { arena.matches(it) }) {
            val rank=words.mapNotNull { ownRank.matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() }.distinct().singleOrNull()
            val ranks=frame.texts.filter { !it.disputed && GameKnowledge.normalize(it.label).matches(Regex("""^(?:rank )?#?[0-9]{1,5}(?:st|nd|rd|th)?$""")) }
            val row=ranks.filter { it.bounds.centerX()<box.left && it.bounds.centerY() in box.top..box.bottom }.singleOrNull()
            val fourth=row!=null && GameKnowledge.normalize(row.label) in setOf("4","4th","#4","rank 4","rank #4")
            return label=="challenge" && AttackOnTimePolicy.pvp(rank,fourth)==AttackOnTimePolicy.Decision.CHALLENGE_CURRENT_FOURTH
        }
        val minutes=words.mapNotNull { word ->
            elapsed.matchEntire(word)?.let { it.groupValues[1].toLong()*60+it.groupValues[2].toLong() }
        }.distinct().singleOrNull()
        return label in setOf("double rewards","watch ad to double") &&
            AttackOnTimePolicy.afk(minutes,words.any { it.contains("already doubled") })==AttackOnTimePolicy.Decision.WATCH_DOUBLE_AD
    }
    fun resolve(frame:LiveFrame,old:LiveFrame,step:JSONObject,game:Int):LiveInput? {
        val label=GameKnowledge.normalize(step.getString("action"))
        val flow=step.optString("control","TAP")
        fun locate(f:LiveFrame,text:String):Rect?=f.texts.filter { !it.disputed && GameKnowledge.normalize(it.label)==text &&
            !it.bounds.isEmpty && it.role!=ElementRole.DISABLED &&
            f.clearAt(it.bounds.exactCenterX()/f.width,it.bounds.exactCenterY()/f.height) && allowed(game,f,text,it.bounds) }.singleOrNull()?.bounds
        val current=locate(frame,label)?:return null
        val previous=locate(old,label)?:return null
        if(frame.width!=old.width || frame.height!=old.height) return null
        val dx=current.centerX()-previous.centerX()
        val dy=current.centerY()-previous.centerY()
        if(abs(dx)>current.width()/3 || abs(dy)>current.height()/3 || Movement.latest?.moving(current,frame)==true) return null
        val x=current.exactCenterX()/frame.width
        val y=current.exactCenterY()/frame.height
        if (x < 0f || x >= 1f || y < 0f || y >= 1f || !x.isFinite() || !y.isFinite()) return null
        val origin = LiveInput.Point(x,y)
        val duration=step.optLong("durationMs",80L)
        if(protectedScene(game,frame) && flow!="TAP") return null
        if (duration !in 1..10000) return null
        fun touch(ms: Long) = LiveInput.Gesture(listOf(LiveInput.Contact(origin, origin, ms)))
        return when(flow) {
            "TAP" -> touch(80)
            "HOLD" -> touch(duration)
            "BACK", "SCROLL_FORWARD", "SCROLL_BACKWARD", "TEXT" -> {
                val value = if (flow == "TEXT") step.optString("value") else ""
                if (flow == "TEXT" && (!LiveInput.safeText(value) || AccountState.unsafe(value))) return null
                LiveInput.Accessible(origin, LiveInput.Operation.valueOf(flow), label, value)
            }
            "CHORD" -> {
                val contacts = mutableListOf(LiveInput.Contact(origin, origin, duration))
                val occupied = mutableListOf(current)
                for (finger in step.rows("contacts")) {
                    val other = GameKnowledge.normalize(finger.getString("label"))
                    if (AccountState.unsafe(other)) return null
                    val here = locate(frame, other) ?: return null
                    val prior = locate(old, other) ?: return null
                    if (!prior.contains(here.centerX(), here.centerY()) ||
                        occupied.any { Rect.intersects(it, here) } || Movement.latest?.moving(here, frame) == true) return null
                    val xx = here.exactCenterX() / frame.width
                    val yy = here.exactCenterY() / frame.height
                    if (xx < 0 || xx >= 1 || yy < 0 || yy >= 1) return null
                    val point = LiveInput.Point(xx, yy)
                    val delay = finger.optLong("delayMs", 0)
                    val hold = finger.optLong("durationMs", duration)
                    if (delay !in 0 until duration || hold !in 1..10000) return null
                    contacts.add(LiveInput.Contact(point, point, hold, delay))
                    occupied.add(here)
                }
                if (contacts.size < 2) return null
                LiveInput.Gesture(contacts)
            }
            "TURN" -> {
                val turn=GameKnowledge.normalize(step.getString("turnLabel"))
                if(turn !in frame.textValues() || turn !in old.textValues()) return null
                val balance=LiveUnderstanding.quantities(frame)
                if(step.rows("costs").any { resource ->
                    val n=balance[GameKnowledge.normalize(resource.getString("label"))]?:return null
                    n<resource.getLong("minimum")
                }) return null
                touch(80)
            }
            "DRAG","TRACK" -> {
                val target=GameKnowledge.normalize(step.getString("target"))
                val to=locate(frame,target)?:return null
                val prior=locate(old,target)?:return null
                val interval=frame.time-old.time
                val latency=System.currentTimeMillis()-frame.time+duration
                if(interval<=0 || latency<0) return null
                val horizon=if(flow=="TRACK") latency.toFloat()/interval else 0f
                if(horizon>1f) return null
                val px=to.exactCenterX()+(to.centerX()-prior.centerX())*horizon
                val py=to.exactCenterY()+(to.centerY()-prior.centerY())*horizon
                if(!to.contains(px.roundToInt(),py.roundToInt()) || px !in 0f..frame.width.toFloat() ||
                    py !in 0f..frame.height.toFloat()) return null
                if (px >= frame.width || py >= frame.height) return null
                LiveInput.Gesture(listOf(LiveInput.Contact(origin,
                    LiveInput.Point(px/frame.width, py/frame.height),duration)))
            }
            else -> null
        }
    }
}
