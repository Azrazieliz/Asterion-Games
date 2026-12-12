package com.gamepilot

import org.json.JSONObject

/** Reuse is opt-in and limited to the same publisher, regional title family and published conditions. */
internal object EventMandate {
    fun enable(a:AccountState,op:JSONObject,prefix:String) {
        val event=requireNotNull(a.event(op.getString("event")))
        require(op.getString("approvedRevision")==event.getString("revision"))
        require(prefix.isNotBlank() && event.getString("title").startsWith(prefix))
        require(op.getString("mode")=="EVENTS" && !op.has("trial") && op.words("depends").isEmpty())
        val key=digest(event.getString("registry")+prefix)
        a.save("mandate.$key",obj("key" to key,"edition" to a.edition.key,"registry" to event.getString("registry"),
            "prefix" to prefix,"conditions" to event.getJSONArray("conditions"),"template" to op,
            "earlyClosure" to event.getBoolean("earlyClosure")))
    }
    fun adopt(a:AccountState,event:JSONObject) {
        if(!a.enabled(PlayMode.EVENTS) || !event.optBoolean("confirmed") || a.closed(event) ||
            event.getLong("end")<=System.currentTimeMillis() || event.getString("edition")!=a.edition.key) return
        val title=event.getString("title")
        val mandate=a.entries("mandate.").singleOrNull {
            it.optString("edition")==a.edition.key && it.optString("registry")==event.optString("registry") &&
                it.getBoolean("earlyClosure")==event.getBoolean("earlyClosure") && title.startsWith(it.getString("prefix")) &&
                it.words("conditions")==event.words("conditions")
        }?:return
        val id=event.getString("id")
        if(a.entries("operation.").any { it.optString("event")==id }) return
        val op=mandate.getJSONObject("template")
        val original=op.getString("liveTitle")
        val steps=op.getJSONArray("steps")
        for(i in 0 until steps.length()) {
            val step=steps.getJSONObject(i)
            for(k in listOf("screen","after")) if(step.getString(k)==original) step.put(k,title)
            require(step.getString("action")!=original)
        }
        op.put("event",id).put("liveTitle",title).put("cycle",id).put("id","event_$id")
            .put("mandate",mandate.getString("key"))
        a.authorize(op)
    }
}
