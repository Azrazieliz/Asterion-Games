package com.gamepilot

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.Locale

/** Normalization is reversible. Each field links back to a versioned fragment,
 * and publisher agreement counts independent origins, never page count. */
internal object EvidenceGraph {
    data class Source(val root:String,val address:String,val pin:String,val version:String,val claim:ResearchExtract.Claim,
                      val image:String?=null,val active:Boolean=true) {
        val publisher=publisher(address)
        val name=canonical(claim.subject)
        val domain=claim.domain
        val qualifier=variant(claim.fields)
        val identity=identity(domain,name,qualifier,version)
        val evidenceId=digest(listOf(root,address,pin,claim.locator,claim.subject).joinToString("\u0000"))
        fun stored()=obj("root" to root,"address" to address,"pin" to pin,"patch" to version,
            "name" to claim.subject,"category" to claim.category,"fields" to JSONObject(claim.fields),
            "aliases" to JSONArray(claim.aliases),"fragment" to claim.locator,"excerpt" to claim.excerpt,
            "artwork" to claim.art,"localArt" to image,"opinion" to claim.opinion)
    }
    fun source(doc:JSONObject,active:Boolean=true):Source {
        val raw=doc.getJSONObject("fields")
        return Source(doc.getString("root"),doc.getString("address"),doc.getString("pin"),doc.getString("patch"),
            ResearchExtract.Claim(doc.getString("name"),doc.getString("category"),
                raw.keys().asSequence().associateWith { raw.getString(it) },doc.words("aliases"),
                doc.getString("fragment"),doc.getString("excerpt"),doc.optString("artwork").ifBlank { null },
                doc.getBoolean("opinion")),doc.optString("localArt").ifBlank { null },active)
    }
    data class Value(val raw:String,val references:Set<String>,val publishers:Set<String>)
    data class Field(val key:String,val alternatives:List<Value>,val missing:Boolean=false) {
        val conflict get()=alternatives.size>1
        val supported get()=!missing && alternatives.singleOrNull()?.publishers?.size?.let { it>=2 }==true
    }
    data class Entity(val title:String,val category:String,val domain:Domain,val version:String,
                      val aliases:Set<String>,val fields:List<Field>,val references:List<Source>,val links:Map<String,Set<String>>) {
        val questions get()=fields.filterNot { it.supported }.map { field -> when {
            field.conflict -> "Resolve conflicting "+field.key
            field.missing -> "Find missing "+field.key
            else -> "Verify "+field.key+" with another publisher"
        }}
        fun page():JSONObject {
            val values=JSONObject()
            val evidence=JSONArray()
            val conflicts=JSONArray()
            for(f in fields) {
                val row=obj("name" to f.key,"state" to when {
                    f.missing -> "missing"
                    f.conflict -> "conflicting"
                    f.supported -> "corroborated"
                    else -> "reported"
                },"values" to JSONArray(f.alternatives.map { alt -> obj("raw" to alt.raw,
                    "publishers" to JSONArray(alt.publishers),"references" to JSONArray(alt.references)) }))
                evidence.put(row)
                if(f.conflict) conflicts.put(f.key)
                if(f.supported) values.put(f.key,f.alternatives.single().raw)
            }
            val assets=references.mapNotNull { it.image }.distinct()
            return obj("name" to title,"category" to category,"aliases" to JSONArray(aliases),
                "properties" to values,"claims" to evidence,"conflicts" to conflicts,"unresolved" to JSONArray(questions),
                "related" to JSONObject(links.mapValues { JSONArray(it.value) }),
                "references" to JSONArray(references.map { obj("id" to it.evidenceId,"address" to it.address,
                    "fragment" to it.claim.locator,"pin" to it.pin,"publisher" to it.publisher) }),
                "localArt" to assets.singleOrNull(),"artVariants" to JSONArray(assets),"complete" to false)
        }
    }

    private val punctuation=Regex("""[\s·・_]+""")
    private val qualifierKeys=Regex("^(?:form|variant|edition|region|server|skin|outfit|class variant|姿|形態|形态|衣装|地区|サーバー|폼)$",RegexOption.IGNORE_CASE)
    private val opinionKeys=Regex("""\b(tier|rating|rank(?:ing)?|review|opinions?|popularity|stars? given)\b|評価|排名|评级|评分|티어""",RegexOption.IGNORE_CASE)
    fun opinionField(key:String)=opinionKeys.containsMatchIn(canonical(key))
    private val number=Regex("""^(-?\d{1,40})(?:\.(\d{1,24}))?([%]?)$""")
    fun canonical(text:String)=SceneFacts.normalize(text).replace(punctuation," ").trim()
    private fun comparable(text:String):String {
        val s=canonical(text)
        val m=number.matchEntire(s)?:return s
        return s.removeSuffix("%").toBigDecimal().stripTrailingZeros().toPlainString()+m.groupValues[3]
    }
    private fun publisher(address:String):String {
        val host=requireNotNull(URI(address).host).lowercase(Locale.ROOT).trimEnd('.')
        val labels=host.split('.')
        val country=labels.last().length==2 && (labels.getOrNull(labels.lastIndex-1)?.length?:10)<=3
        return labels.takeLast(if(country) 3 else 2).joinToString(".")
    }
    private fun variant(fields:Map<String,String>)=fields.entries.filter { qualifierKeys.matches(it.key) }
        .map { canonical(it.key)+"="+canonical(it.value) }.sorted().joinToString(";")
    fun identity(domain:Domain,name:String,variant:String,version:String)=digest(JSONArray(listOf(domain.name,name,variant,version)).toString())
    private val identityFields=Regex("^(?:name|title|alias(?:es)?|alternatename|名称|名|名前|别名|別名|이름)$",RegexOption.IGNORE_CASE)

    /** Aliases can resolve a unique candidate. Homonyms, split editions and
     * variants with a different qualifier stay separate. */
    fun resolve(subject:Source,possible:List<Source>):List<Source> {
        val direct=possible.filter { it.active && !it.claim.opinion && it.version==subject.version &&
            it.domain==subject.domain && it.qualifier==subject.qualifier }
        val exact=direct.filter { it.name==subject.name }
        val aliases=exact.flatMap { it.claim.aliases }.map(::canonical).toSet()
        val byAlias=direct.filter { it.name!=subject.name && (it.name in aliases || subject.name in it.claim.aliases.map(::canonical)) }
        val linked=byAlias.groupBy { it.name }.filter { (name,list) ->
            val owner=direct.filter { name in it.claim.aliases.map(::canonical) }.map { it.name }.distinct()
            val reverse=direct.filter { subject.name in it.claim.aliases.map(::canonical) }.map { it.name }.distinct()
            (owner==listOf(subject.name) && reverse.size<=1 || reverse==listOf(name) && owner.size<=1) &&
                list.none { a -> exact.any { b -> a.address==b.address } }
        }.values.flatten()
        return (exact+linked).distinctBy { it.evidenceId }
    }

    fun reconcile(subject:Source,possible:List<Source>,schema:Set<String> = emptySet(),
                  entities:Map<String,Set<String>> = emptyMap()):Entity? {
        val refs=resolve(subject,possible)
        if(refs.none { it.name==subject.name }) return null
        val values=linkedMapOf<String,MutableList<Pair<Source,String>>>()
        for(ref in refs) for((name,value) in ref.claim.fields) {
            if(identityFields.matches(name) || opinionKeys.containsMatchIn(name) || value.isBlank()) continue
            values.getOrPut(canonical(name)) { mutableListOf() }.add(ref to value)
        }
        val fields=(values.keys+schema.map(::canonical)).sorted().filterNot {
            identityFields.matches(it) || opinionKeys.containsMatchIn(it)
        }.map { name ->
            val entries=values[name].orEmpty()
            val alternatives=entries.groupBy { comparable(it.second) }.values.map { group ->
                Value(group.first().second,group.map { it.first.evidenceId }.toSet(),group.map { it.first.publisher }.toSet())
            }
            Field(name,alternatives,alternatives.isEmpty())
        }
        val aliases=refs.flatMap { it.claim.aliases+it.claim.subject }.filter { canonical(it)!=subject.name }.toSet()
        val links=fields.associate { f ->
            val names=f.alternatives.flatMap { it.raw.split(Regex("""[,;、|]""")) }.map(::canonical)
            f.key to names.mapNotNull { entities[it]?.singleOrNull() }.filter { it!=subject.identity }.toSet()
        }.filterValues { it.isNotEmpty() }
        return Entity(subject.claim.subject,subject.claim.category,subject.domain,subject.version,aliases,fields,refs,links)
    }

    /** Infer fields usually present for this category from independent named
     * subjects. Sparse optional fields do not become mandatory. */
    fun schema(samples:List<Source>):Set<String> {
        val subjects=samples.filter { it.active && !it.claim.opinion }.groupBy { it.identity }
        if(subjects.size<3) return emptySet()
        val frequency=subjects.values.flatMap { records -> records.flatMap { it.claim.fields.keys.map(::canonical) }.distinct() }
            .groupingBy { it }.eachCount()
        return frequency.filterValues { it*4>=subjects.size*3 }.keys
    }
}
