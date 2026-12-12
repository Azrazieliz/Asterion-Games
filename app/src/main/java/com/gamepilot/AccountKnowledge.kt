package com.gamepilot

import org.json.JSONArray
import org.json.JSONObject

/** Personal values never become sourced game rules, even if they match a forecast. */
internal object AccountKnowledge {
    fun roster(a:AccountState):Map<String,String> {
        val owned=linkedMapOf<String,String>()
        if(a.game.id in setOf(22,26)) {
            GameCodexBridge.latest(a.context,a.game.id)?.rows("owned")?.forEach { row ->
                val key=row.optString("entity_key")
                if(key.isNotBlank()) owned[key]=row.optString("name",key)
            }
        }
        val personal=a.read("account").optJSONObject("data")?.optJSONObject("characters")
        personal?.keys()?.forEach { key ->
            val hero=personal.getJSONObject(key)
            if(hero.optBoolean("owned",true)) owned[key]=hero.optString("name",key) else owned.remove(key)
        }
        return owned
    }

    fun character(a:AccountState,key:String,changes:JSONObject) {
        require(key.isNotBlank())
        val account=a.read("account").optJSONObject("data")?:JSONObject()
        val characters=account.optJSONObject("characters")?:JSONObject()
        val previous=characters.optJSONObject(key)?:JSONObject()
        changes.keys().forEach { previous.put(it,changes.get(it)) }
        require(previous.optLong("level",0)>=0)
        characters.put(key,previous)
        a.updateInventory(account.put("characters",characters),"Personal progression")
    }

    fun team(a:AccountState,name:String,keys:List<String>) {
        val owned=roster(a)
        require(name.isNotBlank() && keys.isNotEmpty() && keys.distinct().size==keys.size && keys.all { it in owned })
        val account=a.read("account").optJSONObject("data")?:JSONObject()
        val teams=account.optJSONObject("teams")?:JSONObject()
        teams.put(name,JSONArray(keys))
        a.updateInventory(account.put("teams",teams),"Owner team")
    }
    fun inventory(a:AccountState,item:String,quantity:Long) {
        require(quantity>=0 && item.isNotBlank())
        val data=a.read("account").optJSONObject("data")?:JSONObject()
        val inventory=data.optJSONObject("inventory")?:JSONObject()
        a.updateInventory(data.put("inventory",inventory.put(item,quantity)),"Owner balance")
    }
    fun reconcile(a:AccountState,book:GameBook) {
        val snapshot=a.store.all
        for((key,raw) in snapshot) {
            if(!key.startsWith("proof.") && !key.startsWith("harvest.")) continue
            if(!ResearchResources.admit(a.context)) return
            val receipt=JSONObject(raw as String)
            val hash=digest(raw)
            if(snapshot["published.$key"]==hash) continue
            val name=receipt.getString("operation")
            val value=obj("operation" to name,"at" to receipt.getLong("at"),
                "proof" to receipt.getString("proof"),"route" to receipt.getJSONArray("route"))
            if(receipt.has("item")) {
                value.put("item",receipt.getString("item")).put("delta",receipt.getLong("after")-receipt.getLong("before"))
            }
            book.publish(Domain.ACTIVITY,Authority.EMPIRICAL,hash,receipt.optString("version","unknown"),
                "Live outcome evidence",value)
            a.store.edit().putString("published.$key",hash).apply()
        }
    }
}
