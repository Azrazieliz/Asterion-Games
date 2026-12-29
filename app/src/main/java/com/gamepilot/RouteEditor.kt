package com.gamepilot

import android.app.Activity
import android.app.AlertDialog
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject

internal class RouteEditor(private val activity:Activity,private val a:AccountState,private val refresh:()->Unit) {
    private val layout=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL; setPadding(32,12,32,12) }
    private fun field(hint:String,value:String="",container:LinearLayout=layout)=EditText(activity).apply {
        this.hint=hint
        setText(value)
        container.addView(this)
    }
    private fun note(title:String,container:LinearLayout=layout) {
        container.addView(TextView(activity).apply { text=title; textSize=16f; setPadding(0,20,0,8) })
    }
    fun open(event:JSONObject?=null,demonstration:JSONObject?=null) {
        val name=field("Objective identifier",event?.let { "event_"+it.getString("id") }.orEmpty())
        val cycle=Spinner(activity).apply {
            adapter=ArrayAdapter(activity,android.R.layout.simple_spinner_dropdown_item,listOf("daily","weekly","once"))
            if(event==null) layout.addView(this)
        }
        val mode=Spinner(activity).apply {
            adapter=ArrayAdapter(activity,android.R.layout.simple_spinner_dropdown_item,listOf("DAILIES","FARM"))
            if(event==null) layout.addView(this)
        }
        if(event!=null) note(event.getString("title")+" · "+event.words("conditions").joinToString(" "))
        val proof=field("Exact final success text")
        val depends=field("Prerequisite IDs separated by commas")
        val farm=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL }
        val stage=field("Stage label",container=farm)
        val category=field("Stage category",container=farm)
        val item=field("Inventory label",container=farm)
        val target=field("Target inventory",container=farm)
        val stamina=field("Stamina per run",container=farm)
        val reserve=field("Keep in reserve",container=farm)
        val yieldPerRun=field("Projected yield per run",container=farm)
        val maxRuns = field("Attempt limit per cycle (optional)", container=farm)
        val maxCost = field("Stamina budget per cycle (optional)", container=farm)
        val capacity = field("Inventory capacity (optional)", container=farm)
        if(event==null) {
            layout.addView(farm)
            farm.visibility=android.view.View.GONE
            mode.onItemSelectedListener=object:AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent:AdapterView<*>?,view:android.view.View?,pos:Int,id:Long) {
                    farm.visibility=if(pos==1) android.view.View.VISIBLE else android.view.View.GONE
                }
                override fun onNothingSelected(parent:AdapterView<*>?) {}
            }
        }
        val steps=mutableListOf<()->JSONObject>()
        val path=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL }
        layout.addView(path)
        fun add(row:JSONObject) {
            val block=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL }
            path.addView(block)
            note("Live action",block)
            val anchor=field("Required screen label",row.optString("screen",event?.optString("title").orEmpty()),block)
            val tap=field("Exact target label",row.optString("action"),block)
            val controls = linkedMapOf("TAP" to "Tap", "HOLD" to "Hold", "TURN" to "Wait for turn and tap",
                "DRAG" to "Drag", "TRACK" to "Drag to moving target", "CHORD" to "Multi-touch",
                "SCROLL_FORWARD" to "Scroll forward", "SCROLL_BACKWARD" to "Scroll backward",
                "TEXT" to "Fill an empty text field", "BACK" to "Android back")
            val control=Spinner(activity).apply {
                adapter=ArrayAdapter(activity,android.R.layout.simple_spinner_dropdown_item,controls.values.toList())
            }
            block.addView(control)
            val targetLabel=field("Drag destination or turn indicator",container=block)
            val duration=field("Duration in ms",container=block)
            val fingers=field("Other simultaneous control labels, separated by commas",container=block)
            val value=field("Non-sensitive text only. Stored with this route.",container=block).apply {
                importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            }
            fun selected() = controls.keys.elementAt(control.selectedItemPosition)
            control.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: AdapterView<*>?) {}
                override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                    val type = selected()
                    fun visible(on: Boolean) = if (on) android.view.View.VISIBLE else android.view.View.GONE
                    fingers.visibility = visible(type == "CHORD")
                    value.visibility = visible(type == "TEXT")
                    duration.visibility = visible(type in setOf("HOLD","DRAG","TRACK","CHORD"))
                    targetLabel.visibility = visible(type in setOf("DRAG","TRACK","TURN"))
                }
            }
            val outcome=field("Expected result, blank for final proof",row.optString("after"),block)
            val required=field("Other required labels separated by commas",container=block)
            val step={
                val result=outcome.text.toString().trim().ifBlank { proof.text.toString().trim() }
                val type = selected()
                val ms = if (type in setOf("HOLD", "DRAG", "TRACK", "CHORD"))
                    duration.text.toString().trim().ifBlank { if (type == "HOLD") "650" else "400" }.toLong() else 80L
                val contacts = if (type == "CHORD") fingers.text.toString().split(",").map {
                    obj("label" to it.trim(), "durationMs" to ms)
                } else emptyList()
                obj("screen" to anchor.text.toString().trim(),"action" to tap.text.toString().trim(),
                    "icon" to row.opt("icon"),"control" to type,"target" to targetLabel.text.toString().trim(),
                    "turnLabel" to targetLabel.text.toString().trim(),"durationMs" to ms,
                    "contacts" to JSONArray(contacts), "value" to if (type == "TEXT") value.text.toString() else null,
                    "after" to result,"final" to (result==proof.text.toString().trim()),
                    "requires" to JSONArray(required.text.toString().split(",").map { it.trim() }.filter { it.isNotBlank() }))
            }
            steps.add(step)
            block.addView(Button(activity).apply {
                text="Remove step"
                setOnClickListener { steps.remove(step); path.removeView(block) }
            })
        }
        demonstration?.rows("steps")?.forEach(::add)?:add(JSONObject())
        layout.addView(Button(activity).apply { text="Add step or alternative"; setOnClickListener { add(JSONObject()) } })
        val dialog=AlertDialog.Builder(activity).setTitle("Authorize live actions")
            .setView(ScrollView(activity).apply { addView(layout) }).setPositiveButton("Authorize",null)
            .setNegativeButton("Cancel",null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            try {
                val op=obj("id" to name.text.toString().trim(),"cycle" to (event?.getString("id")?:cycle.selectedItem.toString()),
                    "mode" to (if(event==null) mode.selectedItem.toString() else "EVENTS"),
                    "depends" to JSONArray(depends.text.toString().split(",").map { it.trim() }.filter { it.isNotEmpty() }),
                    "proof" to proof.text.toString().trim(),"steps" to JSONArray(steps.map { it() }))
                if(event!=null) op.put("event",event.getString("id")).put("liveTitle",event.getString("title"))
                if(op.getString("mode")=="FARM") op.put("category",category.text.toString().trim())
                    .put("stage",stage.text.toString().trim()).put("item",item.text.toString().trim())
                    .put("target",target.text.toString().toLong()).put("reserve",reserve.text.toString().toLong())
                    .put("stamina",stamina.text.toString().toInt()).put("yield",yieldPerRun.text.toString().toLong())
                if (op.getString("mode") == "FARM") {
                    for ((key, input) in listOf("attemptLimit" to maxRuns, "staminaBudget" to maxCost, "inventoryLimit" to capacity)) {
                        val value = input.text.toString().trim()
                        if (value.isNotEmpty()) op.put(key, value.toLong())
                    }
                }
                a.authorize(op)
                Opportunity.restore(activity)
                dialog.dismiss()
                refresh()
            } catch(e:Exception) {
                Toast.makeText(activity,"Review labels, terminal proof, resource costs and prerequisites",Toast.LENGTH_LONG).show()
            }
        }
    }
}
