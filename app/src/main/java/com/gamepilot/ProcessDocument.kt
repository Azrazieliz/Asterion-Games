package com.gamepilot

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal

/** Portable mechanism definitions are declarative. The only persisted outputs
 * live under SIMULATION. They can be replayed against the pinned definition. */
internal object ProcessDocument {
    val layers=listOf(Authority.DESIGN,Authority.NORMALIZED,Authority.HYPOTHESIS)
    const val MAX_BYTES=384*1024
    private fun JSONObject.text(key:String)=(get(key) as? String) ?: error("Expected text in $key")
    private fun JSONObject.integer(key:String):Long {
        val value=get(key)
        require(value is Int || value is Long) { "Expected integer in $key" }
        return value.toString().toLong()
    }
    private fun JSONObject.strings(key:String):Map<String,String> {
        val source=getJSONObject(key)
        return source.keys().asSequence().associateWith { source.text(it) }
    }
    fun encode(model:ProcessModel):JSONObject = obj(
        "engine" to ProcessEngine.VERSION, "clock" to model.clock.name, "horizon" to model.horizon,
        "initial" to JSONObject(model.initial), "derived" to JSONObject(model.derived), "metric" to model.metric,
        "events" to JSONArray(model.events.map { step ->
            obj("id" to step.id,"delay" to step.delay,"period" to step.period,"repetitions" to step.repetitions,
                "priority" to step.priority,"cooldown" to step.cooldown,"guard" to step.guard,
                "after" to step.after,"outcomes" to JSONArray(step.outcomes.map { outcome ->
                    obj("name" to outcome.name,"weight" to outcome.weight,"assign" to JSONObject(outcome.assign))
                }))
        })
    )
    fun decode(data:JSONObject):ProcessModel {
        require(data.text("engine")==ProcessEngine.VERSION) { "Unsupported mechanism version" }
        require(data.toString().toByteArray().size<=MAX_BYTES) { "Split this model into smaller experiments" }
        require(data.getJSONArray("events").length()<=512)
        val steps=data.rows("events").map { step ->
            require(step.getJSONArray("outcomes").length() in 1..128)
            val effects=step.rows("outcomes").map { outcome ->
                ProcessModel.Outcome(outcome.text("name"),outcome.strings("assign"),outcome.text("weight"))
            }
            ProcessModel.Event(step.text("id"),effects,if(step.has("after")) step.text("after") else null,
                step.integer("delay"),step.integer("period"),Math.toIntExact(step.integer("repetitions")),
                Math.toIntExact(step.integer("priority")),step.text("guard"),step.integer("cooldown"))
        }
        return ProcessModel(ProcessModel.Clock.valueOf(data.text("clock")),data.integer("horizon"),
            data.strings("initial"),data.strings("derived"),steps,data.text("metric"))
    }
    fun validate(layer:Authority,data:JSONObject) {
        require(layer in layers) { "Only designs, normalized rules and hypotheses are executable models" }
        ProcessEngine(decode(data))
    }

    data class Source(val key:String,val layer:Authority,val pin:String,val version:String,val origin:String,val model:ProcessModel,
                      val inquiry:String?=null,val title:String=key)
    fun read(book:GameBook,key:String,layer:Authority):Source {
        require(layer in layers)
        val page=requireNotNull(book.read(Domain.MECHANISM,layer,key)) { "This model is no longer available" }
        val data=page.getJSONObject("data")
        require(!data.optBoolean("archived")) { "The evidence for this model has changed. Check the latest inquiry." }
        return Source(key,layer,page.text("fingerprint"),page.text("version"),page.text("source"),
            decode(data),data.optString("inquiry").ifBlank { null },data.optString("name",key).ifBlank { key })
    }

    /** Editing a sourced or experimental assertion always creates a design.
     * Optimistic pin check is per page, independent of other research edits. */
    fun save(book:GameBook,key:String,model:ProcessModel,previous:Source?):Source {
        require(key.isNotBlank() && key.length<=128 && key.trim()==key && key.none { it.isISOControl() })
        val current=book.read(Domain.MECHANISM,Authority.DESIGN,key)
        val editing=previous?.takeIf { it.key==key && it.layer==Authority.DESIGN }
        require(current?.text("fingerprint")==editing?.pin) { "Design name in use or changed. Save a copy under a different name." }
        val origin=when {
            editing!=null -> editing.origin
            previous!=null -> "Derived from "+previous.layer.name+" "+previous.key+" · "+previous.pin
            else -> "Local design"
        }
        val encoded=encode(model)
        if(editing!=null && model==editing.model) return editing
        val version=digest(encoded.toString()).take(16)
        book.publish(Domain.MECHANISM,Authority.DESIGN,key,version,origin,encoded)
        return read(book,key,Authority.DESIGN)
    }

    private fun summary(s:ProcessStudy.Summary)=obj("mean" to s.mean.toString(),
        "min" to s.minimum.toString(),"p05" to s.low.toString(),"median" to s.median.toString(),
        "p95" to s.high.toString(),"max" to s.maximum.toString(),"se" to s.standardError?.toString(),
        "margin95" to s.margin95?.toString())
    private fun receipt(result:ProcessStudy.Result)=obj("name" to result.condition.name,
        "inputs" to JSONObject(result.condition.inputs.mapValues { it.value.toString() }),
        "distribution" to summary(result.distribution),"delta" to summary(result.change),
        "increases" to result.increased,"decreases" to result.decreased)

    fun record(book:GameBook,source:Source,study:ProcessStudy.Comparison):String {
        val updated=read(book,source.key,source.layer)
        require(updated.pin==source.pin && updated.model==source.model) { "Definition changed while the experiment ran. Review and rerun." }
        val data=obj("engine" to ProcessEngine.VERSION,"title" to source.key,"layer" to source.layer.name,
            "sourcePin" to source.pin,"model" to encode(source.model),"trials" to study.trials,"seed" to study.seed.toString(),
            "conditions" to JSONArray(study.results.map(::receipt)))
        require(data.toString().toByteArray().size<=2*MAX_BYTES) { "Reduce the number of comparison points to save" }
        val id="experiment-"+digest(data.toString())
        book.publish(Domain.EXPERIMENT,Authority.SIMULATION,id,source.version,source.origin,data)
        return id
    }

    fun replay(data:JSONObject,admit:()->Boolean={true},progress:(Int,Int)->Unit={_,_->}):ProcessStudy.Comparison {
        require(data.text("engine")==ProcessEngine.VERSION)
        val trials=Math.toIntExact(data.integer("trials"))
        val conditions=data.rows("conditions")
        val study=ProcessStudy.compare(ProcessEngine(decode(data.getJSONObject("model"))),conditions.map {
            ProcessStudy.Condition(it.text("name"),it.strings("inputs").mapValues { value -> NumericRule.decimal(value.value) })
        },trials,data.text("seed").toLong(),admit,progress)
        for((i,run) in study.results.withIndex()) {
            val written=conditions[i]
            val rechecked=receipt(run)
            for(name in listOf("distribution","delta")) {
                val expected=written.getJSONObject(name)
                val actual=rechecked.getJSONObject(name)
                check(expected.length()==actual.length() && actual.keys().asSequence().all { key ->
                    BigDecimal(actual.text(key)).compareTo(BigDecimal(expected.text(key)))==0
                }) { "Replay disagrees with saved $name. Check model and engine version." }
            }
            check(written.integer("increases")==run.increased.toLong() && written.integer("decreases")==run.decreased.toLong())
        }
        return study
    }
}
