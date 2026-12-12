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
            val ranks=frame.texts.filter { GameKnowledge.normalize(it.label).matches(Regex("""^(?:rank )?#?[0-9]{1,5}(?:st|nd|rd|th)?$""")) }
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
    fun resolve(frame:LiveFrame,old:LiveFrame,step:JSONObject,game:Int):GameAction? {
        val label=GameKnowledge.normalize(step.getString("action"))
        val flow=step.optString("control","TAP")
        fun locate(f:LiveFrame,text:String):Rect?=f.texts.filter { GameKnowledge.normalize(it.label)==text &&
            !it.bounds.isEmpty && allowed(game,f,text,it.bounds) }.singleOrNull()?.bounds
        val current=locate(frame,label)?:return null
        val previous=locate(old,label)?:return null
        if(frame.width!=old.width || frame.height!=old.height) return null
        val dx=current.centerX()-previous.centerX()
        val dy=current.centerY()-previous.centerY()
        if(abs(dx)>current.width()/3 || abs(dy)>current.height()/3 || Movement.latest?.moving(current,frame)==true) return null
        val x=current.exactCenterX()/frame.width
        val y=current.exactCenterY()/frame.height
        if(x !in 0f..1f || y !in 0f..1f) return null
        val duration=step.optLong("durationMs",80L)
        if(protectedScene(game,frame) && flow!="TAP") return null
        return when(flow) {
            "TAP" -> GameAction.Tap(x,y)
            "HOLD" -> GameAction.Tap(x,y,duration)
            "TURN" -> {
                val turn=GameKnowledge.normalize(step.getString("turnLabel"))
                if(turn !in frame.textValues() || turn !in old.textValues()) return null
                val balance=LiveUnderstanding.quantities(frame)
                if(step.rows("costs").any { resource ->
                    val n=balance[GameKnowledge.normalize(resource.getString("label"))]?:return null
                    n<resource.getLong("minimum")
                }) return null
                GameAction.Tap(x,y)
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
                GameAction.Swipe(x,y,px/frame.width,py/frame.height,duration)
            }
            else -> null
        }
    }
}
