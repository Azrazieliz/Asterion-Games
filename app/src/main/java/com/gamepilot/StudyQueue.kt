package com.gamepilot

import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject

/** Revisions with matching edition, patch, schema and subject constitute a
 * joint inquiry. Withdrawing any input also invalidates the question. */
internal class StudyQueue(private val db:SQLiteDatabase,private val edition:Edition) {
    companion object {
        fun create(db:SQLiteDatabase) {
            db.execSQL("""CREATE TABLE measurements(edition TEXT,root TEXT,url TEXT,pin TEXT,locator TEXT,
                groupKey TEXT,live INTEGER,body TEXT,PRIMARY KEY(edition,root,url,pin,locator))""")
            db.execSQL("CREATE INDEX measurementRevision ON measurements(edition,root,url,live)")
            db.execSQL("CREATE INDEX peers ON measurements(edition,groupKey,live)")
            db.execSQL("""CREATE TABLE inquiry(serial INTEGER PRIMARY KEY AUTOINCREMENT,edition TEXT,groupKey TEXT,
                metric TEXT,question TEXT,priority INTEGER,UNIQUE(edition,groupKey,metric))""")
            db.execSQL("CREATE INDEX studies ON inquiry(edition,priority,serial)")
        }
        fun advance(account:AccountState,limit:Int=3,admit:()->Boolean={true}):Int {
            require(limit in 1..16)
            if(!admit()) return 0
            return ResearchCatalog(account).use { catalog ->
                val queue=StudyQueue(catalog.writableDatabase,account.edition)
                var n=0
                while(n<limit && admit()) {
                    val job=queue.next()?:break
                    val report=queue.run(job,admit)
                    if(!admit()) break
                    GameBook.use(account.context,account.edition) publish@{ book ->
                        if(!queue.current(job)) return@publish
                        val records=report.records(book,job)
                        check(records.isNotEmpty())
                        book.applyBatch(account.context,book.prepare(records))
                        queue.done(job)
                    }
                    n++
                }
                n
            }
        }
        fun queries(book:GameBook)=book.list(Domain.EXPERIMENT,Authority.HYPOTHESIS)
            .filter { it.getJSONObject("data").optString("algorithm")==MechanicInduction.ENGINE }
    }
    private val code=edition.key
    private fun schedule(sheet:MechanicEvidence.Sheet,labels:List<String>) {
        val targets=sheet.ordered()
        for((i,metric) in targets.withIndex()) {
            val label=sheet.fields.getValue(metric)
            val name=sheet.title+" · "+label
            val lookup=EvidenceGraph.canonical(name)
            val relevance=labels.count { it.length>1 && it in lookup }*40
            val priority=relevance+(if(metric in sheet.declared) 24 else 0)+targets.size-i
            db.execSQL("""INSERT OR REPLACE INTO inquiry(edition,groupKey,metric,question,priority)
                VALUES(?,?,?,?,?)""",arrayOf<Any>(code,sheet.group,metric,name,priority))
        }
    }
    fun pending()=db.rawQuery("SELECT count(*) FROM inquiry WHERE edition=?",arrayOf(code)).use {
        it.moveToFirst(); it.getInt(0)
    }
    fun retire(root:String,address:String?) {
        val where="edition=? AND root=? AND live=1"+if(address==null) "" else " AND url=?"
        val args=if(address==null) arrayOf(code,root) else arrayOf(code,root,address)
        db.rawQuery("SELECT body FROM measurements WHERE $where GROUP BY groupKey",args).use { c ->
            while(c.moveToNext()) schedule(MechanicEvidence.decode(JSONObject(c.getString(0))),emptyList())
        }
        db.execSQL("UPDATE measurements SET live=0 WHERE $where",args)
    }
    fun append(root:String,address:String,pin:String,sheets:List<MechanicEvidence.Sheet>,priorities:List<String>) {
        for(sheet in sheets) {
            db.execSQL("""INSERT OR REPLACE INTO measurements(edition,root,url,pin,locator,groupKey,live,body)
                VALUES(?,?,?,?,?,?,1,?)""",arrayOf(code,root,address,pin,sheet.locator,sheet.group,sheet.encode().toString()))
            schedule(sheet,priorities)
        }
    }
    private data class Job(val serial:Long,val group:String,val target:String,val name:String) {
        val id="inquiry-"+digest(group+"\u0000"+target)
    }
    private data class Report(val evidence:JSONObject,val version:String,val origin:String,val model:ProcessModel?) {
        fun records(book:GameBook,job:Job):List<CodexTransfer.Record> {
            val out=mutableListOf<CodexTransfer.Record>()
            val old=book.read(Domain.MECHANISM,Authority.HYPOTHESIS,job.id)?.getJSONObject("data")
            if(model!=null) {
                val data=ProcessDocument.encode(model).put("name",job.name).put("inquiry",job.id)
                    .put("evidence",digest(evidence.toString())).put("archived",false)
                out.add(CodexTransfer.Record(Domain.MECHANISM,Authority.HYPOTHESIS,job.id,version,origin,data))
                evidence.put("model",job.id)
            } else if(old?.optString("inquiry")==job.id && !old.optBoolean("archived")) {
                old.put("name","Archived · "+job.name).put("archived",true)
                out.add(CodexTransfer.Record(Domain.MECHANISM,Authority.HYPOTHESIS,job.id,version,"Retired forecast",old))
            }
            out.add(CodexTransfer.Record(Domain.EXPERIMENT,Authority.HYPOTHESIS,job.id,version,origin,evidence))
            return out
        }
    }

    private fun next():Job?=db.rawQuery("""SELECT serial,groupKey,metric,question FROM inquiry
        WHERE edition=? ORDER BY priority DESC,serial LIMIT 1""",arrayOf(code)).use { c ->
        if(c.moveToFirst()) Job(c.getLong(0),c.getString(1),c.getString(2),c.getString(3)) else null
    }
    private fun current(job:Job)=db.rawQuery("SELECT 1 FROM inquiry WHERE edition=? AND serial=?",
        arrayOf(code,job.serial.toString())).use { it.moveToFirst() }
    private fun done(job:Job)=db.delete("inquiry","edition=? AND serial=?",arrayOf(code,job.serial.toString()))

    private fun run(job:Job,admit:()->Boolean):Report {
        val examples=mutableListOf<List<MechanicInduction.Sample>>()
        val equations=linkedSetOf<String>()
        val sources=JSONArray()
        var patch=""
        var fields=emptyMap<String,String>()
        var truncated=false
        db.rawQuery("""SELECT url,pin,body FROM measurements WHERE edition=? AND groupKey=? AND live=1
            ORDER BY url,pin,locator LIMIT 17""",arrayOf(code,job.group)).use { c ->
            while(c.moveToNext()) {
                if(!admit()) throw InterruptedException()
                if(examples.size>=16) { truncated=true; break }
                val addr=c.getString(0)
                val pin=c.getString(1)
                val sheet=MechanicEvidence.decode(JSONObject(c.getString(2)))
                check(sheet.group==job.group)
                fields=sheet.fields
                patch=sheet.patch
                val id="S"+(examples.size+1)
                sources.put(obj("id" to id,"url" to addr,"pin" to pin,"locator" to sheet.locator))
                examples.add(sheet.examples(job.target,id))
                equations.addAll(sheet.declared[job.target].orEmpty())
            }
        }
        val empty=obj("algorithm" to MechanicInduction.ENGINE,"name" to job.name,"status" to "ARCHIVED","archived" to true)
        if(examples.isEmpty()) return Report(empty,"withdrawn","All source measurements withdrawn",null)
        val rows=mutableListOf<MechanicInduction.Sample>()
        for(i in 0 until examples.maxOf { it.size }) for(block in examples) {
            if(i>=block.size) continue
            if(rows.size>=MechanicInduction.MAX_ROWS) { truncated=true; break }
            rows.add(block[i])
        }
        val result=MechanicInduction.infer(rows,equations.toList(),admit)
        val report=MechanicEvidence.report(result).put("name",job.name).put("target",job.target)
            .put("columns",JSONObject(fields)).put("sources",sources).put("sampled",truncated)
            .put("reported",JSONArray(equations)).put("group",job.group)
        val model=if(truncated) null else result.forecast?.let { MechanicEvidence.model(rows.first(),job.target,it) }
        return Report(report,patch,"Numerical evidence · "+sources.length()+" source tables",model)
    }
}
