package com.gamepilot

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URI
import java.util.Locale

/** Source observations retain the original headings, values and fragment.
 * Schema inference may suggest a subject or category. It cannot certify facts. */
internal object ResearchExtract {
    data class Claim(val subject:String,val category:String,val fields:Map<String,String>,val aliases:List<String>,
                     val locator:String,val excerpt:String,val art:String?=null,val opinion:Boolean=false) {
        val domain:Domain get()=when {
            person.containsMatchIn(category) -> Domain.CHARACTER
            technique.containsMatchIn(category) -> Domain.SKILL
            gear.containsMatchIn(category) -> Domain.ITEM
            else -> Domain.SYSTEM
        }
    }
    data class Link(val url:String,val label:String,val relatedTo:String)
    data class Table(val title:String,val columns:List<String>,val rows:List<List<String>>,val locator:String)
    data class Page(val title:String,val claims:List<Claim>,val links:List<Link>,val tables:List<Table>,
                    val prose:List<String>,val language:String,val version:String?)
    private val person=Regex("(?<![a-z])(?:character|person|hero(?:e)?|pilot|unit|fighter|champion)s?(?![a-z])|角色|武将|キャラ|人物|英雄|캐릭터",RegexOption.IGNORE_CASE)
    private val technique=Regex("(?<![a-z])(?:skills?|abilit(?:y|ies)|talents?|passives?)(?![a-z])|スキル|技能|能力|기술",RegexOption.IGNORE_CASE)
    private val gear=Regex("(?<![a-z])(?:equipment|item|artifact|weapon|relic)s?(?![a-z])|防具|武器|装備|装备|道具|장비",RegexOption.IGNORE_CASE)
    private val nameHeader=Regex("^(?:name|title|label|display[ _-]?name|nombre|nom|nome|名称|名|名前|称号|姓名|이름)$",RegexOption.IGNORE_CASE)
    private val aliasHeader=Regex("^(?:alias(?:es)?|alternateName|also known as|別名|别名|通称|異名|별칭)$",RegexOption.IGNORE_CASE)
    private val opinions=Regex("""\b(tier[ -]?list|opinion|review|best|unconfirmed|leak|rumou?r|might|probably|speculation|ranking|prediction)\b|予想|推測|最強|噂|排行|预测|猜测|推测|루머""",RegexOption.IGNORE_CASE)
    fun speculative(text:String)=opinions.containsMatchIn(text)
    private val versionPattern=Regex("""(?:\b(?:patch|ver(?:sion)?\.?|update)\s*|版本|バージョン|버전)\s*([0-9]{1,5}(?:\.[0-9]{1,5}){0,4})""",RegexOption.IGNORE_CASE)
    private val keyValue=Regex("""^\s*([^:=：\n]{1,60})\s*[:=：]\s*(.{1,640})$""")
    private val statement=Regex("""^([\p{L}\p{N} _.'’\-]{1,72}?)\s+(?:has|uses|needs|requires|grants|provides|produces|is|gives|costs|yields|requires?)\s+([^.;]+)""",RegexOption.IGNORE_CASE)
    private val relation=Regex("""\b(has|uses|needs|requires|grants|provides|produces|is|gives|costs|yields)\b""",RegexOption.IGNORE_CASE)
    private val numbers=Regex("""^[+-]?\d+(?:[.,]\d+)?%?$""")
    private val split=Regex("""\s*[,|、;；]\s*""")
    private val kindField=Regex("""^(?:@type|category|type|kind|class|カテゴリ|種類|类型|분류)$""",RegexOption.IGNORE_CASE)
    private fun title(value:String)=value.isNotBlank() && value.length<=128 && value.any(Char::isLetter) &&
        !value.startsWith("http",true) && !value.any(Char::isISOControl)

    /** Follow navigational evidence only inside the chosen HTTPS origin.
     * Keep an explicit page ID or paging parameter, drop tracking fragments. */
    fun local(base:String,relative:String):String?=runCatching {
        if(relative.isBlank() || relative.length>1536 || relative.contains('\\') || relative.startsWith('#')) return null
        val root=URI(base)
        val u=root.resolve(relative).normalize()
        if(u.scheme!="https" || u.host==null || !u.host.equals(root.host,true) || u.port!=root.port || u.userInfo!=null) return null
        val query=u.rawQuery?.split('&')?.filter { part ->
            part.substringBefore('=').lowercase(Locale.ROOT) in setOf("page","id","lang","offset","p","character","v","version") &&
                part.substringAfter('=',"").matches(Regex("[a-zA-Z0-9_%-]{1,96}"))
        }.orEmpty()
        if(u.rawQuery!=null && query.isEmpty()) return null
        if(u.path.split('/').any { it in setOf("..",".") } || u.path.any { it.isISOControl() }) return null
        "https://"+root.rawAuthority+u.rawPath.ifEmpty { "/" }+if(query.isEmpty()) "" else "?"+query.joinToString("&")
    }.getOrNull()

    fun extract(body:String,address:String):Page {
        require(body.length<=4*1024*1024 && body.isNotBlank())
        val claims=mutableListOf<Claim>()
        val links=linkedMapOf<String,Link>()
        val tables=mutableListOf<Table>()
        val prose=linkedSetOf<String>()
        var heading=URI(address).path.substringAfterLast('/').take(128)
        var language=""
        var patch:String?=null
        fun check() { if(Thread.currentThread().isInterrupted) throw InterruptedException() }
        fun link(raw:String,label:String,entity:String) {
            if(links.size>=512) return
            val url=local(address,raw)?:return
            if(url!=address && !url.substringBefore('?').matches(Regex(""".*\.(?:png|jpg|gif|webp|svg|zip|webm|mp4|apk|css|js)$""",RegexOption.IGNORE_CASE)))
                links.putIfAbsent(url,Link(url,label.take(160),entity.take(128)))
        }
        fun record(subject:String,category:String,raw:Map<String,String>,source:String,excerpt:String,art:String?=null) {
            if(claims.size>=512 || !title(subject)) return
            val fields=raw.entries.filter { (k,v) -> k.length in 1..96 && v.isNotBlank() && v.length<=2048 &&
                !k.any(Char::isISOControl) }.take(100).associate { it.key.trim() to it.value.trim() }
            if(fields.isEmpty()) return
            val aliases=fields.filterKeys(aliasHeader::matches).values.flatMap { it.split(split) }.filter(::title).distinct()
            val evidence=excerpt.take(2600)
            val opinion=opinions.containsMatchIn(heading+" "+category+" "+evidence)
            claims+=Claim(subject.trim(),category.take(160),fields,aliases,source,evidence,art?.let { local(address,it) },opinion)
        }
        fun table(category:String,headers:List<String>,values:List<List<String>>,locator:String) {
            val names=headers.map(String::trim)
            if(names.size !in 2..80 || names.any { it.isBlank() || it.length>96 } ||
                names.map(SceneFacts::normalize).distinct().size!=names.size) return
            val rows=values.filter { it.size==names.size && it.all { v -> v.length<=2048 } }.take(512)
            if(rows.isEmpty()) return
            if(tables.size<64) tables.add(Table(category,names,rows,locator))
            val candidates=names.indices.filter { col -> !EvidenceGraph.opinionField(names[col]) &&
                rows.count { title(it[col]) }*2>=rows.size }
            val named=candidates.firstOrNull { nameHeader.matches(names[it]) }
            val column=named?:candidates.maxByOrNull { i ->
                val labels=rows.map { it[i] }
                val coverage=labels.count(::title).toDouble()/rows.size
                val uniqueness=labels.filter(::title).map(EvidenceGraph::canonical).distinct().size.toDouble()/rows.size
                val compact=labels.count { it.length in 2..80 }.toDouble()/rows.size
                3*uniqueness+2*coverage+compact+1.0/(i+1)
            }?:return
            rows.forEachIndexed { index,cells ->
                val fields=names.zip(cells).toMap()
                val type=fields.entries.firstOrNull { kindField.matches(it.key) }?.value.orEmpty()
                record(cells[column],"$category $type",fields,locator+"/row/"+index,cells.joinToString(" | "))
            }
        }
        fun textBlock(text:String,subject:String,where:String) {
            val bodyText=text.trim().take(4096)
            if(bodyText.isEmpty()) return
            if(prose.size<256) prose.add(bodyText)
            patch=patch?:versionPattern.find(bodyText)?.groupValues?.get(1)
            val pair=keyValue.matchEntire(bodyText)
            if(pair!=null && title(subject)) record(subject,heading,mapOf(pair.groupValues[1] to pair.groupValues[2]),where,bodyText)
            for((part,sentence) in bodyText.split(Regex("""(?<=[.!?。！？])\s+""")).take(32).withIndex()) {
                val parts=statement.find(sentence.trim())?:continue
                val verb=relation.find(sentence,parts.groupValues[1].length)?.value?:continue
                record(parts.groupValues[1],subject,mapOf(verb to parts.groupValues[2]),where+"/sentence/"+part,sentence)
            }
        }
        fun structured(value:Any?,path:String,category:String,depth:Int) {
            if(depth>32 || claims.size>=512) return
            check()
            when(value) {
                is JSONArray -> {
                    val objects=(0 until minOf(512,value.length())).mapNotNull { value.optJSONObject(it) }
                    val headers=objects.flatMap { it.keys().asSequence().toList() }.distinct().filter { key ->
                        objects.any { it.opt(key) is Number || it.opt(key) is String }
                    }.take(80)
                    if(objects.size>=2 && headers.size>=2) {
                        val rows=objects.map { item -> headers.map { k -> item.opt(k).let { v ->
                            if(v is String || v is Number || v is Boolean) v.toString() else ""
                        } } }
                        table(category,headers,rows,path)
                    }
                    objects.forEachIndexed { i,item -> structured(item,"$path/$i",category,depth+1) }
                }
                is JSONObject -> {
                    val fields=linkedMapOf<String,String>()
                    val keys=value.keys().asSequence().take(128).toList()
                    for(k in keys) {
                        val item=value.get(k)
                        when {
                            item is String || item is Number || item is Boolean -> fields[k]=item.toString()
                            item is JSONArray && item.length() in 1..48 && (0 until item.length()).all { item.get(it) is String } ->
                                fields[k]=(0 until item.length()).joinToString(" | ") { item.getString(it) }
                        }
                    }
                    val who=fields.entries.firstOrNull { nameHeader.matches(it.key) }?.value
                    val kind=fields.entries.firstOrNull { kindField.matches(it.key) }?.value
                    val art=fields.entries.firstOrNull { it.key.lowercase() in setOf("image","artwork","portrait","thumbnailurl") }?.value
                    if(who!=null) record(who,category+" "+kind.orEmpty(),fields,path,fields.entries.joinToString(),art)
                    if(fields["url"]!=null) link(fields.getValue("url"),who?:category,category)
                    val gameVersion=fields["version"]?:fields["patch"]
                    if(depth==0 && gameVersion!=null && gameVersion.length<=80) patch=gameVersion
                    for(k in keys) if(value.get(k) is JSONObject || value.get(k) is JSONArray)
                        structured(value.get(k),"$path/$k",k,depth+1)
                }
            }
        }
        val text=body.trimStart('\uFEFF',' ','\t','\n','\r')
        when {
            text.startsWith("{") || text.startsWith("[") -> structured(ResearchJson.parse(text),"$",heading,0)
            text.startsWith("<") -> {
                val page=Jsoup.parse(text,address)
                language=page.selectFirst("html")?.attr("lang").orEmpty().take(32)
                heading=page.selectFirst("h1")?.text()?.takeIf(::title) ?: page.title().take(160)
                for((i,script) in page.select("script[type=application/ld+json],script[type=application/json]").take(20).withIndex()) {
                    val json=runCatching { ResearchJson.parse(script.data()) }.getOrNull()?:continue
                    structured(json,"script/$i",heading,0)
                }
                for(node in page.select("a[href],link[rel=alternate][href],link[rel=next][href]").take(1000)) {
                    link(node.attr("href"),node.text().ifEmpty { node.attr("title") },heading)
                }
                page.select("script,style,footer,nav,form,aside,noscript,template").remove()
                val main=page.selectFirst("main")?:page.body()
                fun section(element:Element):String {
                    var previous:Element?=element
                    repeat(16) {
                        val current=previous?:return heading
                        if(current.tagName() in setOf("h1","h2","h3","h4")) return current.text()
                        previous=current.previousElementSibling()
                    }
                    return heading
                }
                for((i,node) in main.select("table").take(64).withIndex()) {
                    check()
                    val rows=node.select("tr").take(513).map { r -> r.children().asSequence().filter { it.tagName() in setOf("th","td") }.map { it.text().trim() }.toList() }
                        .filter { it.isNotEmpty() }
                    if(rows.isEmpty()) continue
                    val category=node.selectFirst("caption")?.text()?.takeIf(::title)?:section(node)
                    val where="table/$i"
                    val first=node.selectFirst("tr")
                    val pairTable=rows.all { it.size==2 } && first?.select("th")?.size!=2 &&
                        node.select("tr").count { it.select("th").size==1 }>=rows.size/2
                    if(pairTable) record(heading,category,rows.associate { it.first() to it.last() },where,node.text())
                    else table(category,rows.first(),rows.drop(1),where)
                }
                for((i,node) in main.select("dl,[itemscope],article").take(192).withIndex()) {
                    val fields=linkedMapOf<String,String>()
                    for(label in node.select("dt")) {
                        val v=label.nextElementSibling()?.takeIf { it.tagName()=="dd" }?:continue
                        fields[label.text()]=v.text()
                    }
                    for(property in node.select("[itemprop]")) {
                        val v=property.attr("content").ifBlank { property.text() }
                        if(v.isNotBlank()) fields[property.attr("itemprop")]=v
                    }
                    val name=fields.entries.firstOrNull { nameHeader.matches(it.key) }?.value ?:
                        node.selectFirst("h1,h2,h3")?.text()?:heading
                    val art=node.selectFirst("img[itemprop=image],img[alt]")?.takeIf {
                        it.attr("itemprop")=="image" || SceneFacts.normalize(it.attr("alt"))==SceneFacts.normalize(name)
                    }?.attr("src")
                    record(name,node.attr("itemtype")+" "+section(node),fields,"block/$i",node.text(),art)
                }
                for((index,node) in main.select("p,li,blockquote").take(384).withIndex())
                    textBlock(node.text(),section(node),"paragraph/$index")
                patch=patch?:versionPattern.find(main.text().take(4096))?.groupValues?.get(1)
            }
            else -> text.lineSequence().take(512).forEachIndexed { i,line -> textBlock(line,heading,"line/$i") }
        }
        return Page(heading,claims.sortedByDescending { it.art!=null }.distinctBy { Triple(it.subject,it.fields,it.category) },links.values.toList(),tables,prose.toList(),language,patch)
    }
}

/** A bound on structural nesting is applied before entering Android's recursive parser. */
internal object ResearchJson {
    fun parse(text:String):Any {
        require(text.length in 1..4*1024*1024)
        var inString=false
        var escaped=false
        var level=0
        for(c in text) when {
            escaped -> escaped=false
            c=='\\' && inString -> escaped=true
            c=='"' -> inString=!inString
            inString -> Unit
            c=='{' || c=='[' -> require(++level<=64)
            c=='}' || c==']' -> require(--level>=0)
            c=='/' || c=='#' || c=='\'' || c=='\u0000' -> error("Use standard JSON")
        }
        require(level==0 && !inString)
        val parser=JSONTokener(text)
        val result=parser.nextValue()
        require(parser.nextClean()=='\u0000' && (result is JSONObject || result is JSONArray))
        return result!!
    }
}
