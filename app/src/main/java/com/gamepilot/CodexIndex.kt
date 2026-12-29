package com.gamepilot

import java.text.Normalizer
import java.util.Locale

/** Compact read-only metadata, never the full record or an account snapshot. */
internal class CodexIndex(entries: Sequence<Entry>) {
    data class Entry(val key: String, val authority: Authority, val title: String, val version: String,
                     val aliases: List<String>) {
        val searchable = normalize((listOf(key, title, version) + aliases).joinToString(" "))
    }
    data class Page(val total: Int, val rows: List<Entry>)
    private val rows = entries.sortedWith(compareBy<Entry> { it.title.lowercase(Locale.ROOT) }
        .thenBy { it.key }.thenBy { it.authority }).toList()
    val weight = rows.sumOf { 128L + 4L * it.searchable.length }

    fun search(filter: Authority?, query: String, start: Int, size: Int): Page {
        require(start >= 0 && size in 1..256)
        val tokens = normalize(query).split(' ').filter(String::isNotBlank).distinct()
        val hits = ArrayList<Entry>(size)
        var count = 0
        for (row in rows) {
            if (filter != null && filter != row.authority) continue
            if (tokens.any { it !in row.searchable }) continue
            if (count++ >= start && hits.size < size) hits.add(row)
        }
        return Page(count, hits)
    }

    companion object {
        private fun normalize(s: String) = Normalizer.normalize(s, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        private data class Scope(val edition: Edition, val domain: Domain, val revision: String)
        private val recent = LinkedHashMap<Scope, CodexIndex>(8, 0.75f, true)
        private const val CACHE_BYTES = 8 * 1024 * 1024L
        fun get(edition: Edition, domain: Domain, revision: String, load: () -> Sequence<Entry>): CodexIndex {
            val scope = Scope(edition, domain, revision)
            synchronized(recent) { recent[scope]?.let { return it } }
            val index = CodexIndex(load())
            if (index.weight <= CACHE_BYTES) synchronized(recent) {
                recent[scope] = index
                while (recent.size > 12 || recent.values.sumOf { it.weight } > CACHE_BYTES)
                    recent.remove(recent.keys.first())
            }
            return index
        }
    }
}

internal fun GameBook.search(domain: Domain, filter: Authority?, query: String, offset: Int, size: Int): CodexIndex.Page =
    CodexIndex.get(edition, domain, revision) {
        Authority.entries.asSequence().flatMap { authority ->
            list(domain, authority).map { record ->
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val key = record.getString("key")
                val data = record.getJSONObject("data")
                val title = data.optString("name").ifBlank { data.optString("title").ifBlank { key } }
                val aliases = data.optJSONArray("aliases")
                val names = if (aliases == null) emptyList() else (0 until aliases.length()).mapNotNull { i ->
                    when (val alias = aliases.get(i)) {
                        is String -> alias
                        is org.json.JSONObject -> alias.optString("name")
                        else -> null
                    }
                }
                CodexIndex.Entry(key, authority, title, record.getString("version"), names)
            }
        }
    }.search(filter, query, offset, size)
