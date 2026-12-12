package com.gamepilot

import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URL

internal object AnnouncementDiscovery {
    fun links(a:AccountState,html:String,address:String):String {
        val page=Jsoup.parse(html,address)
        val edit=a.news.edit()
        for(node in page.select("link[rel=alternate][href],a[href]")) {
            val url=runCatching { URL(node.absUrl("href")) }.getOrNull()?:continue
            if(url.protocol!="https" || url.userInfo!=null || url.query!=null || url.port!=-1) continue
            val candidate=when {
                url.host.lowercase() in listOf("x.com","twitter.com","www.twitter.com","www.x.com") -> {
                    val handle=url.path.trim('/')
                    if(!GameNewsDirectory.isAcceptableHandle(handle) || handle.lowercase() in
                        setOf("home","share","intent","login","search","i","settings","hashtag")) continue
                    "@$handle"
                }
                url.host==URL(address).host && node.attr("type") in listOf("application/rss+xml","application/atom+xml") ->
                    url.toString()
                url.host==URL(address).host && Regex("お知らせ|更新情報|メンテナンス|パッチノート|patch notes|announcements",
                    RegexOption.IGNORE_CASE).containsMatchIn(node.text()) -> url.toString()
                else -> continue
            }
            if(candidate==address || a.news.contains("source."+digest(candidate))) continue
            edit.putString("candidate."+digest(candidate),obj("address" to candidate,"from" to address,
                "discovered" to System.currentTimeMillis()).toString())
        }
        edit.apply()
        page.select("script,style,footer,nav,form,aside").remove()
        return (page.selectFirst("article")?.takeIf { page.select("article").size==1 } ?: page.selectFirst("main") ?: page.body()).wholeText().trim()
    }
}

/** User-enabled, in-game news panes only. Partial OCR never establishes official dates or event permission. */
internal class BulletinReader {
    private var previous=""
    private var since=0L
    fun observe(a:AccountState,frame:LiveFrame) {
        if(!a.store.getBoolean("bulletins",false) || a.edition.server=="Unknown") return
        val labels=frame.textValues()
        if(labels.none { it in setOf("お知らせ","運営からのお知らせ","news","announcements","notices") } ||
            labels.any { Regex("uid|player id|user id|メールアドレス|password|account|@|チャット").containsMatchIn(it) }) return
        val lines=frame.texts.sortedWith(compareBy<SeenText> { it.bounds.top }.thenBy { it.bounds.left })
            .map { it.label.trim() }.distinct()
            .filter { Regex("イベント|開催|レイド|メンテナンス|新登場|新キャラ|召喚|終了|延期|中止|raid|maintenance|event|20[0-9]{2}[年/-]",
                RegexOption.IGNORE_CASE).containsMatchIn(it) }
        if(lines.isEmpty()) return
        val text=lines.joinToString("\n")
        val key=digest(a.edition.key+a.game.packageName+text)
        if(previous!=key) { previous=key; since=frame.time; return }
        if(frame.time-since !in 500..6000 || a.store.contains("bulletin.$key")) return
        a.save("bulletin.$key",obj("key" to key,"text" to text,"at" to frame.time,"package" to a.game.packageName,
            "edition" to a.edition.key,"status" to "observed partial text","confirmed" to false))
    }
    companion object {
        fun publish(a:AccountState,book:GameBook) {
            for(row in a.entries("bulletin.")) {
                val key=row.getString("key")
                if(a.store.contains("archived.$key")) continue
                if(!ResearchResources.admit(a.context)) return
                book.publish(Domain.ANNOUNCEMENT,Authority.EMPIRICAL,key,key,a.game.packageName,row)
                val event=Opportunity.interpret(a.edition,key,row.getString("text"),a.game.packageName,key,"")
                if(event!=null) book.publish(Domain.EVENT,Authority.HYPOTHESIS,key,key,a.game.packageName,
                    event.put("confirmed",false).put("status","review"))
                a.store.edit().putBoolean("archived.$key",true).apply()
            }
        }
    }
}
