package com.gamepilot

import android.content.Context
import android.net.Uri
import android.util.Base64
import android.util.Xml
import android.text.Html
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URL
import java.time.Instant
import javax.net.ssl.HttpsURLConnection

internal object XAccess {
    private const val alias="games.official.x"
    fun set(c:Context,token:String) {
        val edit=c.getSharedPreferences(alias,0).edit()
        if(token.isBlank()) { edit.clear().commit(); return }
        require(token.none { it.isWhitespace() })
        val encrypted=LocalProtection.seal(alias,token.toByteArray())
        check(edit.putString("credential",Base64.encodeToString(encrypted,Base64.NO_WRAP)).commit())
    }
    fun bearer(c:Context):String {
        val encrypted=c.getSharedPreferences(alias,0).getString("credential",null)?:error("X authorization unavailable")
        val bytes=Base64.decode(encrypted,Base64.NO_WRAP)
        return String(LocalProtection.open(alias,bytes),Charsets.UTF_8)
    }
}

internal class OfficialAcquisition(private val account:AccountState) {
    private val c=account.context
    private val prefs=account.news
    private val edition=account.edition
    private var registryKey=""
    private class Delay(val until:Long,val status:Int):Exception("HTTP $status")
    private fun read(url:String,x:Boolean=false,etag:String?=null,limit:Int=4*1024*1024):Pair<ByteArray,String>? {
        val u=URL(url)
        require(u.protocol=="https" && u.userInfo==null && u.host.isNotBlank())
        val con=u.openConnection() as HttpsURLConnection
        try {
            con.instanceFollowRedirects=false
            con.connectTimeout=12000
            con.readTimeout=16000
            con.useCaches=false
            if(!x) con.setRequestProperty("User-Agent","AsterionGames/1.0")
            if(!etag.isNullOrBlank()) con.setRequestProperty("If-None-Match",etag)
            if(x) {
                require(u.host=="api.x.com" && u.port==-1)
                con.setRequestProperty("Authorization","Bearer "+XAccess.bearer(c))
            }
            val code=con.responseCode
            if(code==304) return null
            if(code!=200) throw Delay(maxOf(con.getHeaderFieldLong("x-rate-limit-reset",0)*1000,
                System.currentTimeMillis()+con.getHeaderFieldLong("Retry-After",0)*1000),code)
            require(con.contentLengthLong<=limit)
            val bytes=ByteArrayOutputStream()
            con.inputStream.use { input ->
                val buffer=ByteArray(16384)
                while(true) {
                    if(Thread.currentThread().isInterrupted) throw InterruptedException()
                    val n=input.read(buffer)
                    if(n<0) break
                    require(bytes.size()+n<=limit)
                    bytes.write(buffer,0,n)
                }
            }
            return bytes.toByteArray() to con.getHeaderField("ETag").orEmpty()
        } finally { con.disconnect() }
    }
    fun publicPage(address:String)=requireNotNull(read(address)).first
    fun register(address:String) {
        require(edition.server!="Unknown") { "Confirm server first" }
        if(address.startsWith("@")) require(GameNewsDirectory.isAcceptableHandle(address.drop(1)))
        else require(URL(address).let { it.protocol=="https" && it.userInfo==null && it.host.isNotEmpty() })
        val key="source."+digest(address)
        if(!prefs.contains(key)) prefs.edit().remove("candidate."+digest(address)).putString(key,obj("address" to address,
            "edition" to edition.key,"status" to "Owner selected · pending acquisition").toString()).commit()
    }
    fun poll(admit:()->Boolean) {
        for((key,raw) in prefs.all) {
            if(!key.startsWith("source.") || !admit()) continue
            val s=JSONObject(raw as String)
            if(s.optLong("next")>System.currentTimeMillis()) continue
            registryKey=key
            val address=s.getString("address")
            try {
                if(address.startsWith("@")) GameBook.use(c,edition) { book -> timeline(book,s,admit) }
                else websiteSource(s,admit)
                s.put("status","Acquired").put("failures",0).put("last",System.currentTimeMillis())
                    .put("next",System.currentTimeMillis()+if(s.has("page")) 60000L else 900000L)
            } catch(e:InterruptedException) { return }
            catch(e:Exception) {
                val n=s.optInt("failures")+1
                val delay=60000L shl n.coerceAtMost(8)
                s.put("status",if(e is Delay) "HTTP ${e.status}" else if(e.message=="X authorization unavailable") e.message else e.javaClass.simpleName)
                    .put("failures",n).put("next",maxOf(System.currentTimeMillis()+delay,(e as? Delay)?.until?:0L))
            }
            if(prefs.contains(key)) prefs.edit().putString(key,s.toString()).commit()
        }
        if(admit()) crawl(admit)
        if(admit()) ResearchIntake.publish(account,admit)
    }
    private fun timeline(book:GameBook,s:JSONObject,admit:()->Boolean) {
        val handle=s.getString("address").drop(1)
        fun get(path:String)=JSONObject(String(requireNotNull(read("https://api.x.com/2/$path",true)).first))
        if(!s.has("uid") || System.currentTimeMillis()-s.optLong("identityChecked")>86400000L) {
            val user=get("users/by/username/$handle").getJSONObject("data")
            require(user.getString("username").equals(handle,true))
            require(!s.has("uid") || s.getString("uid")==user.getString("id")) { "Publisher identity changed" }
            s.put("uid",user.getString("id")).put("identityChecked",System.currentTimeMillis())
        }
        val id=s.getString("uid")
        val query=Uri.Builder().appendQueryParameter("max_results","100")
            .appendQueryParameter("exclude","replies,retweets")
            .appendQueryParameter("tweet.fields","created_at,author_id,edit_history_tweet_ids")
        if(s.has("cursor")) query.appendQueryParameter("since_id",s.getString("cursor"))
        if(s.has("page")) query.appendQueryParameter("pagination_token",s.getString("page"))
        val page=get("users/$id/tweets"+query.build().toString())
        require(!page.has("errors"))
        val meta=page.getJSONObject("meta")
        if(!s.has("page") && meta.has("newest_id")) s.put("watermark",meta.getString("newest_id"))
        for(post in page.rows("data")) {
            if(!admit()) throw InterruptedException()
            require(post.getString("author_id")==id)
            val identity=post.words("edit_history_tweet_ids").firstOrNull()?:post.getString("id")
            ingest(book,"x:$id:$identity",post.getString("text"),post.getString("created_at"),
                "https://x.com/$handle/status/"+post.getString("id"))
        }
        if(meta.has("next_token")) s.put("page",meta.getString("next_token"))
        else {
            s.remove("page")
            if(s.has("watermark")) s.put("cursor",s.remove("watermark"))
        }
    }
    private fun crawl(admit:()->Boolean) {
        ResearchCatalog(account).use { catalog ->
            val registered=prefs.all.filterKeys { it.startsWith("source.") }.values.map { JSONObject(it as String) }
            for(source in registered) {
                if(!admit()) return
                val root=source.getString("address")
                if(!root.startsWith("https://") || source.optString("edition")!=edition.key) continue
                val now=System.currentTimeMillis()
                val url=URL(root)
                val origin="https://"+url.authority
                val key="crawl."+digest(origin)
                val state=JSONObject(prefs.getString(key,"{}")!!)
                if(state.optLong("next")>now) continue
                val work=catalog.next(root,now)?:continue
                try {
                    if(state.optLong("expires")<=now) {
                        val rules=try {
                            read("$origin/robots.txt",limit=512*1024)?.first?.toString(Charsets.UTF_8).orEmpty()
                        } catch(e:Delay) {
                            if(e.status==404 || e.status==410) "" else throw e
                        }
                        state.put("rules",rules).put("expires",now+86400000L)
                        val policy=CrawlPolicy(rules)
                        if(policy.delaySeconds>0) {
                            val retry=now+policy.delaySeconds*1000
                            state.put("next",retry)
                            catalog.unchanged(work,retry)
                            continue
                        }
                    }
                    val policy=CrawlPolicy(state.optString("rules"))
                    if(!policy.permits(work.url)) {
                        catalog.retry(work,"Restricted by site policy",now+86400000L)
                        continue
                    }
                    state.put("next",now+maxOf(5000L,policy.delaySeconds*1000))
                    if(!admit()) throw InterruptedException()
                    val response=read(work.url,etag=work.tag)
                    if(response==null) { catalog.unchanged(work,now+86400000L); continue }
                    val body=response.first.toString(Charsets.UTF_8).trim()
                    if(body.isBlank() || body.take(256).any { it=='\u0000' }) error("Unsupported document")
                    if(digest(body)==work.pin) { catalog.unchanged(work,now+86400000L); continue }
                    if(!prefs.contains("source."+digest(root))) continue
                    ResearchIntake.ingest(account,root,work.url,body,work,response.second,{ image ->
                        if(policy.delaySeconds!=0L || !policy.permits(image) || !admit()) null
                        else read(image,limit=12*1024*1024)?.first
                    },admit)
                    if(!prefs.contains("source."+digest(root))) catalog.stop(root)
                } catch(e:InterruptedException) {
                    catalog.unchanged(work,now+60000L)
                    throw e
                } catch(e:Exception) {
                    val delay=60000L shl work.attempts.coerceAtMost(9)
                    val due=maxOf(now+delay,(e as? Delay)?.until?:0)
                    state.put("next",due)
                    catalog.retry(work,e.message?:e.javaClass.simpleName,due)
                } finally { prefs.edit().putString(key,state.toString()).apply() }
            }
        }
    }

    private fun websiteSource(s:JSONObject,admit:()->Boolean) {
        val address=s.getString("address")
        val response=read(address,etag=s.optString("etag"))?:return
        val body=response.first.toString(Charsets.UTF_8).trim()
        val fingerprint=digest(body)
        if(fingerprint==s.optString("lastDigest")) {
            s.put("etag",response.second)
            return
        }
        val feed=if(body.startsWith("{")) ResearchJson.parse(body) as JSONObject else null
        val knownFeed=feed?.has("edition")==true && feed.has("records")
        val news=body.contains("<rss",true) || body.contains("<feed",true)
        if(!news && !knownFeed) {
            require(feed?.optString("edition").isNullOrEmpty() || feed?.optString("edition")==edition.key) {
                "This source declares a different edition"
            }
            val page=ResearchIntake.ingest(account,address,address,body,null,response.second,admit=admit)
            s.put("extracted",page.claims.size).put("linked",page.links.size).put("language",page.language)
            if(body.startsWith("<")) {
                val text=AnnouncementDiscovery.links(account,body,address)
                if(text.isNotBlank()) GameBook.use(c,edition) { book -> ingest(book,address,text,"",address) }
            }
        } else GameBook.use(c,edition) { book -> website(book,s,admit,body) }
        s.put("etag",response.second).put("lastDigest",fingerprint)
    }

    private fun website(book:GameBook,s:JSONObject,admit:()->Boolean,body:String) {
        val address=s.getString("address")
        when {
            body.startsWith("{") -> {
                val feed=JSONObject(body)
                require(feed.getString("edition")==edition.key)
                require(feed.has("records"))
                for(row in feed.rows("records")) {
                    if(!admit()) throw InterruptedException()
                    val domain=Domain.valueOf(row.getString("domain"))
                    val key=row.getString("id")
                    val version=row.getString("version")
                    val payload=row.getJSONObject("data")
                    if(domain==Domain.ANNOUNCEMENT) ingest(book,"$address#$key",payload.getString("text"),
                        payload.optString("published"),address)
                    if(domain==Domain.MECHANISM) {
                        ProcessDocument.validate(Authority.HYPOTHESIS,payload)
                        book.publish(Domain.RULE,Authority.SOURCE,"$address#$key",version,address,payload)
                        book.publish(domain,Authority.HYPOTHESIS,"$address#$key",version,address,payload)
                        continue
                    }
                    book.publish(domain,Authority.SOURCE,"$address#$key",version,address,payload)
                    if(domain==Domain.CHARACTER) {
                        val art=payload.optString("artwork")
                        if(art.isNotBlank()) {
                            val url=URL(URL(address),art)
                            require(url.host==URL(address).host && url.port==URL(address).port)
                            val image=requireNotNull(read(url.toString(),limit=12*1024*1024)).first
                            payload.put("localArt",ResearchIntake.publicArt(account,image))
                        } else payload.remove("localArt")
                        payload.put("complete",payload.optBoolean("complete") && payload.rows("skills").isNotEmpty()
                            && payload.has("stats") && payload.words("unresolved").isEmpty())
                        book.publish(domain,Authority.NORMALIZED,"$address#$key",version,address,payload)
                    }
                }
            }
            body.contains("<rss",true) || body.contains("<feed",true) -> {
                val parser=Xml.newPullParser()
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL,false)
                parser.setInput(body.reader())
                var row:JSONObject?=null
                while(parser.next()!=XmlPullParser.END_DOCUMENT) {
                    val tag=parser.name?:continue
                    if(parser.eventType==XmlPullParser.START_TAG) {
                        if(tag=="item" || tag=="entry") row=JSONObject()
                        else if(row!=null && tag in setOf("guid","id","title","description","summary","published","pubDate","link"))
                            row.put(tag,parser.getAttributeValue(null,"href")?:parser.nextText())
                    } else if(parser.eventType==XmlPullParser.END_TAG && tag in setOf("item","entry")) {
                        val item=requireNotNull(row)
                        val key=item.optString("guid",item.optString("id",item.optString("link",item.getString("title"))))
                        val text=item.getString("title")+" "+item.optString("description",item.optString("summary"))
                        ingest(book,"$address#$key",plain(text),item.optString("published",item.optString("pubDate")),address)
                        row=null
                    }
                }
            }
            else -> ingest(book,address,AnnouncementDiscovery.links(account,body,address),"",address)
        }
    }
    private fun plain(html:String)=Html.fromHtml(html,Html.FROM_HTML_MODE_COMPACT).toString().trim()
    private fun ingest(book:GameBook,identity:String,text:String,published:String,url:String) {
        require(text.isNotBlank())
        val id=digest(identity)
        val pin=digest(text+published)
        val row=obj("text" to text,"published" to published,"identity" to identity,"received" to System.currentTimeMillis())
        val previous=book.read(Domain.ANNOUNCEMENT,Authority.SOURCE,id)
        if(previous?.optString("version")!=pin) book.publish(Domain.ANNOUNCEMENT,Authority.SOURCE,id,pin,url,row)
        val names=Regex("(?:新キャラ(?:クター)?|新登場|新規サーヴァント|New Character)\\s*[:：]?\\s*[「『【“]([^」』】”]+)[」』】”]",RegexOption.IGNORE_CASE)
        for(match in names.findAll(text)) {
            val name=match.groupValues[1]
            book.publish(Domain.CHARACTER,Authority.SOURCE,id+digest(name),pin,url,
                obj("name" to name,"announcement" to id,"complete" to false,"release" to "unconfirmed"))
        }
        val event=Opportunity.interpret(edition,id,text,url,pin,published)
        if(event!=null || prefs.contains("event.$id")) {
            val value=event?:obj("id" to id,"edition" to edition.key,"status" to "withdrawn","confirmed" to false)
            value.put("registry",registryKey)
            val gate=digest(registryKey+"|"+value.optString("title"))
            if(value.optString("status") in listOf("cancelled","postponed")) {
                prefs.edit().putString("closed.$gate",id).commit()
                prefs.all.filterKeys { it.startsWith("event.") }.values.map { JSONObject(it as String) }
                    .filter { it.optString("registry")==registryKey && it.optString("title")==value.optString("title") }
                    .forEach { old -> Opportunity.schedule(account,old) }
            }
            if(value.optString("status")=="maintenance" && value.has("start") && value.has("end"))
                prefs.edit().putString("maintenance.$id",value.toString()).commit()
            else prefs.edit().remove("maintenance.$id").commit()
            book.publish(Domain.EVENT,Authority.NORMALIZED,id,pin,url,value)
            check(prefs.edit().putString("event.$id",value.toString()).commit())
            EventMandate.adopt(account,value)
            Opportunity.schedule(account,value)
            Opportunity.alert(account,value)
        }
    }
}
