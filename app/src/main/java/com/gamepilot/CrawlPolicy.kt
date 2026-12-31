package com.gamepilot

import java.net.URI
import java.util.Locale

/** Conservative public-document traversal. A linked address never inherits a
 * bearer token, permission to act in-game, or official regional authority. */
internal class CrawlPolicy(text:String) {
    private data class Directive(val allow:Boolean,val prefix:String) {
        val terminal=prefix.endsWith('$')
        val segments=prefix.removeSuffix("$").split('*')
        fun matches(path:String):Boolean {
            if(!path.startsWith(segments.first())) return false
            var end=segments.first().length
            for(i in 1 until segments.size) {
                val part=segments[i]
                if(i==segments.lastIndex && terminal) return path.endsWith(part) && path.length-part.length>=end
                val at=path.indexOf(part,end)
                if(at<0) return false
                end=at+part.length
            }
            return !terminal || end==path.length
        }
    }
    private val rules:List<Directive>
    val delaySeconds:Long
    init {
        var agents=mutableSetOf<String>()
        val groups=mutableListOf<Pair<Set<String>,List<Pair<String,String>>>>()
        var directives=mutableListOf<Pair<String,String>>()
        fun finish() {
            if(agents.isNotEmpty()) groups.add(agents to directives)
            agents=mutableSetOf()
            directives=mutableListOf()
        }
        for(line in text.lineSequence()) {
            val value=line.substringBefore('#')
            val field=value.substringBefore(':').trim().lowercase(Locale.ROOT)
            val item=value.substringAfter(':',"").trim()
            if(field=="user-agent") {
                if(directives.isNotEmpty()) finish()
                agents.add(item.lowercase(Locale.ROOT))
            } else if(agents.isNotEmpty() && field in setOf("allow","disallow","crawl-delay")) directives.add(field to item)
        }
        finish()
        val specific=groups.filter { "asteriongames" in it.first }
        val applicable=specific.ifEmpty { groups.filter { "*" in it.first } }.flatMap { it.second }
        delaySeconds=applicable.filter { it.first=="crawl-delay" }.maxOfOrNull {
            kotlin.math.ceil(it.second.toDoubleOrNull()?:0.0).toLong().coerceIn(0,604800)
        }?:0L
        rules=applicable.mapNotNull { (name,value) ->
            if(name=="crawl-delay" || value.isBlank()) null else Directive(name=="allow",value)
        }
    }
    fun permits(address:String):Boolean {
        val url=URI(address)
        if(url.scheme!="https" || url.host==null || url.userInfo!=null || url.port !in setOf(-1,443)) return false
        val path=url.rawPath.ifEmpty { "/" }+url.rawQuery?.let { "?$it" }.orEmpty()
        if(url.path.lowercase(Locale.ROOT).split('/').any {
                it in setOf("login","logout","register","account","delete","purchase","cart","checkout","subscribe","admin","settings")
            }) return false
        return rules.filter { it.matches(path) }.maxWithOrNull(compareBy<Directive> {
            it.prefix.count { c -> c!='*' && c!='$' }
        }.thenBy { it.allow })?.allow ?:true
    }
}
