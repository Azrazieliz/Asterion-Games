package com.gamepilot

import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

internal object ResearchIntake {
    private fun topics(a:AccountState,catalog:ResearchCatalog):List<String> {
        val goals=a.read(Pursuit.KEY).rows("goals").map { it.getString("fact") }
        val gaps=a.read("pursuit.plan").rows("gaps").map { it.getString("fact") }.filter(Pursuit::valid)
        val missing=catalog.questions(28)
        return (goals+gaps+missing.map { it.subject }+missing.map { it.request.substringAfterLast(" ") }).distinct()
    }
    fun publicArt(a:AccountState,data:ByteArray):String {
        require(data.size in 1..12*1024*1024)
        val options=BitmapFactory.Options().apply { inJustDecodeBounds=true }
        BitmapFactory.decodeByteArray(data,0,data.size,options)
        require(options.outWidth in 1..12000 && options.outHeight in 1..12000 &&
            options.outWidth.toLong()*options.outHeight<=64000000L) { "Image dimensions outside local limits" }
        val hash=MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
        val dir=File(a.context.filesDir,"art").apply { mkdirs() }
        val file=File(dir,hash)
        if(!file.exists()) {
            val allowance=a.context.getSharedPreferences("research.capacity",0).getLong("art",1024L*1024*1024)
            val used=dir.listFiles()?.sumOf { it.length() }?:error("Artwork storage unavailable")
            require(data.size<=allowance-used && dir.usableSpace>data.size+64L*1024*1024) { "Artwork quota reached" }
            val temp=File.createTempFile("acquired",".part",dir)
            try {
                temp.outputStream().use { out -> out.write(data); out.fd.sync() }
                check(temp.renameTo(file) || file.exists())
            } finally { if(temp.exists()) temp.delete() }
        }
        return hash
    }

    /** Source fragments are retained even if a document has no recognizable
     * playable entities. Unsupported formats create no executable actions. */
    fun ingest(a:AccountState,root:String,address:String,body:String,work:ResearchCatalog.Work?,etag:String,
               art:((String)->ByteArray?)?=null,admit:()->Boolean={true}):ResearchExtract.Page {
        val page=ResearchExtract.extract(body,address)
        val pin=digest(body)
        val visited=mutableMapOf<String,String?>()
        val fragments=page.claims.map { claim ->
            if(!admit()) throw InterruptedException()
            val image=claim.art?.let { url ->
                if(url !in visited && visited.size<3 && art!=null) {
                    visited[url]=try { art(url)?.let { publicArt(a,it) } }
                        catch(e:InterruptedException) { throw e } catch(_:Exception) { null }
                }
                visited[url]
            }
            EvidenceGraph.Source(root,address,pin,page.version?:"undated",claim,image)
        }
        ResearchCatalog(a).use { catalog ->
            val priorities=topics(a,catalog)
            if(work==null && priorities.isNotEmpty()) catalog.prioritize(priorities)
            catalog.accept(root,address,pin,fragments,page.links,work,etag,System.currentTimeMillis(),priorities,
                MechanicEvidence.collect(page))
        }
        return page
    }

    fun publish(a:AccountState,admit:()->Boolean):Int {
        if(!admit()) return 0
        return ResearchCatalog(a).use { catalog ->
            if(catalog.progress().waiting==0L) 0 else
                GameBook.use(a.context,a.edition) { book -> catalog.publish(book,admit=admit) }
        }
    }
}
