package com.gamepilot

import java.math.BigDecimal
import kotlin.math.*

/**
 * Learns small, executable expressions from numerical observations. Discovery
 * uses centered double vectors for search. Published expressions are always
 * checked again in the decimal interpreter, including on untouched inputs.
 * No generated code, scripted action or assumption of causal direction.
 */
internal object MechanicInduction {
    const val ENGINE="basis-qr-1"
    const val MAX_INPUTS=12
    const val MAX_ROWS=256
    data class Sample(val x:Map<String,BigDecimal>,val y:BigDecimal,val origin:String="")
    enum class Status { SPARSE, CONSTANT, CONTRADICTION, UNEXPLAINED, AMBIGUOUS, PREDICTIVE }
    data class Candidate(val source:String,val variables:Set<String>,val trainError:Double,val testError:Double,
                         val maxError:Double,val cost:Int,val declared:Boolean)
    data class Probe(val inputs:Map<String,BigDecimal>,val predictions:List<String>,val changed:String,val reason:String)
    data class Result(val status:Status,val train:Int,val validation:Int,val repeated:Int,
                      val candidates:List<Candidate> = emptyList(),val probe:Probe?=null,
                      val contradictions:List<Sample> = emptyList(),val checked:Int=0,
                      val validationOrigins:List<String> = emptyList()) {
        val forecast get()=candidates.firstOrNull()?.takeIf { status==Status.PREDICTIVE }
    }
    private data class Basis(val code:String,val complexity:Int,val centered:DoubleArray,val mean:Double,val norm:Double)
    private data class Fit(val terms:List<Int>,val residual:DoubleArray,val error:Double,val penalty:Int,val source:String) {
        val loss=ln(max(1e-22,error))+penalty*.045
    }
    private data class Proposal(val source:String,val cost:Int,val declared:Boolean=false)
    private fun dot(a:DoubleArray,b:DoubleArray):Double {
        var v=0.0
        for(i in a.indices) v+=a[i]*b[i]
        return v
    }

    private fun literal(v:Double):String {
        if(abs(v)<1e-12) return "0"
        // Small rational coefficients are common even in non-integer systems.
        for(d in 1..96) {
            val n=round(v*d)
            if(abs(n-v*d)<=max(1.0,abs(n))*1e-11 && abs(n)<1e14 && n!=0.0)
                return if(d==1) n.toLong().toString() else "("+n.toLong()+"/"+d+")"
        }
        return BigDecimal.valueOf(v).round(java.math.MathContext(13)).stripTrailingZeros().toPlainString()
    }

    private fun generate(keys:List<String>,rows:List<Sample>,check:()->Unit):List<Basis> {
        val basis=mutableListOf<Basis>()
        val n=rows.size
        val columns=keys.associateWith { k -> DoubleArray(n) { i -> rows[i].x.getValue(k).toDouble() } }
        fun feature(name:String,cost:Int,value:(Int)->Double) {
            if(basis.size>=1120) return
            val v=DoubleArray(n,value)
            if(v.any { !it.isFinite() || abs(it)>1e48 }) return
            val mean=v.average()
            for(i in v.indices) v[i]-=mean
            val norm=sqrt(dot(v,v))
            if(norm<1e-14 || !norm.isFinite()) return
            for(i in v.indices) v[i]/=norm
            basis.add(Basis(name,cost,v,mean,norm))
        }
        for((i,k) in keys.withIndex()) {
            check()
            val x=columns.getValue(k)
            feature(k,1) { x[it] }
            feature("($k^2)",3) { x[it]*x[it] }
            feature("($k^3)",5) { x[it]*x[it]*x[it] }
            if(x.min()<0 && x.max()>0) feature("abs($k)",3) { abs(x[it]) }
            if(x.none { it==0.0 }) feature("(1/$k)",4) { 1.0/x[it] }
            for((j,l) in keys.withIndex()) {
                val y=columns.getValue(l)
                if(i==j) continue
                if(y.none { it==0.0 }) feature("($k/$l)",4) { x[it]/y[it] }
                if(i>j) continue
                feature("($k*$l)",3) { x[it]*y[it] }
                feature("min($k,$l)",4) { min(x[it],y[it]) }
                feature("max($k,$l)",4) { max(x[it],y[it]) }
                feature("abs($k-$l)",5) { abs(x[it]-y[it]) }
                if(keys.size<=6) {
                    feature("($k^2*$l)",6) { x[it]*x[it]*y[it] }
                    feature("($k*$l^2)",6) { x[it]*y[it]*y[it] }
                    for(m in keys.drop(j+1)) {
                        val z=columns.getValue(m)
                        feature("($k*$l*$m)",5) { x[it]*y[it]*z[it] }
                    }
                }
            }
        }
        // Learn possible thresholds from training support. Each side must
        // contain several observations, so a single outlier cannot add a rule.
        val budget=((1120-basis.size)/(keys.size*(keys.size+2))).coerceIn(1,32)
        for(k in keys) {
            check()
            val x=columns.getValue(k)
            val thresholds=x.distinct().sorted().filter { v -> x.count { it<v }>=3 && x.count { it>=v }>=3 }
            val candidates=if(thresholds.size<=budget) thresholds else
                (0 until budget).map { thresholds[it*thresholds.size/budget] }
            for(t in candidates) {
                val point=BigDecimal.valueOf(t).stripTrailingZeros().toPlainString()
                val cond="($k>=$point)"
                feature(cond,5) { if(x[it]>=t) 1.0 else 0.0 }
                feature("max(0,$k-($point))",6) { max(0.0,x[it]-t) }
                for(l in keys) {
                    val y=columns.getValue(l)
                    feature("($cond*$l)",7) { if(x[it]>=t) y[it] else 0.0 }
                }
            }
        }
        return basis
    }

    /** Twice-orthogonalized QR. Do not solve singular normal equations or
     * compare coefficients of columns measured in different units. */
    private fun fit(terms:List<Int>,basis:List<Basis>,out:DoubleArray,mean:Double,base:Double):Fit? {
        val p=terms.size
        val q=Array(p) { basis[terms[it]].centered.copyOf() }
        val r=Array(p) { DoubleArray(p) }
        val c=DoubleArray(p)
        for(i in q.indices) {
            val col=q[i]
            repeat(2) {
                for(j in 0 until i) {
                    val scale=dot(q[j],col)
                    r[j][i]+=scale
                    for(k in col.indices) col[k]-=scale*q[j][k]
                }
            }
            val norm=sqrt(dot(col,col))
            if(norm<1e-7) return null
            r[i][i]=norm
            for(k in col.indices) col[k]/=norm
            c[i]=dot(col,out)
        }
        val residual=out.copyOf()
        for(i in q.indices) for(k in residual.indices) residual[k]-=c[i]*q[i][k]
        var intercept=mean
        var cost=0
        val parts=mutableListOf<String>()
        for(i in p-1 downTo 0) {
            for(j in i+1 until p) c[i]-=r[i][j]*c[j]
            c[i]/=r[i][i]
            val term=basis[terms[i]]
            val slope=c[i]/term.norm
            val factor=literal(slope)
            if(factor=="0" || abs(c[i])<=sqrt(base)*1e-12) continue
            intercept-=slope*term.mean
            parts.add(when(factor) {
                "1" -> term.code
                "-1" -> "-"+term.code
                else -> factor+"*"+term.code
            })
            cost+=term.complexity+if(factor=="1") 0 else 1+factor.length/5
        }
        if(parts.isEmpty()) return null
        val constant=literal(intercept)
        if(constant!="0") { cost+=1+constant.length/5; parts.add(constant) }
        val error=dot(residual,residual)/base
        return Fit(terms,residual,error,cost,parts.joinToString("+").replace("+-","-"))
    }

    private fun search(keys:List<String>,rows:List<Sample>,check:()->Unit):Pair<List<Proposal>,Int> {
        val basis=generate(keys,rows,check)
        val out=DoubleArray(rows.size) { rows[it].y.toDouble() }
        val mean=out.average()
        for(i in out.indices) out[i]-=mean
        val base=dot(out,out)
        if(base<1e-28) return emptyList<Proposal>() to 0
        var beam=listOf(Fit(emptyList(),out,1.0,0,""))
        var tried=0
        val hall=mutableListOf<Fit>()
        val seen=hashSetOf<List<Int>>()
        // A variable may have almost no marginal correlation when its
        // main effect opposes an interaction. Fit joint nested bases before
        // pruning by marginal association, then simplify sparse solutions.
        val index=basis.indices.associateBy { basis[it].code }
        fun grouped(group:List<String>,degree:Int) {
            val names=group.toMutableList()
            if(degree>=2) for((i,k) in group.withIndex()) {
                names.add("($k^2)")
                for(l in group.drop(i+1)) names.add("($k*$l)")
            }
            if(degree>=3) for((i,k) in group.withIndex()) {
                names.add("($k^3)")
                for((j,l) in group.withIndex()) if(j>i) {
                    names.add("($k^2*$l)")
                    names.add("($k*$l^2)")
                    for(m in group.drop(j+1)) names.add("($k*$l*$m)")
                }
            }
            val terms=names.mapNotNull { index[it] }.distinct().sorted()
            if(terms.isEmpty() || terms.size>min(32,(rows.size-1)/2) || !seen.add(terms)) return
            tried++
            val f=fit(terms,basis,out,mean,base)?:return
            hall.add(f)
        }
        grouped(keys,1)
        grouped(keys,2)
        grouped(keys,3)
        for((i,k) in keys.withIndex()) {
            check()
            for(l in keys.drop(i+1)) {
                grouped(listOf(k,l),2)
                grouped(listOf(k,l),3)
            }
        }
        for(depth in 1..min(6,(rows.size-1)/3)) {
            val next=mutableListOf<Fit>()
            for(parent in beam) {
                check()
                if(parent.error<1e-22) continue
                val rank=basis.indices.asSequence().filterNot { it in parent.terms }.map { i ->
                    i to abs(dot(parent.residual,basis[i].centered))/(1+.002*basis[i].complexity)
                }.sortedByDescending { it.second }.take(if(depth==1) 64 else 16)
                for((id,_) in rank) {
                    val terms=(parent.terms+id).sorted()
                    if(!seen.add(terms)) continue
                    tried++
                    val candidate=fit(terms,basis,out,mean,base)?:continue
                    if(candidate.error<parent.error*(1-1e-9)) next.add(candidate)
                }
            }
            beam=next.sortedBy { it.loss }.take(18)
            hall.addAll(beam)
            if(beam.isEmpty() || beam.first().error<1e-22) break
        }
        return hall.sortedBy { it.loss }.distinctBy { it.source }.take(32).map { Proposal(it.source,it.penalty) } to tried
    }

    fun infer(observations:List<Sample>,declared:List<String> = emptyList(),admit:()->Boolean={true}):Result {
        fun check() { if(Thread.currentThread().isInterrupted || !admit()) throw InterruptedException() }
        check()
        if(observations.isEmpty()) return Result(Status.SPARSE,0,0,0)
        val keys=observations.first().x.keys.sorted()
        require(keys.size in 1..MAX_INPUTS && keys.all(NumericRule::validName))
        require(observations.size<=MAX_ROWS)
        fun decimal(v:BigDecimal)=v.stripTrailingZeros().also {
            require(it.precision()<=32 && it.scale() in -24..40 && it.abs()<=BigDecimal("1e15"))
        }
        val groups=observations.groupBy { s ->
            require(s.x.size==keys.size && s.x.keys.containsAll(keys))
            keys.map { decimal(s.x.getValue(it)) }
        }
        val repeats=observations.size-groups.size
        val contradictions=groups.values.filter { rows -> rows.map { decimal(it.y) }.distinct().size>1 }
        if(contradictions.isNotEmpty()) return Result(Status.CONTRADICTION,groups.size,0,repeats,
            contradictions=contradictions.take(3).flatMap { it.distinctBy { sample -> decimal(sample.y) }.take(3) })
        if(groups.size<8) return Result(Status.SPARSE,groups.size,0,repeats)
        val sorted=groups.entries.sortedBy { digest(it.key.joinToString("|") { v -> v.toPlainString() }) }.map { it.value.first() }
        val held=sorted.take(max(2,sorted.size/4))
        val training=sorted.drop(held.size)
        if(training.map { decimal(it.y) }.distinct().size<2) return Result(
            if(sorted.all { it.y.compareTo(training.first().y)==0 }) Status.CONSTANT else Status.UNEXPLAINED,
            training.size,held.size,repeats)
        val (learned,checked)=search(keys,training,::check)
        val proposals=declared.distinct().take(12).map { Proposal(it,1,true) }+learned
        val scale=(training.maxOf { it.y }-training.minOf { it.y }).abs().toDouble().coerceAtLeast(1e-12)
        fun score(p:Proposal,rows:List<Sample>):Candidate? {
            check()
            return runCatching {
                val code=NumericRule.compile(p.source)
                require(code.references.isNotEmpty() && keys.containsAll(code.references))
                val errors=rows.map { (code.evaluate(it.x)-it.y).abs().toDouble()/scale }
                require(errors.all { it.isFinite() && it<1e100 })
                fun rms(data:List<Double>)=sqrt(data.sumOf { it*it }/data.size)
                Candidate(p.source,code.references,rms(errors.take(training.size)),
                    if(rows.size>training.size) rms(errors.drop(training.size)) else 0.0,errors.max(),p.cost,p.declared)
            }.getOrNull()
        }
        // Select a shortlist without consulting held-out outcomes. Validation
        // can veto the entire forecast, never rescue an unsuccessful fit.
        val shortlist=proposals.distinctBy { it.source }.mapNotNull { score(it,training) }
            .sortedBy { ln(max(1e-11,it.trainError))+.03*it.cost }.take(8)
        val finalists=shortlist.mapNotNull { score(Proposal(it.source,it.cost,it.declared),training+held) }
        val best=finalists.firstOrNull()
        val contenders=finalists.filter { it.maxError<=1e-9 }
        val reference=best?.let { NumericRule.compile(it.source) }
        val usable=best!=null && best.source==shortlist.firstOrNull()?.source && best.maxError<=1e-9
        val probe=probe(keys,sorted,if(usable) contenders else finalists.take(3))
        val status=when {
            !usable -> Status.UNEXPLAINED
            probe?.reason=="Separate observationally similar formulas" && contenders.size>1 -> Status.AMBIGUOUS
            reference==null -> Status.UNEXPLAINED
            else -> Status.PREDICTIVE
        }
        return Result(status,training.size,held.size,repeats,finalists,probe,checked=checked+declared.size,
            validationOrigins=held.map { it.origin })
    }

    /** A discriminating counterfactual, never an instruction to spend or
     * touch an interface. Vary just one factor within its observed range. */
    private fun probe(keys:List<String>,rows:List<Sample>,models:List<Candidate>):Probe? {
        if(models.isEmpty()) return null
        val compiled=models.map { NumericRule.compile(it.source) }
        val known=rows.mapTo(hashSetOf()) { s -> keys.map { s.x.getValue(it).stripTrailingZeros() } }
        var best:Probe?=null
        var highest=-1.0
        for(row in rows.take(10)) for(k in keys) {
            val col=rows.map { it.x.getValue(k) }.distinct().sorted()
            val low=col.first()
            val high=col.last()
            val middle=(low+high).divide(BigDecimal.valueOf(2))
            val options=listOf(low,high,col[col.size/2],if(col.all { it.stripTrailingZeros().scale()<=0 })
                middle.setScale(0,java.math.RoundingMode.HALF_EVEN) else middle)
            for(v in options.distinct()) {
                if(v.compareTo(row.x.getValue(k))==0) continue
                val inputs=row.x+(k to v)
                val outputs=runCatching { compiled.map { it.evaluate(inputs).stripTrailingZeros() } }.getOrNull()?:continue
                val spread=(outputs.max()-outputs.min()).abs().toDouble()
                val observed=keys.map { inputs.getValue(it).stripTrailingZeros() } in known
                val rank=if(spread>1e-10) 2+ln1p(spread) else if(!observed) 1.0 else 0.0
                if(rank>highest) {
                    highest=rank
                    best=Probe(inputs,outputs.map { it.toPlainString() },k,when {
                        spread>1e-10 -> "Separate observationally similar formulas"
                        !observed -> "Check an unseen combination"
                        else -> "Repeat a controlled observation"
                    })
                }
            }
        }
        return best
    }
}
