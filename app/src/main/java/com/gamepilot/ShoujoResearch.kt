package com.gamepilot

import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.io.File
import java.net.URL
import java.security.MessageDigest

internal class ShoujoResearch(private val account:AccountState) {
    private val wiki="https://kaisen-wiki.h0rny.net/heroes"
    private val game8="https://game8.jp/shoujokaisen/419407"
    private val prefs=account.news
    private val client=OfficialAcquisition(account)
    private val ctx=account.context
    private fun permitted()=prefs.getBoolean("references",false) && ResearchResources.admit(ctx)
    private fun source(url:String):String {
        require(URL(url).host in setOf("kaisen-wiki.h0rny.net","game8.jp"))
        val now=System.currentTimeMillis()
        if(now<prefs.getLong("referenceAfter",0)) throw InterruptedException()
        prefs.edit().putLong("referenceAfter",now+1500).commit()
        return String(client.publicPage(url))
    }
    private fun art(url:String):String {
        require(URL(url).host=="kaisen-wiki.h0rny.net")
        val bytes=client.publicPage(url)
        val options=BitmapFactory.Options().apply { inJustDecodeBounds=true }
        BitmapFactory.decodeByteArray(bytes,0,bytes.size,options)
        require(options.outWidth>0 && options.outHeight>0)
        val hash=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val file=File(ctx.filesDir,"art/$hash")
        file.parentFile!!.mkdirs()
        if(!file.exists()) {
            val tmp=File.createTempFile("card",".tmp",file.parentFile)
            tmp.writeBytes(bytes)
            check(tmp.renameTo(file))
        }
        return hash
    }
    private fun extract(text:String):JSONArray {
        val rules=mapOf("damage" to "ダメージ","healing" to "HP[^。]{0,28}回復",
            "dispel" to "強化効果.*(消去|解除|奪い取)","cleanse" to "状態異常.*(消去|解除)",
            "revival" to "復活","immunity" to "ダメージ無効化","shield" to "シールド|バリア")
        val claims=JSONArray()
        text.split("。","！","？").forEach { clause ->
            val names=rules.filterValues { Regex(it).containsMatchIn(clause) }.keys
            if(names.isNotEmpty()) claims.put(obj("clause" to clause,"possibleEffects" to JSONArray(names),
                "quantities" to JSONArray(Regex("""[0-9]+(?:\.[0-9]+)?(?:%|ターン|回|人)""").findAll(clause).map { it.value }.toList()),
                "requiresInterpretation" to true))
        }
        return claims
    }
    private fun index(url:String):List<JSONObject> {
        val page=Jsoup.parse(source(url),url)
        return if(url==wiki) page.select("button.silk-cardcell").mapNotNull { cell ->
            val image=cell.selectFirst("img[src*=/assets/thumbs/heroes_ui/cards/]")?.absUrl("src")?:return@mapNotNull null
            val name=cell.attr("title").ifBlank { cell.select(".kit-hpc-name").text() }
            val rarity=cell.select(".kit-hpc-rar").text()
            if(name.isBlank() || rarity.isBlank()) return@mapNotNull null
            obj("id" to "kaisen:"+URL(image).path.substringAfterLast('/').substringBeforeLast('.'),
                "name" to name,"rarity" to rarity,"artwork" to image,"faction" to cell.select(".kit-faction-seal").text())
        } else page.select("tr").mapNotNull { row ->
            val anchor=row.select("a[href]").firstOrNull { it.absUrl("href").matches(Regex("""https://game8\.jp/shoujokaisen/\d+""")) }?:return@mapNotNull null
            val attribute=row.select("img[alt]").map { it.attr("alt") }.firstOrNull { it in setOf("敏捷","筋力","智力","知力") }?:return@mapNotNull null
            val link=anchor.absUrl("href")
            obj("id" to link,"page" to link,"sourceName" to anchor.text(),"attribute" to attribute)
        }.associateBy { it.getString("id") }.values.toList()
    }
    private fun details(item:JSONObject) {
        val url=item.getString("page")
        val page=Jsoup.parse(source(url),url)
        val header=page.select("h2").firstOrNull { it.text().endsWith("のスキル") }?:return
        var category=""
        val skills=JSONArray()
        for(node in header.nextElementSiblings()) {
            if(node.tagName()=="h2") break
            if(node.tagName()=="h3") category=node.text()
            if(node.tagName()!="table" || category.isEmpty()) continue
            val names=node.select("th").eachText()
            val bodies=node.select("td").eachText()
            if(names.isEmpty() || bodies.isEmpty()) continue
            val pairs=if(names.size==bodies.size) names.zip(bodies) else listOf(names.first() to bodies.joinToString(" "))
            pairs.forEach { (name,text) -> skills.put(obj("category" to category,"name" to name,"sourceText" to text,
                "effectCandidates" to extract(text))) }
        }
        item.put("skillEvidence",skills)
    }

    /** Source rows retain their native identities. No automatic cross-server alias matching. */
    fun advance() {
        if(account.game.gameId !in listOf(22,26) || !permitted()) return
        val now=System.currentTimeMillis()
        if(now<prefs.getLong("referenceAfter",0)) return
        val urls=if(account.game.gameId==22) listOf(wiki,game8) else listOf(wiki)
        val url=urls.minByOrNull { prefs.getLong("due.$it",0) }?:return
        if(prefs.getLong("due.$url",0)>now) return
        val file=File(ctx.filesDir,"reference-"+account.edition.key+digest(url))
        try {
            if(!file.exists()) {
                val list=index(url)
                require(list.isNotEmpty()) { "Catalogue selectors unavailable" }
                val next=File(file.path+".next")
                next.writeText(JSONArray(list).toString())
                prefs.edit().putInt("offset.$url",0).commit()
                check(next.renameTo(file))
            }
            val rows=JSONArray(file.readText())
            var i=prefs.getInt("offset.$url",0)
            while(i<rows.length() && permitted()) {
                val item=rows.getJSONObject(i)
                val id=item.getString("id")
                val origin=item.optString("page",url)
                val wait=prefs.getLong("referenceAfter",0)-System.currentTimeMillis()
                if(wait>0) Thread.sleep(wait.coerceAtMost(2000))
                if(!permitted()) return
                if(item.has("page")) details(item) else {
                    prefs.edit().putLong("referenceAfter",System.currentTimeMillis()+1500).commit()
                    item.put("localArt",art(item.getString("artwork")))
                }
                item.put("complete",false).put("regionalAvailability","unverified")
                GameBook.use(ctx,account.edition) { book ->
                    book.publish(Domain.CHARACTER,Authority.SOURCE,id,digest(item.toString()),origin,item)
                }
                i++
                check(prefs.edit().putInt("offset.$url",i).putString("referenceStatus","$url · $i / ${rows.length()}").commit())
            }
            if(i==rows.length()) {
                prefs.edit().putLong("due.$url",System.currentTimeMillis()+86400000L).commit()
                file.delete()
            }
        } catch(e:InterruptedException) { throw e }
        catch(e:Exception) {
            prefs.edit().putString("referenceStatus","$url · "+e.javaClass.simpleName)
                .putLong("due.$url",System.currentTimeMillis()+3600000).commit()
        }
    }

    fun importExisting(book:GameBook):Int {
        require(account.game.gameId in setOf(22,26))
        val catalog=File(ctx.filesDir,"codex/data/catalog.json")
        require(catalog.isFile) { "Open the embedded Codex pack first" }
        val data=JSONObject(catalog.readText())
        val game=data.rows("games").single { it.getString("game_key")=="shoujo_kaisen" }.getInt("id")
        val version=data.getString("generated_at")
        var count=0
        for(row in data.rows("entities").filter { it.getInt("game_id")==game }) {
            if(!ResearchResources.admit(ctx)) throw InterruptedException("Retained $count rows")
            val key=row.getString("entity_key")
            val identity=obj("name" to row.getString("canonical_name"),"complete" to false,"regionalAvailability" to "unverified")
            for(field in listOf("aliases","rarity_key","images","faction_key","attribute_type","skills","relationships","provenance"))
                identity.put(field,row.opt(field))
            book.publish(Domain.CHARACTER,Authority.SOURCE,"pack:$key",version,"Embedded Shoujo catalogue",identity)
            if(row.rows("source_opinions").isNotEmpty()) book.publish(Domain.CHARACTER,Authority.OPINION,"pack:$key",version,
                "External opinions",obj("opinions" to row.getJSONArray("source_opinions")))
            count++
        }
        return count
    }
}
