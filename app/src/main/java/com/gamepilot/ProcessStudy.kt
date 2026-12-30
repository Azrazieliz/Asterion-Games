package com.gamepilot

import java.math.BigDecimal
import java.util.SplittableRandom

/** Paired experiments reuse trial seeds. Numeric results are predictions under
 * the supplied rules, including when a validation observation happens to agree. */
internal object ProcessStudy {
    private val mc=NumericRule.precision
    data class Summary(val n:Int,val mean:BigDecimal,val minimum:BigDecimal,val low:BigDecimal,
                       val median:BigDecimal,val high:BigDecimal,val maximum:BigDecimal,
                       val standardError:BigDecimal?,val margin95:BigDecimal?) {
        val lower95 get()=margin95?.let { mean.subtract(it) }
        val upper95 get()=margin95?.let { mean.add(it) }
    }
    data class Condition(val name:String,val inputs:Map<String,BigDecimal>)
    data class Result(val condition:Condition,val distribution:Summary,val change:Summary,
                      val increased:Int,val decreased:Int,val first:ProcessEngine.Run)
    data class Comparison(val seed:Long,val trials:Int,val results:List<Result>)
    data class Observation(val source:String,val inputs:Map<String,BigDecimal>,val measured:BigDecimal)
    data class Residual(val observation:Observation,val expected:Summary,val error:BigDecimal) {
        val outsideCentralRange get()=observation.measured<expected.low || observation.measured>expected.high
    }
    data class Fit(val residuals:List<Residual>,val bias:BigDecimal,val absoluteError:BigDecimal)

    // Upper, rounded t critical values at the nearest smaller tabulated d.f.
    private val critical=listOf("12.707","4.303","3.183","2.777","2.571","2.447","2.365","2.307","2.263","2.229",
        "2.201","2.179","2.161","2.145","2.132","2.120","2.110","2.101","2.094","2.087").map(::BigDecimal)
    private fun t95(df:Int)=when {
        df<21 -> critical[df-1]
        df<30 -> critical.last()
        df<60 -> BigDecimal("2.043")
        df<120 -> BigDecimal("2.001")
        df<1000 -> BigDecimal("1.980")
        else -> BigDecimal("1.963")
    }

    /** BigDecimal.sqrt is not present on every supported Android version. */
    private fun sqrt(v:BigDecimal):BigDecimal {
        require(v.signum()>=0)
        if(v.signum()==0) return BigDecimal.ZERO
        var root=BigDecimal.ONE.scaleByPowerOfTen(Math.floorDiv(v.precision()-v.scale(),2))
        val two=2.toBigDecimal()
        repeat(12) {
            val next=root.add(v.divide(root,mc),mc).divide(two,mc)
            if(next.compareTo(root)==0) return next
            root=next
        }
        return root
    }

    fun summarize(samples:List<BigDecimal>):Summary {
        require(samples.size in 1..100_000)
        val sorted=samples.sorted()
        val n=sorted.size
        val count=n.toBigDecimal()
        // Sum exactly around a nearby anchor. Only the final division rounds.
        val anchor=sorted[n/2]
        var total=BigDecimal.ZERO
        var squares=BigDecimal.ZERO
        for(x in sorted) {
            val delta=x.subtract(anchor)
            total=total.add(delta)
            squares=squares.add(delta.multiply(delta))
        }
        val mean=anchor.multiply(count).add(total).divide(count,mc)
        val se=if(n==1) null else sqrt(squares.multiply(count).subtract(total.multiply(total))
            .divide(count.multiply(count).multiply((n-1).toBigDecimal()),mc))
        fun percentile(p:Int):BigDecimal {
            val index=(n-1)*p
            val i=index/100
            val fraction=index%100
            if(fraction==0) return sorted[i]
            return sorted[i].add(sorted[i+1].subtract(sorted[i]).multiply(BigDecimal.valueOf(fraction.toLong(),2)),mc)
        }
        return Summary(n,mean,sorted.first(),percentile(5),percentile(50),percentile(95),sorted.last(),
            se,se?.multiply(t95(n-1),mc))
    }

    fun compare(engine:ProcessEngine,conditions:List<Condition>,trials:Int,seed:Long,
                admit:()->Boolean={true},progress:(Int,Int)->Unit={_,_->}):Comparison {
        require(conditions.size in 1..128 && conditions.map { it.name }.toSet().size==conditions.size)
        require(conditions.all { it.name.isNotBlank() && it.name.length<=128 })
        require(trials in 1..100_000 && trials*conditions.size<=200_000) { "Reduce trials or comparison points" }
        val results=mutableListOf<Result>()
        var baseline=emptyList<BigDecimal>()
        for((i,condition) in conditions.withIndex()) {
            val seeds=SplittableRandom(seed)
            var first:ProcessEngine.Run?=null
            val predictions=List(trials) { trial ->
                val run=engine.run(seeds.nextLong(),condition.inputs,traceLimit=if(trial==0) 96 else 0,admit=admit)
                if(first==null) first=run
                val completed=i*trials+trial+1
                if(completed%32==0 || trial==trials-1) progress(completed,trials*conditions.size)
                run.score
            }
            if(i==0) baseline=predictions
            val difference=predictions.mapIndexed { j,score -> score.subtract(baseline[j]) }
            results+=Result(condition,summarize(predictions),summarize(difference),
                difference.count { it.signum()>0 },difference.count { it.signum()<0 },requireNotNull(first))
        }
        return Comparison(seed,trials,results)
    }

    /** Sweep a parameter, preserving the original state as a reference. */
    fun sensitivity(engine:ProcessEngine,input:String,points:List<BigDecimal>,trials:Int,seed:Long,
                    admit:()->Boolean={true},progress:(Int,Int)->Unit={_,_->}):Comparison {
        require(input in engine.model.initial)
        val values=points.map { NumericRule.checked(it).stripTrailingZeros() }.distinct()
        require(values.isNotEmpty())
        val changes=values.map { value -> Condition(value.toString(),mapOf(input to value)) }
        return compare(engine,listOf(Condition("Baseline",emptyMap()))+changes,trials,seed,admit,progress)
    }

    fun validate(engine:ProcessEngine,observations:List<Observation>,trials:Int,seed:Long,
                 admit:()->Boolean={true}):Fit {
        require(observations.size in 1..128)
        observations.forEach { require(it.source.isNotBlank()); NumericRule.checked(it.measured) }
        val predictions=compare(engine,observations.mapIndexed { i,o -> Condition(i.toString(),o.inputs) },trials,seed,admit)
        val errors=predictions.results.mapIndexed { i,r ->
            Residual(observations[i],r.distribution,r.distribution.mean.subtract(observations[i].measured))
        }
        val n=errors.size.toBigDecimal()
        return Fit(errors,errors.fold(BigDecimal.ZERO) { a,r -> a.add(r.error) }.divide(n,mc),
            errors.fold(BigDecimal.ZERO) { a,r -> a.add(r.error.abs()) }.divide(n,mc))
    }
}
