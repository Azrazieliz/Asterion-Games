package com.gamepilot

import android.content.Context
import com.asterion.control.NativeControlKernel
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

internal fun obj(vararg pairs: Pair<String, Any?>) = JSONObject().apply {
    pairs.forEach { (k,v) -> put(k,v) }
}
internal fun JSONObject.rows(key:String): List<JSONObject> {
    val a = optJSONArray(key) ?: return emptyList()
    return List(a.length()) { a.getJSONObject(it) }
}
internal fun JSONObject.words(key:String):List<String> {
    val a = optJSONArray(key) ?: return emptyList()
    return List(a.length()) { a.getString(it) }
}
internal fun digest(value:String) = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

internal object Kernel {
    @Volatile var loaded=false; private set
    fun request(op:String, body:JSONObject = JSONObject()):JSONObject {
        val raw = try { NativeControlKernel.invoke(body.put("operation",op).toString()) }
        catch (e: LinkageError) { throw IllegalStateException("Native runtime unavailable",e) }
        val answer = JSONObject(requireNotNull(raw))
        loaded=true
        check(answer.getBoolean("ok")) { answer.optString("error") }
        return answer.getJSONObject("result")
    }

    fun inferScaling(samples:List<Pair<Long,Long>>):JSONObject {
        require(samples.map { it.first }.distinct().size >= 2)
        return request("reasoning.solve_linear",obj(
            "matrix" to JSONArray(samples.map { listOf(it.first,1) }),
            "rhs" to JSONArray(samples.map { it.second })))
    }
}

internal enum class Authority { SOURCE, NORMALIZED, HYPOTHESIS, EMPIRICAL, SIMULATION, STRATEGY, OPINION, DESIGN, IMPLEMENTATION }
internal enum class Domain {
    EDITION, CHARACTER, SKILL, ITEM, ENCOUNTER, RULE, SYSTEM, WORLD, STORY,
    ECONOMY, ACTIVITY, EVENT, INTERFACE, EXPERIMENT, TEAM, ANNOUNCEMENT, SCENARIO, MECHANISM
}
internal data class Edition(val id:Int,val server:String) {
    val game = when(id) { 22,26 -> "ShoujoKaisen"; -1 -> "NoWorld"; else -> "Game$id" }
    val key = "$game.$server"
    init {
        require(id > 0 || id == -1)
        require(server.matches(Regex("[A-Za-z0-9][A-Za-z0-9-]{0,31}"))) { "Invalid edition code" }
        require(when(id) { 22 -> server=="JP"; 26 -> server=="Global"; -1 -> server=="Original"; else -> server!="Original" })
    }
    companion object {
        fun of(c:Context,profile:GameProfile) = Edition(profile.gameId,when(profile.gameId) {
            -1 -> "Original"
            22,26 -> GameAccounts.region(profile.gameId)
            else -> profile.editionCode.ifBlank {
                if(c.getSharedPreferences("editions",0).getBoolean("jp${profile.gameId}",false)) "JP" else "Unknown"
            }
        })
    }
}

internal class GameBook private constructor(val edition:Edition, private val handle:Long) {
    private fun send(method:String, body:JSONObject=JSONObject()) = Kernel.request("foundation.package.request",
        obj("handle" to handle,"request" to body.put("method",method)))
    private var state = send("inspect")
    val revision get() = state.getString("revision")
    private val objects get() = state.getJSONObject("manifest").getJSONObject("objects")
    private fun commit(method:String, body:JSONObject) {
        val receipt = send(method,body.put("expected",revision))
        state = send("inspect")
        check(revision == receipt.getString("revision"))
    }
    private fun prefix(domain:Domain,authority:Authority) = "${edition.server}_${domain.name}_${authority.name}_"
    private fun name(domain:Domain,authority:Authority,key:String) = prefix(domain,authority)+digest(key)
    private fun value(id:String) = send("object",obj("id" to id)).getJSONObject("value")
    fun read(domain:Domain,authority:Authority,key:String):JSONObject? =
        name(domain,authority,key).takeIf { objects.has(it) }?.let(::value)

    fun list(domain:Domain,authority:Authority):Sequence<JSONObject> =
        objects.keys().asSequence().filter { it.startsWith(prefix(domain,authority)) }.map(::value)

    fun publish(domain:Domain,authority:Authority,key:String,version:String,source:String,data:JSONObject):Boolean {
        require(key.isNotBlank() && version.isNotBlank() && source.isNotBlank())
        if(domain==Domain.MECHANISM) ProcessDocument.validate(authority,data)
        val id = name(domain,authority,key)
        val old = if(objects.has(id)) value(id) else null
        val content = obj("edition" to edition.key,"key" to key,"version" to version,
            "domain" to domain.name,"authority" to authority.name,"source" to source,"data" to data)
        if(old?.optString("fingerprint")==digest(content.toString())) return false
        content.put("fingerprint",digest(content.toString())).put("recorded",System.currentTimeMillis())
            .put("parent",revision)
        val row = obj("id" to id,"value" to content)
        if(old==null) row.put("type","core:data").put("refs",JSONArray()).put("authority","editable")
        commit("author",obj((if(old==null) "objects" else "edits") to JSONArray().put(row)))
        return true
    }

    data class Batch(val editionKey: String, val revision: String, val additions: JSONArray,
                     val edits: JSONArray, val activities: Set<String>, val unchanged: Int) {
        val changed get() = additions.length() + edits.length()
    }

    fun prepare(records: List<CodexTransfer.Record>): Batch {
        require(records.size in 1..CodexTransfer.CAPACITY)
        val additions = JSONArray()
        val edits = JSONArray()
        val activities = mutableSetOf<String>()
        val seen = mutableSetOf<String>()
        var unchanged = 0
        for ((domain, authority, key, version, source, data) in records) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            require(authority in CodexTransfer.portable && key.isNotBlank() && version.isNotBlank() && source.isNotBlank())
            if(domain==Domain.MECHANISM) ProcessDocument.validate(authority,data)
            val id = name(domain, authority, key)
            require(seen.add(id)) { "Duplicate record $key" }
            val existing = read(domain, authority, key)
            val content = obj("edition" to edition.key, "key" to key, "version" to version,
                "domain" to domain.name, "authority" to authority.name, "source" to source, "data" to data)
            val fingerprint = digest(content.toString())
            if (existing?.optString("fingerprint") == fingerprint) {
                unchanged++
                continue
            }
            if (domain == Domain.ACTIVITY && authority == Authority.NORMALIZED) activities.add(key)
            content.put("fingerprint", fingerprint).put("recorded", System.currentTimeMillis()).put("parent", revision)
            val row = obj("id" to id, "value" to content)
            if (existing == null) additions.put(row.put("type", "core:data").put("refs", JSONArray())
                .put("authority", "editable")) else edits.put(row)
        }
        return Batch(edition.key, revision, additions, edits, activities, unchanged)
    }

    private fun repairPins(context: Context) {
        val store = context.getSharedPreferences("official." + edition.key, 0)
        val pending = store.getStringSet("pendingActivityPins", null) ?: return
        val edit = store.edit()
        pending.forEach { key ->
            val row = read(Domain.ACTIVITY, Authority.NORMALIZED, key)
            if (row == null) edit.remove("activity.$key")
            else edit.putString("activity.$key", row.getString("fingerprint"))
        }
        check(edit.remove("pendingActivityPins").commit())
    }

    fun applyBatch(context: Context, batch: Batch): Int {
        check(batch.editionKey == edition.key && batch.revision == revision) { "Records changed during review. Reopen the import." }
        if (batch.changed == 0) return 0
        // Suspend old authorizations before applying replacements. After interruption
        // the next open rebuilds these pins from the actual committed revision.
        if (batch.activities.isNotEmpty()) {
            val edit = context.getSharedPreferences("official." + edition.key, 0).edit()
            batch.activities.forEach { edit.remove("activity.$it") }
            check(edit.putStringSet("pendingActivityPins", batch.activities).commit())
        }
        commit("author", obj("objects" to batch.additions, "edits" to batch.edits))
        repairPins(context)
        return batch.changed
    }

    // Only host-generated syntax enters compileAdd. Received values are operands.
    fun calculate(expression:String, inputs:Map<String,Long>):Long {
        require(expression.matches(Regex("[a-zA-Z0-9_ +*/%()\\-]+")) && !expression.contains("//") && !expression.contains("/*"))
        val keys = inputs.keys.sorted()
        require(keys.all { it.matches(Regex("[a-zA-Z][a-zA-Z0-9_]*")) })
        val params = keys.joinToString(",") { "$it:int" }
        val operator = "f"+digest("$params=$expression")
        if(!objects.has(operator)) {
            val source = "asterion 2; package ${edition.game} intelligence; export fn $operator($params) -> int = $expression;"
            commit("compileAdd",obj("source" to source))
        }
        val result = send("run",obj("entry" to "${edition.game}/$operator","inputs" to JSONObject(inputs)))
        return result.getLong("result")
    }

    companion object {
        private val locks = ConcurrentHashMap<String,Any>()
        fun <T> use(c:Context,edition:Edition,block:(GameBook)->T):T =
            synchronized(locks.getOrPut(edition.game){ Any() }) {
                val path = File(c.filesDir,"knowledge/${edition.game}.asterion")
                path.parentFile!!.mkdirs()
                val options = obj("compute" to true,"edit" to true,"presentation" to false)
                if(!path.exists()) options.put("create",obj("id" to edition.game))
                val handle = Kernel.request("foundation.package.open",obj("path" to path.path,"options" to options)).getLong("handle")
                try {
                    val book = GameBook(edition, handle)
                    book.repairPins(c)
                    block(book)
                }
                finally { Kernel.request("foundation.package.close",obj("handle" to handle)) }
            }
    }
}
