package com.gamepilot

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject

/** Edition-indexed crawl frontier and revision history. Reconciliation is a
 * durable outbox. A crash between SQLite and native publication replays the
 * same revision instead of losing or double counting it. */
internal class ResearchCatalog(private val account:AccountState):
    SQLiteOpenHelper(account.context,"codex_evidence.db",null,2) {
    private val edition=account.edition.key
    init { setWriteAheadLoggingEnabled(true) }
    override fun onCreate(db:SQLiteDatabase) {
        db.execSQL("""CREATE TABLE page(edition TEXT,root TEXT,url TEXT,parent TEXT,topic TEXT,priority INTEGER,depth INTEGER,
            due INTEGER,lease INTEGER DEFAULT 0,etag TEXT DEFAULT '',pin TEXT DEFAULT '',failures INTEGER DEFAULT 0,
            reason TEXT DEFAULT '',PRIMARY KEY(edition,root,url))""")
        db.execSQL("CREATE INDEX ready ON page(edition,root,due,lease,priority)")
        db.execSQL("""CREATE TABLE evidence(edition TEXT,root TEXT,url TEXT,pin TEXT,id TEXT,entity TEXT,subject TEXT,domain TEXT,
            category TEXT,patch TEXT,live INTEGER,opinion INTEGER,content TEXT,PRIMARY KEY(edition,id))""")
        db.execSQL("CREATE INDEX revision ON evidence(edition,root,url,live)")
        db.execSQL("CREATE INDEX subject ON evidence(edition,entity,live)")
        db.execSQL("CREATE INDEX topic ON evidence(edition,domain,category,patch,live)")
        db.execSQL("CREATE TABLE names(edition TEXT,name TEXT,id TEXT,entity TEXT,PRIMARY KEY(edition,name,id))")
        db.execSQL("CREATE INDEX mentions ON names(edition,entity)")
        db.execSQL("""CREATE TABLE dirty(edition TEXT,entity TEXT,serial INTEGER PRIMARY KEY AUTOINCREMENT,UNIQUE(edition,entity))""")
        db.execSQL("""CREATE TABLE question(edition TEXT,entity TEXT,subject TEXT,request TEXT,priority INTEGER,version TEXT,
            PRIMARY KEY(edition,entity,request))""")
        db.execSQL("CREATE INDEX urgency ON question(edition,priority)")
        StudyQueue.create(db)
    }
    override fun onUpgrade(db:SQLiteDatabase,oldVersion:Int,newVersion:Int) {
        require(oldVersion==1 && newVersion==2)
        StudyQueue.create(db)
    }

    data class Work(val root:String,val url:String,val parent:String,val depth:Int,val tag:String,val pin:String,val attempts:Int)
    data class Question(val subject:String,val request:String,val version:String,val priority:Int)
    data class Progress(val pending:Long,val completed:Long,val failures:Long,val fragments:Long,val waiting:Long)
    private fun <T> transaction(action:(SQLiteDatabase)->T):T {
        val db=writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val result=action(db)
            db.setTransactionSuccessful()
            return result
        } finally { db.endTransaction() }
    }
    private fun count(query:String,vararg args:String)=readableDatabase.rawQuery(query,arrayOf(edition,*args)).use {
        it.moveToFirst(); it.getLong(0)
    }
    fun progress()=Progress(
        count("SELECT count(*) FROM page WHERE edition=? AND pin=''"),
        count("SELECT count(*) FROM page WHERE edition=? AND pin<>''"),
        count("SELECT count(*) FROM page WHERE edition=? AND failures>0"),
        count("SELECT count(*) FROM evidence WHERE edition=? AND live=1"),
        count("SELECT count(*) FROM dirty WHERE edition=?"))
    fun questions(limit:Int=48):List<Question> {
        require(limit in 1..512)
        return readableDatabase.rawQuery("SELECT subject,request,version,priority FROM question WHERE edition=? ORDER BY priority DESC,subject,request LIMIT ?",
            arrayOf(edition,limit.toString())).use { c -> buildList {
            while(c.moveToNext()) add(Question(c.getString(0),c.getString(1),c.getString(2),c.getInt(3)))
        } }
    }
    fun next(root:String,now:Long):Work?=transaction { db ->
        val job=db.rawQuery("""SELECT url,parent,depth,etag,pin,failures FROM page WHERE edition=? AND root=? AND due<=? AND lease<=?
             ORDER BY priority DESC,failures ASC,due ASC,depth ASC,url ASC LIMIT 1""",arrayOf(edition,root,"$now","$now")).use { c ->
            if(!c.moveToFirst()) null else Work(root,c.getString(0),c.getString(1),c.getInt(2),c.getString(3),c.getString(4),c.getInt(5))
        }?:return@transaction null
        db.execSQL("UPDATE page SET lease=? WHERE edition=? AND root=? AND url=?",arrayOf<Any>(now+180000,edition,root,job.url))
        job
    }
    fun retry(work:Work,reason:String,at:Long) {
        writableDatabase.execSQL("UPDATE page SET lease=0,failures=failures+1,reason=?,due=? WHERE edition=? AND root=? AND url=?",
            arrayOf<Any>(reason.take(200),at,edition,work.root,work.url))
    }
    fun unchanged(work:Work,next:Long) {
        writableDatabase.execSQL("UPDATE page SET lease=0,failures=0,reason='',due=? WHERE edition=? AND root=? AND url=?",
            arrayOf<Any>(next,edition,work.root,work.url))
    }
    private fun mark(db:SQLiteDatabase,id:String) {
        db.execSQL("INSERT OR REPLACE INTO dirty(edition,entity) VALUES(?,?)",arrayOf(edition,id))
    }
    private fun retire(db:SQLiteDatabase,root:String,address:String?) {
        StudyQueue(db,account.edition).retire(root,address)
        val where="edition=? AND root=? AND live=1"+if(address==null) "" else " AND url=?"
        val args=if(address==null) arrayOf(edition,root) else arrayOf(edition,root,address)
        val changed=db.rawQuery("SELECT DISTINCT entity FROM evidence WHERE $where",args).use { c ->
            buildList { while(c.moveToNext()) add(c.getString(0)) }
        }
        db.execSQL("UPDATE evidence SET live=0 WHERE $where",args)
        for(id in changed) {
            mark(db,id)
            db.execSQL("""INSERT OR REPLACE INTO dirty(edition,entity)
                SELECT DISTINCT edition,entity FROM names WHERE edition=? AND name IN
                (SELECT name FROM names WHERE edition=? AND entity=?)""",arrayOf(edition,edition,id))
        }
    }

    fun stop(root:String)=transaction { db ->
        retire(db,root,null)
        db.execSQL("DELETE FROM page WHERE edition=? AND root=?",arrayOf(edition,root))
    }

    /** Evidence and discovered links become visible together. Raw evidence
     * remains available after withdrawal. Only current revisions are merged. */
    fun accept(root:String,address:String,pin:String,sources:List<EvidenceGraph.Source>,links:List<ResearchExtract.Link>,
               parent:Work?,tag:String,now:Long,priorities:List<String>,sheets:List<MechanicEvidence.Sheet> = emptyList()) {
        require(sources.all { it.root==root && it.address==address && it.pin==pin })
        val depth=parent?.depth?:0
        val topics=priorities.map(EvidenceGraph::canonical).filter { it.length>=2 }.distinct().take(80)
        transaction { db ->
            retire(db,root,address)
            StudyQueue(db,account.edition).append(root,address,pin,sheets,topics)
            val linked=linkedSetOf<String>()
            for(s in sources) {
                if(Thread.currentThread().isInterrupted) throw InterruptedException()
                val category=EvidenceGraph.canonical(s.claim.category)
                db.execSQL("""INSERT OR REPLACE INTO evidence(edition,root,url,pin,id,entity,subject,domain,category,patch,live,opinion,content)
                    VALUES(?,?,?,?,?,?,?,?,?,?,1,?,?)""",arrayOf<Any>(edition,root,address,pin,s.evidenceId,s.identity,
                    s.name,s.domain.name,category,s.version,if(s.claim.opinion) 1 else 0,s.stored().toString()))
                mark(db,s.identity)
                if(!s.claim.opinion) for(name in (s.claim.aliases.map(EvidenceGraph::canonical)+s.name).distinct()) {
                    db.execSQL("INSERT OR IGNORE INTO names(edition,name,id,entity) VALUES(?,?,?,?)",arrayOf(edition,name,s.evidenceId,s.identity))
                    linked.add(name)
                }
            }
            for(name in linked) db.execSQL("""INSERT OR IGNORE INTO dirty(edition,entity)
                SELECT DISTINCT edition,entity FROM names WHERE edition=? AND name=?""",arrayOf(edition,name))
            if(parent!=null) db.execSQL("""UPDATE page SET lease=0,failures=0,reason='',etag=?,pin=?,due=? WHERE edition=? AND root=? AND url=?""",
                arrayOf<Any>(tag,pin,now+86400000L,edition,root,address))
            val free=(4096-count("SELECT count(*) FROM page WHERE edition=? AND root=?",root)).coerceAtLeast(0)
            if(depth<6 && free>0) {
                val ranked=links.asSequence().filter { it.url!=address && it.url!=root && ResearchExtract.local(root,it.url)==it.url }
                    .map { link ->
                        val label=EvidenceGraph.canonical(link.label+" "+link.url+" "+link.relatedTo)
                        val match=topics.count { it in label }
                        link to (match*50+if(link.label.isEmpty()) 0 else 5)
                    }.sortedByDescending { it.second }.take(free.toInt())
                for((link,score) in ranked) {
                    db.execSQL("""INSERT OR IGNORE INTO page(edition,root,url,parent,topic,priority,depth,due)
                        VALUES(?,?,?,?,?,?,?,?)""",arrayOf<Any>(edition,root,link.url,address,link.label,score-depth,depth+1,now))
                }
            }
        }
    }

    fun prioritize(labels:List<String>) {
        if(labels.isEmpty()) return
        val components=labels.map(EvidenceGraph::canonical).filter { it.length>1 }.distinct().take(48)
        transaction { db ->
            val rows=db.rawQuery("SELECT rowid,topic,url,depth FROM page WHERE edition=? AND pin=''",arrayOf(edition)).use { c ->
                buildList { while(c.moveToNext()) {
                    val text=EvidenceGraph.canonical(c.getString(1)+" "+c.getString(2))
                    val score=components.count { it in text }
                    if(score>0) add(c.getLong(0) to (score*50+5-c.getInt(3)))
                } }
            }
            for((id,score) in rows) db.execSQL("UPDATE page SET priority=? WHERE rowid=?",arrayOf<Any>(score,id))
        }
    }

    private fun claims(sql:String,args:Array<String>):List<EvidenceGraph.Source> =
        readableDatabase.rawQuery(sql,args).use { c ->
            buildList { while(c.moveToNext()) add(EvidenceGraph.source(JSONObject(c.getString(0)),c.getInt(1)==1)) }
        }

    private fun links(keys:Set<String>,version:String):Map<String,Set<String>> {
        val result=mutableMapOf<String,Set<String>>()
        for(name in keys.take(96)) {
            readableDatabase.rawQuery("""SELECT DISTINCT e.entity FROM names n JOIN evidence e ON e.id=n.id AND e.edition=n.edition
                WHERE n.edition=? AND n.name=? AND e.live=1 AND e.patch=? LIMIT 2""",arrayOf(edition,name,version)).use { c ->
                result[name]=buildSet { while(c.moveToNext()) add(c.getString(0)) }
            }
        }
        return result
    }

    private data class Update(val serial:Long,val entity:String,val source:EvidenceGraph.Source,
                              val merged:EvidenceGraph.Entity?,val records:List<CodexTransfer.Record>)
    private fun update(serial:Long,id:String):Update? {
        val base=claims("SELECT content,live FROM evidence WHERE edition=? AND entity=? ORDER BY live DESC,id LIMIT 128",arrayOf(edition,id))
        val s=base.firstOrNull { !it.claim.opinion }?:base.firstOrNull()?:return null
        val aliases=claims("""SELECT DISTINCT e.content,e.live FROM evidence e JOIN names n ON n.edition=e.edition AND n.id=e.id
            WHERE e.edition=? AND e.live=1 AND n.name IN (SELECT name FROM names WHERE edition=? AND entity=?) LIMIT 192""",
            arrayOf(edition,edition,id))
        val schema=claims("SELECT content,live FROM evidence WHERE edition=? AND domain=? AND category=? AND patch=? AND live=1 LIMIT 128",
            arrayOf(edition,s.domain.name,EvidenceGraph.canonical(s.claim.category),s.version))
        val names=base.filter { it.active }.flatMap { it.claim.fields.values }.flatMap { it.split(Regex("""[,;、|]""")) }
            .map(EvidenceGraph::canonical).filter { it.length in 1..128 }.toSet()
        val merged=EvidenceGraph.reconcile(s,base+aliases,EvidenceGraph.schema(schema),links(names,s.version))
        val records=base.filter { it.active }.map { raw ->
            val layer=if(raw.claim.opinion) Authority.OPINION else Authority.SOURCE
            CodexTransfer.Record(raw.domain,layer,"fragment-"+raw.evidenceId,raw.version,raw.address,raw.stored())
        }.toMutableList()
        if(merged!=null || base.any { !it.claim.opinion }) {
            val page=merged?.page()?:obj("name" to s.claim.subject,"archived" to true,
                "complete" to false,"reason" to "No current source fragments")
            records+=CodexTransfer.Record(s.domain,Authority.NORMALIZED,"entity-"+id,s.version,
                "Edition evidence index",page)
        }
        return Update(serial,id,s,merged,records)
    }

    fun publish(book:GameBook,max:Int=24,admit:()->Boolean={true}):Int {
        require(book.edition==account.edition && max in 1..64)
        val jobs=readableDatabase.rawQuery("SELECT serial,entity FROM dirty WHERE edition=? ORDER BY serial LIMIT ?",
            arrayOf(edition,max.toString())).use { c -> buildList { while(c.moveToNext()) add(c.getLong(0) to c.getString(1)) } }
        val updates=mutableListOf<Update>()
        var count=0
        var bytes=0
        for((serial,id) in jobs) {
            if(!admit()) break
            val change=update(serial,id)?:continue
            val size=change.records.sumOf { it.data.toString().length }
            if(updates.isNotEmpty() && (count+change.records.size>CodexTransfer.CAPACITY || bytes+size>768*1024)) break
            count+=change.records.size
            bytes+=size
            updates.add(change)
        }
        if(updates.isEmpty()) return 0
        val records=updates.flatMap { it.records }
        if(records.isNotEmpty()) book.applyBatch(account.context,book.prepare(records))
        transaction { db ->
            for(job in updates) {
                val claimed=db.delete("dirty","serial=? AND edition=?",arrayOf(job.serial.toString(),edition))
                if(claimed!=1) continue
                db.delete("question","edition=? AND entity=?",arrayOf(edition,job.entity))
                for(question in job.merged?.questions.orEmpty().take(80)) {
                    val priority=if(question.startsWith("Resolve")) 3 else if(question.startsWith("Find")) 2 else 1
                    db.execSQL("INSERT OR REPLACE INTO question VALUES(?,?,?,?,?,?)",
                        arrayOf<Any>(edition,job.entity,job.source.claim.subject,question,priority,job.source.version))
                }
            }
        }
        return updates.size
    }
}
