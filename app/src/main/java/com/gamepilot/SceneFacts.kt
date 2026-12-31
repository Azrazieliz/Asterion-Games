package com.gamepilot

import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Structural parsing shared between live frames, research tables and
 * acquired game entities. Names are discovered, never looked up by game. */
internal object SceneFacts {
    data class Text(val text:String,val left:Int,val top:Int,val right:Int,val bottom:Int,
                    val role:ElementRole=ElementRole.UNKNOWN,val disputed:Boolean=false) {
        val x=(left+right)/2
        val y=(top+bottom)/2
        val height=bottom-top
    }
    data class Quantity(val name:String,val amount:Long,val limit:Long?,val position:Text,val direct:Boolean)
    data class Timer(val name:String,val seconds:Long)
    data class View(val at:Long,val readings:Map<String,Quantity>,val conflicts:Set<String>,
                    val timers:List<Timer>,val anchors:Set<String>,val controls:Set<String>,
                    val shapes:Set<String>,val meters:Map<String,Int>) {
        fun repeat(old:View?):Map<String,Long> {
            if(old==null || at-old.at !in 180..4200) return emptyMap()
            return readings.filter { (name,q) ->
                val prior=old.readings[name]
                name !in conflicts && name !in old.conflicts && prior!=null && prior.amount==q.amount &&
                    prior.limit==q.limit && q.direct==prior.direct
            }.mapValues { it.value.amount }
        }
        fun deadlines(old:View?):Map<String,Long> {
            if(old==null || at-old.at !in 500..10000) return emptyMap()
            return timers.mapNotNull { timer ->
                val prior=old.timers.singleOrNull { it.name==timer.name }?:return@mapNotNull null
                val elapsed=prior.seconds-timer.seconds
                if(elapsed<=0 || abs(elapsed*1000-(at-old.at))>1000) return@mapNotNull null
                timer.name to at+timer.seconds*1000
            }.toMap()
        }
    }

    private val spaces=Regex("""\s+""")
    private val identity=Regex("""(?ix)(?:\b(?:uid|id|player\s*id|account|password|email|phone|passcode|login)\b|@|プレイヤーid|アカウント|パスワード|玩家编号|密碼|密码|https?://)""")
    private val dynamic=Regex("""[\d]+(?:[,.]\d+)*""")
    private const val N="""(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,18})"""
    private val row=Regex("""^(.{1,72}?)(?:\s*[:=]\s*|\s+)($N)(?:\s*/\s*($N))?$""")
    private val simple=Regex("""^($N)(?:\s*/\s*($N))?$""")
    private val timer=Regex("""^(.{1,72}?)\s*[: ]\s*(\d{1,4}):([0-5]\d):([0-5]\d)$""")
    fun normalize(text:String)=Normalizer.normalize(text,Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        .replace(spaces," ").trim().trimEnd(':').trimEnd()
    fun concept(text:String)=text.length in 1..96 && text.any(Char::isLetter) &&
        !identity.containsMatchIn(text) && !text.any(Char::isISOControl)
    private fun amount(text:String)=text.replace(",","").toLongOrNull()

    fun from(frame:LiveFrame):View=read(frame.time,frame.width,frame.height,frame.texts.map {
        val b=it.bounds
        Text(it.label,b.left,b.top,b.right,b.bottom,it.role,it.disputed)
    },frame.structure)

    fun read(at:Long,width:Int,height:Int,input:List<Text>,layout:VisualStructure?=null):View {
        require(width>0 && height>0)
        val readings=linkedMapOf<String,Quantity>()
        val conflicts=linkedSetOf<String>()
        val timers=mutableListOf<Timer>()
        val anchors=linkedSetOf<String>()
        val controls=linkedSetOf<String>()
        val shapes=linkedSetOf<String>()
        val meters=linkedMapOf<String,Int>()
        val floating=mutableListOf<Pair<Text,MatchResult>>()
        val labels=mutableListOf<Text>()
        fun add(raw:String,number:String,maximum:String,box:Text,direct:Boolean) {
            val name=normalize(raw)
            if(!concept(name)) return
            val n=amount(number)
            val limit=amount(maximum)
            val existing=readings[name]
            if(box.disputed || n==null || (maximum.isNotBlank() && (limit==null || n>limit)) ||
                (existing!=null && (existing.amount!=n || existing.limit!=limit))) {
                conflicts.add(name)
                readings.remove(name)
            } else if(name !in conflicts && (existing==null || direct)) {
                readings[name]=Quantity(name,n,limit,box,direct)
            }
        }
        for(line in input.take(512)) {
            if(line.left<0 || line.top<0 || line.right>width || line.bottom>height || line.height<=0 || line.right<=line.left) continue
            val name=normalize(line.text)
            if(name.isBlank() || identity.containsMatchIn(name)) continue
            val box=line.copy(text=name)
            val clock=timer.matchEntire(name)
            val match=if(clock==null) row.matchEntire(name) else null
            val value=simple.matchEntire(name)
            when {
                clock!=null -> {
                    val (_,title,h,m,s)=clock.groupValues
                    if(!box.disputed && concept(title)) timers.add(Timer(normalize(title),h.toLong()*3600+m.toLong()*60+s.toLong()))
                }
                match!=null -> add(match.groupValues[1],match.groupValues[2],match.groupValues[3],box,true)
                value!=null && !box.disputed -> floating.add(box to value)
                concept(name) && !box.disputed -> {
                    val stable=dynamic.replace(name,"#")
                    if(stable.length<=64) anchors.add(stable)
                    if(line.role!=ElementRole.CONTROL && line.role!=ElementRole.INPUT) labels.add(box)
                    val area=layout?.at(line.x.toDouble()/width,line.y.toDouble()/height)
                    if(line.role==ElementRole.CONTROL || (line.role==ElementRole.UNKNOWN &&
                            area?.kind in setOf(VisualStructure.Kind.CONTROL,VisualStructure.Kind.TILE))) controls.add(stable)
                }
            }
        }
        // Associate detached numbers by a reciprocal spatial match. Never
        // force a pairing at a tie or through a row of other numbers.
        fun score(label:Text,value:Text):Double {
            val unit=max(label.height,value.height).coerceAtLeast(1)
            val gap=value.left-label.right
            val dy=abs(label.y-value.y)
            val dx=abs(label.x-value.x)
            val vertical=value.top-label.bottom
            return when {
                gap>=0 && gap<=min(width/3,10*unit) && dy*2<=unit -> (gap*.4+dy*3)/unit
                vertical>=0 && vertical<=2*unit && dx<=unit -> .5+(vertical+dx*2.0)/unit
                else -> Double.POSITIVE_INFINITY
            }
        }
        fun unique(candidates:List<Text>,measure:(Text)->Double):Text? {
            var best:Text?=null
            var cost=Double.POSITIVE_INFINITY
            var second=Double.POSITIVE_INFINITY
            for(other in candidates) {
                val n=measure(other)
                if(n<cost) { second=cost; cost=n; best=other } else if(n<second) second=n
            }
            return best?.takeIf { cost+.45<second }
        }
        val candidates=floating.map { it.first }
        for((box,m) in floating) {
            val label=unique(labels) { score(it,box) } ?: continue
            if(unique(candidates) { score(label,it) }!=box) continue
            add(label.text,m.groupValues[1],m.groupValues[2],box,false)
        }
        layout?.let { structure ->
            for(group in structure.groups) shapes.add("grid/"+group.columns+"/"+group.rows)
            for(region in structure.regions.take(48)) {
                val shape=region.kind.name+"/"+(region.x*5/structure.width)+"/"+(region.y*7/structure.height)
                shapes.add(shape)
            }
            for(m in structure.meters) {
                val track=Text("",min(m.start.left,m.end.left)*width/structure.width,
                    min(m.start.top,m.end.top)*height/structure.height,max(m.start.right,m.end.right)*width/structure.width,
                    max(m.start.bottom,m.end.bottom)*height/structure.height)
                val label=unique(labels) { score(it,track) }?:continue
                meters[label.text]=(m.fraction*1000).toInt()
            }
        }
        return View(at,readings,conflicts,timers,anchors.take(72).toSet(),controls.take(48).toSet(),shapes,meters)
    }
}
