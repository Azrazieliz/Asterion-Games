package com.gamepilot

import org.json.JSONArray
import org.json.JSONObject
import java.util.PriorityQueue
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

/** Account-local topology. A screen is a distribution of persistent anchors,
 * variable counters and layout relations rather than a bitmap or coordinate. */
internal class SceneAtlas {
    data class Description(val anchors:Set<String>,val quantities:Set<String>,val controls:Set<String>,val shapes:Set<String>) {
        companion object {
            fun from(view:SceneFacts.View)=Description(view.anchors,view.readings.keys.toSet(),view.controls,view.shapes)
        }
        fun match(other:Description):Double {
            var weighted=0.0
            var weight=0.0
            fun overlap(a:Set<String>,b:Set<String>,w:Double) {
                if(a.isEmpty() && b.isEmpty()) return
                var count=0
                for(item in a) if(item in b) count++
                weighted+=w*(2.0*count/(a.size+b.size))
                weight+=w
            }
            overlap(anchors,other.anchors,6.0)
            overlap(quantities,other.quantities,2.0)
            overlap(controls,other.controls,2.0)
            overlap(shapes,other.shapes,1.0)
            return if(weight==0.0) 0.0 else weighted/weight
        }
        val present get()=anchors.isNotEmpty() || quantities.isNotEmpty() || shapes.size>=2
    }
    data class Screen(val id:String,val description:Description,val visits:Long,val at:Long)
    data class Transition(val from:String,val action:String,val to:String,val support:Int,
                          val contradictions:Int,val at:Long,val latency:Long,val stale:Boolean=false) {
        /** One-sided Wilson lower bound. Low coverage remains expensive. */
        fun reliability():Double {
            val n=support.toDouble()+contradictions
            val p=support/n
            val z=1.6448536269514722
            val q=z*z/n
            return max(0.0,(p+q/2-z*sqrt((p*(1-p)+q/4)/n))/(1+q))
        }
    }
    data class Path(val transitions:List<Transition>,val loss:Double)
    private val scenes=linkedMapOf<String,Screen>()
    private val edges=linkedMapOf<Triple<String,String,String>,Transition>()
    val screens get()=scenes.values.toList()
    val routes get()=edges.values.toList()
    private var nextId=0L

    fun identify(d:Description):String? {
        if(!d.present) return null
        var best=.0
        var second=.0
        var id:String?=null
        for(screen in scenes.values) {
            val score=screen.description.match(d)
            if(score>best) { second=best; best=score; id=screen.id } else if(score>second) second=score
        }
        val threshold=if(d.anchors.isEmpty() && d.quantities.isEmpty()) .89 else .715
        return id?.takeIf { best>=threshold && (best>=.9999 || best-second>=.06) }
    }
    fun see(d:Description,at:Long):String? {
        if(!d.present) return null
        val id=identify(d) ?: "v"+(++nextId)
        val old=scenes[id]
        if(old==null && scenes.size>=256) {
            val protected=edges.values.filter { !it.stale && it.support>=2 }.flatMap { listOf(it.from,it.to) }.toSet()
            val remove=scenes.values.filterNot { it.id in protected }.minByOrNull { it.at }?.id ?:return null
            scenes.remove(remove)
            edges.entries.removeAll { it.value.from==remove || it.value.to==remove }
        }
        scenes[id]=Screen(id,old?.description?:d,(old?.visits?:0L)+1,at)
        return id
    }

    /** Evidence for another destination penalizes only the same action on the
     * same screen. Two successive contradictory visits quarantine an old route. */
    fun observe(from:String,action:String,to:String,at:Long,latency:Long) {
        require(from in scenes && to in scenes && action.isNotBlank() && latency>=0)
        val key=Triple(from,action,to)
        val prior=edges[key]
        val peers=edges.values.filter { it.from==from && it.action==action && it.to!=to }
        for(other in peers) {
            val repeat=prior!=null && prior.at>=other.at
            edges[Triple(from,action,other.to)]=other.copy(contradictions=other.contradictions+1,stale=other.stale || repeat)
        }
        if(prior==null && edges.size>=1024) {
            val least=edges.minWithOrNull(compareBy<Map.Entry<Triple<String,String,String>,Transition>> { !it.value.stale }
                .thenBy { it.value.reliability() }.thenBy { it.value.at })
            if(least!=null && (least.value.stale || least.value.support<2)) edges.remove(least.key) else return
        }
        val consecutive=prior!=null && peers.none { it.at>prior.at }
        edges[key]=Transition(from,action,to,(prior?.support?:0)+1,prior?.contradictions?:0,at,
            if(prior==null) latency else (prior.latency*3+latency)/4,prior?.stale==true && !consecutive)
    }

    /** Expected travel loss uses observed latency and failure risk. Replan
     * from the actual destination after every step. Only the caller decides
     * which observed labels are currently allowed to be used. */
    fun routes(from:String,targets:Set<String>,permitted:(String)->Boolean,excluded:Set<String> = emptySet()):List<Path> {
        if(from !in scenes || targets.isEmpty()) return emptyList()
        val goals=scenes.values.filter { screen -> targets.any { it in screen.description.anchors ||
            it in screen.description.quantities || it in screen.description.controls } }.map { it.id }.toSet()
        if(goals.isEmpty() || from in goals) return emptyList()
        val incoming=edges.values.filter { !it.stale && it.from!=it.to && it.support>0 &&
            permitted(it.action) && it.reliability()>.05 }.groupBy { it.to }
        val queue=PriorityQueue(compareBy<Pair<String,Double>> { it.second }.thenBy { it.first })
        val best=mutableMapOf<String,Path>()
        val first=mutableListOf<Path>()
        goals.forEach { best[it]=Path(emptyList(),0.0); queue.add(it to 0.0) }
        while(queue.isNotEmpty()) {
            val (scene,d)=queue.remove()
            val current=best.getValue(scene)
            if(current.loss<d) continue
            for(edge in incoming[scene].orEmpty()) {
                val loss=d+1+edge.latency/2000.0-ln(edge.reliability())
                if(edge.from==from && edge.action in excluded) continue
                if(edge.from!=from && (best[edge.from]?.loss?:Double.POSITIVE_INFINITY)<=loss) continue
                val path=Path(listOf(edge)+current.transitions,loss)
                if(edge.from==from) first.add(path) else {
                    best[edge.from]=path
                    queue.add(edge.from to loss)
                }
            }
        }
        return first.sortedBy { it.loss }.distinctBy { it.transitions.first().action }
    }

    fun document()=obj("version" to 1,"cursor" to nextId,
        "scenes" to JSONArray(screens.map { s -> obj("id" to s.id,"at" to s.at,"visits" to s.visits,
            "anchors" to JSONArray(s.description.anchors),"keys" to JSONArray(s.description.quantities),
            "controls" to JSONArray(s.description.controls),"shapes" to JSONArray(s.description.shapes)) }),
        "edges" to JSONArray(routes.map { e -> obj("from" to e.from,"to" to e.to,"action" to e.action,
            "n" to e.support,"miss" to e.contradictions,"at" to e.at,"latency" to e.latency,"stale" to e.stale) }))

    companion object {
        fun read(data:JSONObject):SceneAtlas {
            val graph=SceneAtlas()
            if(data.length()==0) return graph
            require(data.getInt("version")==1)
            graph.nextId=data.getLong("cursor")
            val scenes=data.rows("scenes")
            val edges=data.rows("edges")
            require(scenes.size<=256 && edges.size<=1024)
            for(row in scenes) {
                val id=row.getString("id")
                val description=Description(row.words("anchors").toSet(),row.words("keys").toSet(),
                    row.words("controls").toSet(),row.words("shapes").toSet())
                require(id !in graph.scenes && description.present && id.removePrefix("v").toLong() in 1..graph.nextId)
                graph.scenes[id]=Screen(id,description,row.getLong("visits"),row.getLong("at"))
            }
            for(row in edges) {
                val edge=Transition(row.getString("from"),row.getString("action"),row.getString("to"),
                    row.getInt("n"),row.getInt("miss"),row.getLong("at"),row.getLong("latency"),row.getBoolean("stale"))
                require(edge.from in graph.scenes && edge.to in graph.scenes && edge.support>0 &&
                    edge.contradictions>=0 && edge.latency in 0..120000 && edge.action.isNotBlank())
                graph.edges[Triple(edge.from,edge.action,edge.to)]=edge
            }
            return graph
        }
    }
}
