package com.gamepilot

import android.content.Context
import android.graphics.Rect
import android.media.Image
import android.view.accessibility.AccessibilityEvent
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Lightweight stream independent of the slower multilingual OCR queue. */
internal object Movement {
    private const val cols=48
    private const val rows=27
    data class Field(val time:Long,val from:Long,val changes:IntArray,val width:Int,val height:Int) {
        fun moving(bounds:Rect,frame:LiveFrame):Boolean {
            if(from<frame.time || time-from>500 || width.toLong()*frame.height/frame.width !in (height-3L)..(height+3L)) return false
            val l=(bounds.left*cols/frame.width).coerceIn(0,cols-1)
            val r=(bounds.right*cols/frame.width).coerceIn(l,cols-1)
            val t=(bounds.top*rows/frame.height).coerceIn(0,rows-1)
            val b=(bounds.bottom*rows/frame.height).coerceIn(t,rows-1)
            var moving=0
            for(y in t..b) for(x in l..r) if(changes[y*cols+x]>32) moving++
            return moving*3>=(b-t+1)*(r-l+1)
        }
    }
    private var last:IntArray?=null
    private var priorTime=0L
    @Volatile var latest:Field?=null; private set
    @Synchronized fun reset() {
        last=null
        priorTime=0L
        latest=null
    }
    @Synchronized fun observe(image:Image,time:Long,version:Long) {
        if (version != VisionBus.generation) return
        if(time-priorTime<65) return
        val plane=image.planes.firstOrNull()?:return
        if(plane.pixelStride!=4) return
        val data=plane.buffer.duplicate()
        val samples=IntArray(cols*rows)
        for(i in samples.indices) {
            val x=(2*(i%cols)+1)*image.width/(2*cols)
            val y=(2*(i/cols)+1)*image.height/(2*rows)
            val p=data.position()+y*plane.rowStride+x*4
            if(p+2>=data.limit()) return
            samples[i]=((data.get(p).toInt() and 255)+2*(data.get(p+1).toInt() and 255)+(data.get(p+2).toInt() and 255))/4
        }
        last?.let { old -> latest=Field(time,priorTime,IntArray(samples.size){ abs(samples[it]-old[it]) },image.width,image.height) }
        priorTime=time
        last=samples
    }
}

internal object LiveUnderstanding {
    fun reconcile(frame: LiveFrame): LiveFrame {
        val readings = frame.texts.map { text ->
            val box = text.bounds
            SpatialEvidence.Observation(text.label, SpatialEvidence.Box(box.left,box.top,box.right,box.bottom))
        }
        val fused = SpatialEvidence.fuse(frame.width, frame.height, readings)
        val indexed=frame.texts.indices.groupBy { readings[it].key }
        val lines = fused.lines.map {
            val b = it.box
            val same=indexed[it.key].orEmpty().filter { i -> readings[i].box.overlap(b)>=.60 }.map(frame.texts::get)
            val role=if(same.any { t -> t.role==ElementRole.DISABLED }) ElementRole.DISABLED else
                same.firstOrNull { t -> t.role!=ElementRole.UNKNOWN }?.role?:ElementRole.UNKNOWN
            SeenText(it.label,Rect(b.x0,b.y0,b.x1,b.y1),b in fused.ambiguous || same.any { t-> t.disputed },role)
        }
        return frame.copy(texts = lines, conflictingCount = frame.conflictingCount || fused.conflictingCount)
    }

    fun fuse(visual:LiveFrame?,tree:LiveFrame?):LiveFrame? {
        if(visual==null) return tree?.let(::reconcile)
        if(tree==null) return visual
        if(tree.width<=0 || tree.height<=0) return null
        val sx=visual.width.toFloat()/tree.width
        val sy=visual.height.toFloat()/tree.height
        if(abs(sx-sy)>0.03f) return null
        if(abs(visual.time-tree.time)>1200) return reconcile(tree)
        val combined=visual.texts.toMutableList()
        tree.texts.forEach { node ->
            val rect=node.bounds.let { Rect((it.left*sx).toInt(),(it.top*sy).toInt(),(it.right*sx).toInt(),(it.bottom*sy).toInt()) }
            combined.add(node.copy(bounds=rect))
        }
        return reconcile(visual.copy(texts=combined))
    }

    private val balance=Regex("""^([^0-9:：]{1,28})[:： ]+([0-9][0-9,]*)(?:/([0-9,]+))?$""")
    fun quantities(frame:LiveFrame):Map<String,Long> = frame.textValues().mapNotNull { label ->
        val m=balance.matchEntire(label)?:return@mapNotNull null
        val name=m.groupValues[1].trim()
        if(name.isEmpty() || name.contains("id") || name.contains("コード")) return@mapNotNull null
        val n=m.groupValues[2].replace(",","").toLongOrNull()?:return@mapNotNull null
        name to n
    }.groupBy({it.first},{it.second}).mapNotNull { (k,v) -> v.distinct().singleOrNull()?.let { k to it } }.toMap()
}

internal class Demonstrations(private val c:Context) {
    private var before:LiveFrame?=null
    private var icon:JSONObject?=null
    private var press:Pair<String,String>?=null
    private var source=""
    private var next:String?=null
    private var firstAt=0L
    fun observe(event:AccessibilityEvent) {
        if(event.eventType!=AccessibilityEvent.TYPE_VIEW_CLICKED) return
        val p=Profiles.all(c).singleOrNull { it.packageName==event.packageName?.toString() && GameAccounts.ready(c,it) }?:return
        val account=AccountState(c,p)
        if(account.held || account.store.getLong("demonstrate",0)<System.currentTimeMillis() || event.isPassword) return
        val frame=VisionBus.latest?:return
        if(frame.conflictingCount || System.currentTimeMillis()-frame.time !in 0..1800 || frame.textValues().any(AccountState::unsafe)) return
        val candidates=(event.text.map { it.toString() }+listOfNotNull(event.contentDescription?.toString()))
            .map(GameKnowledge::normalize).filter { it.isNotBlank() && it in frame.textValues() }.distinct()
        val label=candidates.singleOrNull()?:return
        val anchor=frame.textValues().firstOrNull { it!=label && it.length in 2..60 && !it.any(Char::isDigit) }?:return
        val target=frame.texts.singleOrNull { !it.disputed && GameKnowledge.normalize(it.label)==label }?:return
        icon=IconMemory.teach(frame,target.bounds)
        before=frame; press=anchor to label; source=account.scope; next=null
    }
    fun after(game:GameProfile,frame:LiveFrame) {
        val old=before?:return
        val (anchor,action)=press?:return
        if(AccountState(c,game).scope!=source || frame.time-old.time>15000) { before=null; return }
        if(frame.time<=old.time || frame.textValues().any(AccountState::unsafe)) return
        val account=AccountState(c,game)
        if(account.store.getLong("demonstrate",0)<frame.time) return
        val novel=frame.textValues().filter { it !in old.textValues() && it.length in 2..60 && !it.any(Char::isDigit) }
        if(next==null || next !in novel) { next=novel.firstOrNull(); firstAt=frame.time; return }
        if(frame.time-firstAt<500) return
        val step=obj("screen" to anchor,"action" to action,"after" to next,"final" to false)
        icon?.let {
            val pin=digest("$anchor/$action/"+it.toString())
            account.save("icon.$pin",obj("screen" to anchor,"action" to action,"descriptor" to it))
            step.put("icon",pin)
        }
        val route=account.read("demonstration")
        val steps=route.optJSONArray("steps")?:JSONArray()
        account.save("demonstration",route.put("steps",steps.put(step)).put("at",frame.time))
        before=null; press=null
    }
}
