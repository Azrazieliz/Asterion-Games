package com.gamepilot

import org.junit.Assert.*
import org.junit.Test

class ResearchGeneralizationTest {
    private val page="""<!doctype html><html lang="ja"><title>航路</title>
        <main><h1>Characters</h1><p>Patch 8.4</p>
        <table><caption>Characters</caption>
        <tr><th>Handle</th><th>Drag</th><th>Weave</th><th>Tier</th></tr>
        <tr><td>Oriel</td><td>7</td><td>Cloud</td><td>S</td></tr>
        <tr><td>Elo</td><td>9</td><td>Foam</td><td>D</td></tr></table>
        <h2>Oriel</h2><p>Oriel needs 3 kites.</p>
        <article><h3>Cloud</h3><dl><dt>素材</dt><dd>霧</dd></dl><img src="/a.png" alt="Cloud"></article>
        <a href="/wind">Wind</a><a href="https://other.example/ships">Other</a>
        <a href="/wind?token=bad">private</a><a href="/wind#more">More</a></main></html>"""
    private val address="https://pilot.example/season"
    private val second="""{"version":"8.4","characters":[{"name":"Oriel","drag":7.0,"weave":"Rain","tier":"S"},
        {"name":"Mê","drag":6,"weave":"Blizzard","tier":"A"}]}"""
    private fun source(url:String,claim:ResearchExtract.Claim,patch:String="8.4")=
        EvidenceGraph.Source(url,url,digest(url),patch,claim)

    @Test fun unseenPageStructuresProseAndConflictingPatchesKeepProvenance() {
        val html=ResearchExtract.extract(page,address)
        assertEquals("ja",html.language)
        assertEquals("8.4",html.version)
        assertEquals(listOf("https://pilot.example/wind"),html.links.map { it.url })
        assertTrue(html.claims.any { it.fields["needs"]=="3 kites" })
        assertTrue(html.claims.any { it.art=="https://pilot.example/a.png" })
        val raw=html.claims.single { it.subject=="Oriel" && it.fields.containsKey("Drag") }
        val a=source(address,raw)
        val link="https://branch.other.test/v1"
        val json=ResearchExtract.extract(second,link)
        val b=source(link,json.claims.first { it.subject=="Oriel" })
        val same=source("https://a.pilot.example/other",raw)
        val older=source("https://archives.test/old",raw.copy(fields=mapOf("drag" to "54")),"7.8")
        val rumor=source("https://rumors.test/v1",raw.copy(fields=mapOf("drag" to "15"),opinion=true))
        val one=EvidenceGraph.reconcile(a,listOf(a,same))!!
        assertFalse(one.fields.single { it.key=="drag" }.supported)
        val result=EvidenceGraph.reconcile(a,listOf(a,b,same,older,rumor),setOf("texture"))!!
        assertEquals(Domain.CHARACTER,result.domain)
        assertTrue(result.fields.single { it.key=="drag" }.supported)
        assertTrue(result.fields.single { it.key=="weave" }.conflict)
        assertTrue(result.fields.single { it.key=="texture" }.missing)
        assertFalse(result.fields.any { it.key=="tier" })
        assertEquals(3,result.references.size)
        val properties=result.page().getJSONObject("properties")
        assertFalse(properties.has("weave"))
        assertEquals(7,properties.getInt("drag"))
        assertNull(EvidenceGraph.reconcile(a,listOf(a.copy(active=false))))
    }

    @Test fun robotsAndDocumentDepthAreEnforcedBeforeTraversal() {
        val robots=CrawlPolicy("User-agent: *\nDisallow: /\nUser-agent: AsterionGames\nDisallow: /vault*\nAllow: /vault/press$\nCrawl-delay: 5")
        assertEquals(5L,robots.delaySeconds)
        assertTrue(robots.permits("https://a.test/vault/press"))
        assertFalse(robots.permits("https://a.test/vault/press/secret"))
        assertFalse(robots.permits("https://a.test/logout"))
        assertTrue(robots.permits("https://a.test/news"))
        assertNull(ResearchExtract.local(address,"//evil.example/data"))
        assertNull(ResearchExtract.local(address,"https://guest@pilot.example/news"))
        assertTrue(runCatching { ResearchExtract.extract("[".repeat(130)+"]".repeat(130),address) }.isFailure)
    }

    @Test fun homonymsDoNotConflateAmbiguousAliasesOrDifferentForms() {
        val claim=ResearchExtract.Claim("Sora","character",mapOf("Affinity" to "Grey"),emptyList(),"a","")
        val a=source(address,claim)
        val b=source("https://b.test",claim.copy(subject="Sky",aliases=listOf("Sora")))
        val c=source("https://c.test",claim.copy(subject="Aerial",aliases=listOf("Sora")))
        val d=source("https://d.test",claim.copy(fields=mapOf("Affinity" to "Pink","form" to "Solar")))
        assertEquals(setOf(a,b),EvidenceGraph.resolve(a,listOf(a,b)).toSet())
        assertEquals(setOf(a),EvidenceGraph.resolve(a,listOf(a,b,c,d)).toSet())
    }
}
