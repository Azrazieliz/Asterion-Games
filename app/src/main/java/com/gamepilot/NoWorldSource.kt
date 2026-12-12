package com.gamepilot

import android.content.Context
import org.json.JSONObject

internal class NoWorldSource(private val c:Context) {
    private fun source(path:String)=c.assets.open("noworld/$path").bufferedReader().use { it.readText() }
    private val catalog=JSONObject(source("collection.json"))
    private val revision=catalog.getString("revision")
    init {
        require(catalog.getString("schema")=="noworld.operational-source-collection.v1")
        require(catalog.getString("source_language")=="asterion.program/1")
        require(revision=="9382b175075ae60ce763440fffb19588c7ab3d54")
    }
    fun operations()=catalog.rows("sources").flatMap { it.rows("exports") }.map { it.getString("operation") }
    fun invoke(book:GameBook,operation:String,input:JSONObject):JSONObject {
        require(book.edition.id == -1)
        val owner=catalog.rows("sources").single { row -> row.rows("exports").any { it.getString("operation")==operation } }
        val export=owner.rows("exports").single { it.getString("operation")==operation }
        val pin=export.getString("ir_sha256")
        val code=source(pin)
        require(digest(code)==pin)
        if(!operation.endsWith(".knowledge")) {
            require(input.getString("schema")=="noworld.intelligence-context.v1")
            require(input.getString("perspective") in listOf("world_author","individual_beliefs"))
        }
        val receipt=Kernel.request("foundation.program.execute",obj("program" to JSONObject(code),"input" to input))
        val data=obj("export" to export,"receipt" to receipt,"contextHash" to digest(input.toString()),
            "responsibility" to owner.getString("responsibility"),"materialized" to owner.optBoolean("native_file_materialized"),
            "requiredRoles" to owner.getJSONArray("required_acquired_roles"),"authority" to catalog.getString("authority"))
        book.publish(Domain.SYSTEM,if(operation.endsWith(".knowledge")) Authority.IMPLEMENTATION else Authority.SIMULATION,
            operation,revision,export.getString("ir"),data)
        return data
    }

    fun critical(book:GameBook,values:Map<String,Long>):JSONObject {
        require(book.edition.id == -1)
        fun compose(name:String)=book.calculate("baseRate + bonusRate - resistance",mapOf(
            "baseRate" to values.getValue(name),"bonusRate" to values.getValue(name+"Bonus"),
            "resistance" to values.getValue(name+"Resistance")))
        val effective=compose("rate").coerceAtLeast(0)
        val extra=book.calculate("overflow * 2",mapOf("overflow" to (effective-10000).coerceAtLeast(0)))
        val bonus=Math.addExact(compose("damage"),extra).coerceAtLeast(0)
        val result=obj("chanceBps" to effective.coerceAtMost(10000),"overflowDamageBps" to extra,
            "criticalBonusBps" to bonus,"inputs" to JSONObject(values))
        book.publish(Domain.RULE,Authority.SIMULATION,"ResolveCrit",revision,
            "Source/OfflineGame/Private/Combat/OGCombatMath.cpp#FOGCombatMath::ResolveCrit",result)
        return result
    }
}
