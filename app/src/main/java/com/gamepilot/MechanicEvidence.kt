package com.gamepilot

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.text.Normalizer

/** Sourced measurements. A column can be an outcome in one question and a
 * predictor in another. Statistical prediction alone grants no causal status. */
internal object MechanicEvidence {
    data class Sheet(val title:String,val patch:String,val locator:String,val fields:Map<String,String>,
                     val rows:List<Map<String,BigDecimal>>,val declared:Map<String,List<String>>) {
        val group=digest(JSONArray(listOf(EvidenceGraph.canonical(title),patch)+fields.keys.sorted().map {
            EvidenceGraph.canonical(fields.getValue(it)) }).toString())
        fun encode()=obj("title" to title,"patch" to patch,"locator" to locator,"fields" to JSONObject(fields),
            "rows" to JSONArray(rows.map { row -> JSONObject(row.mapValues { it.value.toPlainString() }) }),
            "reported" to JSONObject(declared.mapValues { JSONArray(it.value) }))
        fun examples(target:String,origin:String)=rows.mapIndexed { i,r ->
            MechanicInduction.Sample(r-target,r.getValue(target),origin+" · "+locator+" · "+(i+1))
        }
        fun ordered()=fields.keys.sortedWith(compareByDescending<String> { it in declared }.thenByDescending { name ->
            rows.map { it.getValue(name) }.distinct().size
        })
    }

    private fun JSONObject.textMap()=keys().asSequence().associateWith { getString(it) }
    fun decode(raw:JSONObject):Sheet {
        val fields=raw.getJSONObject("fields").textMap()
        val reported=raw.getJSONObject("reported")
        return Sheet(raw.getString("title"),raw.getString("patch"),raw.getString("locator"),fields,
            raw.rows("rows").map { it.textMap().mapValues { entry -> NumericRule.decimal(entry.value) } },
            reported.keys().asSequence().associateWith { reported.words(it) })
    }

    private val numeric=Regex("""[+-]?(?:\d{1,16}(?:\.\d{1,20})?|\.\d{1,20})%?""")
    private val formula=Regex("""^\s*([\p{L}_][\p{L}\p{M}\p{N}_ ]{0,95})\s*=\s*([^=]{1,512})$""")
    private val token=Regex("""[\p{L}_][\p{L}\p{M}\p{N}_]*""")
    private fun variable(label:String):String {
        val name=EvidenceGraph.canonical(label).replace(Regex("""[^\p{L}\p{M}\p{N}_]+"""),"_").trim('_')
        return if(NumericRule.validName(name) && name!=ProcessModel.CURRENT_TIME) name else "input_"+digest(label).take(12)
    }
    private fun value(raw:String):BigDecimal? {
        val text=Normalizer.normalize(raw.trim(),Normalizer.Form.NFKC).replace('−','-')
        if(!numeric.matches(text)) return null
        return runCatching { NumericRule.decimal(text.removeSuffix("%"))
            .let { if(text.endsWith('%')) it.movePointLeft(2) else it }.stripTrailingZeros()
            .takeIf { it.abs()<=BigDecimal("1e15") && it.precision()<=32 } }.getOrNull()
    }

    fun equations(page:ResearchExtract.Page):Map<String,List<String>> {
        if(ResearchExtract.speculative(page.title)) return emptyMap()
        val candidates=page.prose+page.claims.filterNot { it.opinion }.flatMap { item ->
            item.fields.mapNotNull { (k,v) -> if(v.any { it in "*/^()+×÷" }) "$k=$v" else null }
        }
        return candidates.asSequence().take(640).filterNot(ResearchExtract::speculative).mapNotNull { line ->
            val text=Normalizer.normalize(line.trim().trimEnd('.','。'),Normalizer.Form.NFKC)
            val match=formula.matchEntire(text)?:return@mapNotNull null
            val target=variable(match.groupValues[1])
            val expression=token.replace(match.groupValues[2].replace('×','*').replace('÷','/').replace('−','-')) {
                it.value.lowercase(java.util.Locale.ROOT)
            }
            val code=runCatching { NumericRule.compile(expression) }.getOrNull()?:return@mapNotNull null
            if(code.references.isEmpty() || target in code.references || EvidenceGraph.opinionField(target) ||
                code.references.any(EvidenceGraph::opinionField)) return@mapNotNull null
            target to expression
        }.distinct().take(80).groupBy({it.first},{it.second})
    }

    fun collect(page:ResearchExtract.Page):List<Sheet> {
        if(ResearchExtract.speculative(page.title)) return emptyList()
        val equations=equations(page)
        val output=mutableListOf<Sheet>()
        var allowance=192*1024
        for(table in page.tables) {
            if(output.size>=12 || allowance<64) break
            if(ResearchExtract.speculative(table.title) || table.rows.size<3) continue
            val candidates=table.columns.indices.filterNot { EvidenceGraph.opinionField(table.columns[it]) }
            val parsed=candidates.associateWith { j -> table.rows.map { value(it[j]) } }
            val col=candidates.filter { j -> parsed.getValue(j).count { it!=null }*5>=table.rows.size*4 }
            if(col.size !in 2..MechanicInduction.MAX_INPUTS+1) continue
            val names=col.associateWith { variable(table.columns[it]) }
            if(names.values.distinct().size!=col.size) continue
            val fields=col.associate { names.getValue(it) to table.columns[it] }
            val data=table.rows.indices.asSequence().filter { i -> col.all { parsed.getValue(it)[i]!=null } }
                .map { i -> col.associate { j -> names.getValue(j) to parsed.getValue(j)[i]!! } }
                .take(MechanicInduction.MAX_ROWS).toList()
            if(data.size<3) continue
            val valid=equations.filterKeys { it in fields }.mapValues { (_,values) ->
                values.filter { fields.keys.containsAll(NumericRule.compile(it).references) }
            }.filterValues { it.isNotEmpty() }
            val title=table.title.ifBlank { page.title }.take(160)
            val sheet=Sheet(title,page.version?:"undated",table.locator.take(300),fields,data,valid)
            val size=sheet.encode().toString().toByteArray().size
            if(size>allowance) continue
            output.add(sheet)
            allowance-=size
        }
        return output
    }

    /** Serialize evidence and forecast separately. Contradictions and
     * rejected models remain inspectable even when there is no prediction. */
    fun report(result:MechanicInduction.Result):JSONObject {
        val probe=result.probe?.let { p -> obj("inputs" to JSONObject(p.inputs.mapValues { it.value.toPlainString() }),
            "outcomes" to JSONArray(p.predictions),"variable" to p.changed,"reason" to p.reason) }
        return obj("algorithm" to MechanicInduction.ENGINE,"status" to result.status.name,
            "train" to result.train,"test" to result.validation,"duplicates" to result.repeated,"examined" to result.checked,
            "validation" to JSONArray(result.validationOrigins),"probe" to probe,
            "contradictions" to JSONArray(result.contradictions.map { s -> obj("inputs" to JSONObject(
                s.x.mapValues { it.value.toPlainString() }),"output" to s.y.toPlainString(),"row" to s.origin) }),
            "candidates" to JSONArray(result.candidates.map { c -> obj("rule" to c.source,"variables" to JSONArray(c.variables.sorted()),
                "fit" to c.trainError.toString(),"test" to c.testError.toString(),"max" to c.maxError.toString(),"cost" to c.cost,
                "reported" to c.declared) }))
    }

    fun model(observation:MechanicInduction.Sample,target:String,candidate:MechanicInduction.Candidate):ProcessModel {
        require(target !in observation.x)
        val initial=observation.x.filterKeys { it in candidate.variables }.mapValues { it.value.toPlainString() }
        return ProcessModel(ProcessModel.Clock.TICK,0,initial,mapOf(target to candidate.source),emptyList(),target)
            .also { ProcessEngine(it) }
    }
}
