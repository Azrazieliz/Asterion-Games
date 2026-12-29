package com.gamepilot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CodexTransferTest {
    private val jp = Edition(22, "JP")
    private val global = Edition(26, "Global")
    private fun record(key: String, authority: Authority = Authority.NORMALIZED) =
        CodexTransfer.Record(Domain.RULE, authority, key, "S-57", "https://example.org/rules/57",
            obj("name" to "Lunar resonance", "duration" to 3, "requires" to JSONArray(listOf("seal", "moon")),
                "unknownAttributes" to obj("polarity" to -1, "unit" to "turns")))

    private fun import(bytes: ByteArray, edition: Edition = jp) = CodexTransfer.read(bytes.inputStream(), edition)

    @Test fun crossEditionAndLocalAuthorityCannotBeImported() {
        val bytes = CodexTransfer.encode(jp, sequenceOf(record("r1")))
        assertTrue(runCatching { import(bytes, global) }.isFailure)
        for (layer in Authority.entries - CodexTransfer.portable) {
            val text = bytes.decodeToString().replace("NORMALIZED", layer.name)
            assertTrue(runCatching { import(text.toByteArray()) }.isFailure)
            assertTrue(runCatching { CodexTransfer.encode(jp, sequenceOf(record("r1", layer))) }.isFailure)
        }
    }

    @Test fun unknownFieldsRemainStructuredAndOpinionsRemainSeparate() {
        val bytes = CodexTransfer.encode(jp, sequenceOf(record("r1"), record("r1", Authority.OPINION)))
        val rows = import(bytes)
        assertEquals(listOf(Authority.NORMALIZED, Authority.OPINION), rows.map { it.authority })
        assertEquals(-1, rows.first().data.getJSONObject("unknownAttributes").getInt("polarity"))
        assertEquals("moon", rows.last().data.getJSONArray("requires").getString(1))
        assertEquals("https://example.org/rules/57", rows.first().source)
    }

    @Test fun rejectPartialBatchBeforeAnyRecordCanBePublished() {
        val bytes = CodexTransfer.encode(jp, sequenceOf(record("r1"), record("r2")))
        for ((key, bad) in listOf("version" to "", "id" to "r1", "source" to 123,
            "data" to "{}", "edition" to global.key, "authority" to "EMPIRICAL")) {
            val doc = JSONObject(bytes.decodeToString())
            doc.getJSONArray("records").getJSONObject(1).put(key, bad)
            assertTrue(key, runCatching { import(doc.toString().toByteArray()) }.isFailure)
        }
        assertTrue(runCatching { import(bytes + byteArrayOf(123, 125)) }.isFailure)
        assertTrue(runCatching { import(bytes + byteArrayOf(0)) }.isFailure)
        assertTrue(runCatching { import(bytes + byteArrayOf(-1)) }.isFailure)
        assertTrue(runCatching { import("[".repeat(5000).toByteArray()) }.isFailure)
    }

    @Test fun indexIsEditionAndRevisionScopedAndSearchableByAlias() {
        fun load(edition: Edition, rev: String, title: String): CodexIndex =
            CodexIndex.get(edition, Domain.CHARACTER, rev) {
                sequenceOf(CodexIndex.Entry("A", Authority.SOURCE, title, "v2", listOf("月光１２")))
            }
        val original = load(jp, "old", "JP lunar")
        val revised = load(jp, "new", "JP moon")
        val other = load(global, "old", "Global moon")
        assertSame(original, load(jp, "old", "unused"))
        assertEquals("JP lunar", original.search(null, "月光12 V2", 0, 10).rows.single().title)
        assertEquals(0, original.search(Authority.NORMALIZED, "月光", 0, 10).total)
        assertEquals("JP moon", revised.search(null, "moon", 0, 10).rows.single().title)
        assertEquals("Global moon", other.search(null, "moon", 0, 10).rows.single().title)
    }

    @Test fun largeSearchReturnsStableBoundedPagesAcrossRepeatedQueries() {
        val index = CodexIndex((1..30000).asSequence().map {
            CodexIndex.Entry("item$it", if (it % 3 == 0) Authority.OPINION else Authority.NORMALIZED,
                "Synthesis ${it % 17}", "patch 4", listOf("artifact $it"))
        })
        val start = System.nanoTime()
        val first = index.search(Authority.NORMALIZED, "ARTIFACT patch", 0, 24)
        val second = index.search(Authority.NORMALIZED, "artifact patch", 24, 24)
        assertEquals(20000, first.total)
        assertEquals(48, (first.rows + second.rows).map { it.key }.distinct().size)
        assertEquals(first, index.search(Authority.NORMALIZED, "patch artifact", 0, 24))
        assertEquals(0, index.search(null, "definitely missing", 0, 24).total)
        println("Four warm index scans over 30,000 records: ${(System.nanoTime() - start) / 1_000_000} ms")
    }
}
