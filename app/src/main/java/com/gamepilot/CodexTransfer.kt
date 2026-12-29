package com.gamepilot

import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

/** Transport only. Gameplay receipts, personal inventory, compiled code and
 * experimental conclusions never acquire authority through a document. */
internal object CodexTransfer {
    const val CAPACITY = 4096 // WP09 author transaction limit, including edits.
    const val MAX_BYTES = 8 * 1024 * 1024
    val portable = setOf(Authority.SOURCE, Authority.NORMALIZED, Authority.HYPOTHESIS, Authority.OPINION, Authority.DESIGN)
    data class Record(val domain: Domain, val authority: Authority, val key: String, val version: String,
                      val source: String, val data: JSONObject) {
        fun document() = obj("domain" to domain.name, "authority" to authority.name, "id" to key,
            "source" to source, "version" to version, "data" to data)
    }

    private fun JSONObject.required(key: String) = (opt(key) as? String)?.takeIf {
        it.isNotBlank() && it == it.trim() && '\u0000' !in it
    } ?: error("Missing or invalid $key")

    fun read(input: InputStream, edition: Edition): List<Record> {
        val buffer = ByteArrayOutputStream()
        val block = ByteArray(16384)
        while (true) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val n = input.read(block)
            if (n < 0) break
            require(buffer.size() + n <= MAX_BYTES) { "Split this import into files up to 8 MiB each" }
            buffer.write(block, 0, n)
        }
        val text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(buffer.toByteArray())).toString()
        // Reject excessive nesting before the platform's recursive JSON parser.
        var depth = 0
        var quote = false
        var escaped = false
        for (c in text) {
            when {
                escaped -> escaped = false
                quote && c == '\\' -> escaped = true
                c == '"' -> quote = !quote
                quote -> Unit
                c == '{' || c == '[' -> require(++depth <= 64) { "Record nesting exceeds 64 levels" }
                c == '}' || c == ']' -> require(--depth >= 0)
                c == '/' || c == '#' || c == '\'' -> error("Use standard JSON without comments")
            }
        }
        require(depth == 0 && !quote && '\u0000' !in text) { "Incomplete document" }
        val parser = JSONTokener(text)
        val doc = parser.nextValue() as? JSONObject ?: error("Expected an edition document")
        require(parser.nextClean() == '\u0000') { "Unexpected content after document" }
        require(doc.required("edition") == edition.key) { "Select the matching game and edition" }
        val records = doc.getJSONArray("records")
        require(records.length() in 1..CAPACITY) { "Import between 1 and $CAPACITY records per transaction" }
        val seen = mutableSetOf<Triple<Domain, Authority, String>>()
        return List(records.length()) { i ->
            val row = records.getJSONObject(i)
            val domain = Domain.valueOf(row.required("domain"))
            val layer = Authority.valueOf(row.required("authority"))
            require(layer in portable) { "Record ${i+1} requests a local-only authority" }
            if (row.has("edition")) require(row.required("edition") == edition.key) { "Mixed editions" }
            val key = row.required("id")
            require(seen.add(Triple(domain, layer, key))) { "Duplicate record $key in $domain / $layer" }
            Record(domain, layer, key, row.required("version"), row.required("source"), row.getJSONObject("data"))
        }
    }

    fun encode(edition: Edition, records: Sequence<Record>): ByteArray {
        val out = ByteArrayOutputStream()
        fun append(value: String) {
            val bytes = value.toByteArray()
            require(out.size() + bytes.size <= MAX_BYTES) { "Select a smaller set for this export" }
            out.write(bytes)
        }
        append("{\"edition\":" + JSONObject.quote(edition.key) + ",\"records\":[")
        var count = 0
        records.forEach { row ->
            require(row.authority in portable && count < CAPACITY)
            if (count++ > 0) append(",")
            append(row.document().toString())
        }
        check(count > 0) { "No portable records in this selection" }
        append("]}")
        return out.toByteArray()
    }
}
