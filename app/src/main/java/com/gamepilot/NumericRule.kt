package com.gamepilot

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/**
 * Side-effect-free formula language for local, sourced and experimental
 * mechanics. Arithmetic rounds at 34 significant digits with HALF_EVEN.
 * Comparisons return 0 or 1. Conditional branches short circuit.
 */
internal class NumericRule private constructor(val source: String, private val root: Term, val references: Set<String>) {
    fun evaluate(bindings: Map<String,BigDecimal>): BigDecimal = root.calculate(bindings)

    companion object {
        val precision: MathContext = MathContext.DECIMAL128
        private val NAME=Regex("""[\p{L}_][\p{L}\p{M}\p{N}_]*""")
        fun validName(name: String) = name.length in 1..96 && NAME.matches(name)
        fun compile(source: String): NumericRule = Parser(source).parse()
        fun decimal(raw: String): BigDecimal {
            require(raw.length in 1..128) { "Invalid number length" }
            return checked(raw.toBigDecimal(precision))
        }
        fun checked(value: BigDecimal): BigDecimal {
            require(value.scale() in -512..512 && value.precision() <= 128) { "Number exceeds supported range" }
            return value.round(precision)
        }
        private fun truth(value: Boolean) = if(value) BigDecimal.ONE else BigDecimal.ZERO
    }

    private sealed interface Term {
        val height: Int
        fun calculate(values: Map<String,BigDecimal>): BigDecimal
    }
    private data class Literal(val number: BigDecimal): Term {
        override val height=1
        override fun calculate(values: Map<String,BigDecimal>) = number
    }
    private data class Variable(val name: String): Term {
        override val height=1
        override fun calculate(values: Map<String,BigDecimal>) =
            checked(values[name] ?: error("No value for $name"))
    }
    private class Operation(val op: String, val args: List<Term>): Term {
        override val height=1+args.maxOf { it.height }
        init { require(height<=48) { "Formula tree is too deep" } }
        override fun calculate(values: Map<String,BigDecimal>): BigDecimal {
            fun read(index: Int) = args[index].calculate(values)
            val a=read(0)
            when(op) {
                "if" -> return read(if(a.signum()!=0) 1 else 2)
                "&&" -> return truth(a.signum()!=0 && read(1).signum()!=0)
                "||" -> return truth(a.signum()!=0 || read(1).signum()!=0)
                "!" -> return truth(a.signum()==0)
                "neg" -> return a.negate(precision)
                "abs" -> return a.abs(precision)
                "floor" -> return checked(a.setScale(0,RoundingMode.FLOOR))
                "ceil" -> return checked(a.setScale(0,RoundingMode.CEILING))
                "round" -> {
                    val places=if(args.size==1) 0 else read(1).intValueExact()
                    require(places in -32..32) { "Rounding scale out of range" }
                    return checked(a.setScale(places,RoundingMode.HALF_EVEN))
                }
            }
            val b=read(1)
            return checked(when(op) {
                "+" -> a.add(b,precision)
                "-" -> a.subtract(b,precision)
                "*" -> a.multiply(b,precision)
                "/" -> a.divide(b,precision)
                "%" -> a.remainder(b,precision)
                "^", "pow" -> {
                    val n=b.intValueExact()
                    require(n in -128..128) { "Exponent must be an integer from −128 to 128" }
                    if(n>=0) a.pow(n,precision) else BigDecimal.ONE.divide(a.pow(-n,precision),precision)
                }
                "<" -> truth(a<b)
                "<=" -> truth(a<=b)
                ">" -> truth(a>b)
                ">=" -> truth(a>=b)
                "==" -> truth(a.compareTo(b)==0)
                "!=" -> truth(a.compareTo(b)!=0)
                "min" -> a.min(b)
                "max" -> a.max(b)
                "clamp" -> {
                    val upper=read(2)
                    require(upper>=b) { "Inverted clamp interval" }
                    a.max(b).min(upper)
                }
                "lerp" -> a.add(b.subtract(a,precision).multiply(read(2),precision),precision)
                "curve" -> {
                    // Piecewise linear interpolation. Values outside the sampled
                    // range saturate at the nearest endpoint.
                    var left=b
                    var y=read(2)
                    var result: BigDecimal?=if(a<=left) y else null
                    for(index in 3 until args.size step 2) {
                        val right=read(index)
                        val z=read(index+1)
                        require(right>left) { "Curve breakpoints must increase" }
                        if(result==null && a<=right) {
                            val fraction=a.subtract(left,precision).divide(right.subtract(left,precision),precision)
                            result=y.add(z.subtract(y,precision).multiply(fraction,precision),precision)
                        }
                        left=right
                        y=z
                    }
                    result ?: y
                }
                else -> error("Unknown operation $op")
            })
        }
    }

    private class Parser(private val source:String) {
        private var position=0
        private val variables=linkedSetOf<String>()
        private val levels=mapOf("||" to 1,"&&" to 2,"==" to 3,"!=" to 3,
            "<=" to 4,">=" to 4,"<" to 4,">" to 4,"+" to 5,"-" to 5,
            "*" to 6,"/" to 6,"%" to 6,"^" to 7)
        private fun spaces() { while (position<source.length && source[position].isWhitespace()) position++ }
        private fun accept(s:String):Boolean {
            spaces()
            if(!source.startsWith(s,position)) return false
            position+=s.length
            return true
        }
        private fun expect(s:String) { require(accept(s)) { "Expected $s at character ${position+1}" } }

        fun parse():NumericRule {
            require(source.isNotBlank() && source.length<=4096) { "Formula must contain 1–4096 characters" }
            val root=expression(1,0)
            spaces()
            require(position==source.length) { "Unexpected symbol at character ${position+1}" }
            return NumericRule(source,root,variables.toSet())
        }

        private fun expression(minimum:Int,depth:Int):Term {
            require(depth<=48) { "Formula nesting exceeds 48" }
            var left=when {
                accept("-") -> Operation("neg",listOf(expression(7,depth+1)))
                accept("+") -> expression(7,depth+1)
                accept("!") -> Operation("!",listOf(expression(8,depth+1)))
                accept("(") -> expression(1,depth+1).also { expect(")") }
                else -> atom(depth)
            }
            while(true) {
                spaces()
                val op=levels.keys.firstOrNull { source.startsWith(it,position) } ?: break
                val level=levels.getValue(op)
                if(level<minimum) break
                position+=op.length
                val right=expression(if(op=="^") level else level+1,depth+1)
                left=Operation(op,listOf(left,right))
            }
            return left
        }

        private fun atom(depth:Int):Term {
            spaces()
            val start=position
            fun digits() {
                while(position<source.length && source[position] in '0'..'9') position++
            }
            digits()
            if(acceptDot()) digits()
            if(start!=position) return Literal(decimal(source.substring(start,position)))
            while(position<source.length && (source[position]=='_' || source[position].isLetterOrDigit() ||
                    source[position].category==CharCategory.NON_SPACING_MARK)) position++
            val name=source.substring(start,position)
            require(validName(name)) { "Expected a number or variable at character ${start+1}" }
            if(!accept("(")) {
                variables.add(name)
                return Variable(name)
            }
            val args=mutableListOf<Term>()
            do {
                require(args.size<65) { "Too many arguments" }
                args.add(expression(1,depth+1))
            } while(accept(","))
            expect(")")
            val valid=when(name) {
                "abs","floor","ceil" -> args.size==1
                "round" -> args.size in 1..2
                "min","max","pow" -> args.size==2
                "if","clamp","lerp" -> args.size==3
                "curve" -> args.size>=5 && args.size%2==1
                else -> error("Unsupported function $name")
            }
            require(valid) { "Invalid argument count for $name" }
            return Operation(name,args)
        }
        private fun acceptDot():Boolean {
            if(position>=source.length || source[position]!='.') return false
            position++
            return true
        }
    }
}
