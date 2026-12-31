package com.gamepilot

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

/**
 * Account-local observational trials. Retain the joint pre-state, not only
 * marginal deltas. An idle comparison is required at the same scene. A change
 * to the route, time regime or measured effect forces another evaluation.
 */
internal class Practice(private val account:AccountState):SQLiteOpenHelper(account.context,"practice.db",null,1) {
    private val scope=account.scope
    init { setWriteAheadLoggingEnabled(true) }
    override fun onCreate(db:SQLiteDatabase) {
        db.execSQL("""CREATE TABLE trial(scope TEXT,route TEXT,scene TEXT,at INTEGER,context TEXT,effect TEXT,control TEXT,
            PRIMARY KEY(scope,route,scene,at))""")
        db.execSQL("""CREATE TABLE finding(scope TEXT,route TEXT,scene TEXT,metric TEXT,at INTEGER,active INTEGER,record TEXT,
            PRIMARY KEY(scope,route,scene,metric,at))""")
        db.execSQL("CREATE INDEX forecasts ON finding(scope,active,route,scene)")
        db.execSQL("CREATE TABLE task(scope TEXT,route TEXT,scene TEXT,at INTEGER,PRIMARY KEY(scope,route,scene))")
    }
    override fun onUpgrade(db:SQLiteDatabase,oldVersion:Int,newVersion:Int) {
        error("Unsupported action history version $oldVersion")
    }

    private fun <T> write(block:(SQLiteDatabase)->T):T {
        val db=writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val result=block(db)
            db.setTransactionSuccessful()
            return result
        } finally { db.endTransaction() }
    }

    data class Effect(val route:String,val scene:String,val metric:String,val at:Long,val report:JSONObject) {
        val active get()=report.optBoolean("usable")
        val variables:Map<String,String> get() {
            val bindings=report.getJSONObject("bindings")
            return bindings.keys().asSequence().associateWith { bindings.getString(it) }
        }
        val limits:Map<String,WorldPlanner.Range> get() {
            val ranges=report.getJSONObject("limits")
            return ranges.keys().asSequence().associateWith { name ->
                val row=ranges.getJSONObject(name)
                WorldPlanner.Range(row.getLong("low"),row.getLong("high"))
            }
        }
        fun expression():WorldPlanner.Expression {
            require(active)
            val formula=report.rows("candidates").first().getString("rule")
            return WorldPlanner.Expression("balance+($formula)",variables+("balance" to metric))
        }
        fun projected(facts:Map<String,Long>):Long? {
            if(!active || metric !in facts || !limits.all { it.value.accepts(facts[it.key]) }) return null
            return runCatching { expression().value(facts).longValueExact() }.getOrNull()
                ?.takeIf { it>=facts.getValue(metric) }
        }
    }

    private fun values(doc:JSONObject)=doc.keys().asSequence().associateWith { doc.getLong(it) }
    private data class Trial(val at:Long,val context:Map<String,Long>,val delta:Map<String,Long>,val controls:Set<String>)
    private data class Task(val pin:String,val scene:String,val at:Long)

    fun record(route:String,scene:String,at:Long,before:JSONObject,after:JSONObject,idle:JSONObject) {
        if(scene.isBlank()) return
        val context=values(before).filter { (fact,n) -> Pursuit.valid(fact) && n in 0..1_000_000_000_000_000 }.entries
            .take(48).associate { it.key to it.value }
        val delta=context.filterKeys(after::has).mapValues { (fact,n) -> after.getLong(fact)-n }
            .filterValues { it in -1_000_000_000_000_000..1_000_000_000_000_000 }
        if(delta.isEmpty()) return
        val controls=delta.keys.filter { fact ->
            val rows=idle.optJSONObject(fact)?.rows("samples").orEmpty().filter {
                it.optBoolean("idle") && it.optString("screen")==scene && at-it.optLong("at") in 1..86400000
            }.takeLast(6)
            rows.size>=2 && rows.all { it.getLong("delta")==0L }
        }
        write { db ->
            val args=arrayOf(scope,route,scene)
            db.execSQL("INSERT OR REPLACE INTO trial VALUES(?,?,?,?,?,?,?)",arrayOf<Any>(scope,route,scene,at,
                JSONObject(context).toString(),JSONObject(delta).toString(),JSONArray(controls).toString()))
            db.execSQL("""DELETE FROM trial WHERE scope=? AND route=? AND scene=? AND at <
                (SELECT at FROM trial WHERE scope=? AND route=? AND scene=? ORDER BY at DESC LIMIT 1 OFFSET 95)""",args+args)
            // Withdraw immediately on a disagreement. A fitting job can
            // reinstate a rule only from independently checkable evidence.
            db.rawQuery("""SELECT metric,at,record FROM finding WHERE scope=? AND route=? AND scene=? AND active=1""",args).use { c ->
                val invalid=mutableListOf<String>()
                while(c.moveToNext()) {
                    val metric=c.getString(0)
                    val effect=Effect(route,scene,metric,c.getLong(1),JSONObject(c.getString(2)))
                    if(metric !in controls || metric !in delta || effect.projected(context)!=after.optLong(metric,-1))
                        invalid.add(metric)
                }
                for(metric in invalid) db.execSQL("UPDATE finding SET active=0 WHERE scope=? AND route=? AND scene=? AND metric=?",args+metric)
            }
            db.execSQL("INSERT OR REPLACE INTO task VALUES(?,?,?,?)",arrayOf<Any>(scope,route,scene,at))
        }
    }

    fun active():List<Effect> =readableDatabase.rawQuery("SELECT route,scene,metric,at,record FROM finding WHERE scope=? AND active=1",
        arrayOf(scope)).use { c ->
        buildList { while(c.moveToNext()) add(Effect(c.getString(0),c.getString(1),c.getString(2),c.getLong(3),JSONObject(c.getString(4)))) }
    }
    fun recent(pin:String):List<Effect> =readableDatabase.rawQuery("""SELECT scene,metric,at,record,active FROM finding
        WHERE scope=? AND route=? ORDER BY at DESC LIMIT 32""",arrayOf(scope,pin)).use { c ->
        buildList { while(c.moveToNext()) add(Effect(pin,c.getString(0),c.getString(1),c.getLong(2),
            JSONObject(c.getString(3)).put("usable",c.getInt(4)==1))) }
    }

    private fun infer(rows:List<Trial>,target:String,admit:()->Boolean):JSONObject? {
        val observed=rows.filter { target in it.delta }
        if(observed.size<8 || observed.none { it.delta.getValue(target)>0 }) return null
        // Every input in a theory must have been observed before the
        // action. Do not feed deltas, timestamps or a result into features.
        val keys=observed.map { it.context.keys.toSet() }.reduce { left,right -> left.intersect(right) }
            .filter { fact -> fact!=target && observed.map { it.context.getValue(fact) }.distinct().size>1 }
            .sorted()
        if(keys.isEmpty() || keys.size>MechanicInduction.MAX_INPUTS) return null
        val bindings=keys.mapIndexed { i,k -> "v"+(i+1) to k }.toMap()
        val samples=observed.map { row ->
            MechanicInduction.Sample(bindings.mapValues { row.context.getValue(it.value).toBigDecimal() },
                row.delta.getValue(target).toBigDecimal(),row.at.toString())
        }
        val result=MechanicInduction.infer(samples,admit=admit)
        val controlled=observed.count { target in it.controls }
        val usable=result.forecast!=null && controlled==observed.size && observed.all { it.delta.getValue(target)>=0 }
        val used=bindings.filterKeys { it in result.forecast?.variables.orEmpty() }
        val limits=used.values.associateWith { fact ->
            obj("low" to observed.minOf { it.context.getValue(fact) },"high" to observed.maxOf { it.context.getValue(fact) })
        }
        return MechanicEvidence.report(result).put("usable",usable).put("controls",controlled)
            .put("observations",observed.size).put("limits",JSONObject(limits)).put("inputs",JSONObject(bindings)).put("bindings",JSONObject(used))
    }

    fun advance(limit:Int=2,admit:()->Boolean={true}):Int {
        require(limit in 1..32)
        var finished=0
        repeat(limit) {
            if(!admit()) return finished
            val task=readableDatabase.rawQuery("SELECT route,scene,at FROM task WHERE scope=? ORDER BY at LIMIT 1",
                arrayOf(scope)).use { c -> if(c.moveToFirst()) Task(c.getString(0),c.getString(1),c.getLong(2)) else null }?:return finished
            val args=arrayOf(scope,task.pin,task.scene)
            val rows=readableDatabase.rawQuery("""SELECT at,context,effect,control FROM trial WHERE scope=? AND route=? AND scene=? ORDER BY at""",args)
                .use { c -> buildList {
                    while(c.moveToNext()) {
                        val controls=JSONArray(c.getString(3))
                        add(Trial(c.getLong(0),values(JSONObject(c.getString(1))),values(JSONObject(c.getString(2))),
                            (0 until controls.length()).mapTo(mutableSetOf()) { controls.getString(it) }))
                    }
                }}
            val results=rows.flatMap { it.delta.filterValues { n -> n!=0L }.keys }.distinct().mapNotNull { target ->
                if(!admit()) return finished
                infer(rows,target,admit)?.let { target to it }
            }
            write { db ->
                if(db.delete("task","scope=? AND route=? AND scene=? AND at=?",args+task.at.toString())!=1) return@write
                db.execSQL("UPDATE finding SET active=0 WHERE scope=? AND route=? AND scene=?",args)
                for((metric,data) in results) {
                    db.execSQL("INSERT OR REPLACE INTO finding VALUES(?,?,?,?,?,?,?)",arrayOf<Any>(scope,task.pin,task.scene,
                        metric,task.at,if(data.getBoolean("usable")) 1 else 0,data.toString()))
                    val where=args+metric
                    db.execSQL("""DELETE FROM finding WHERE scope=? AND route=? AND scene=? AND metric=? AND at <
                        (SELECT at FROM finding WHERE scope=? AND route=? AND scene=? AND metric=? ORDER BY at DESC LIMIT 1 OFFSET 7)""",where+where)
                }
                finished++
            }
        }
        return finished
    }
}
