package com.gamepilot

import com.gamepilot.ProcessModel.Event
import com.gamepilot.ProcessModel.Outcome
import com.gamepilot.StudioPage.Style

/** Structured event and outcome editing, shared by new designs and copies of
 * sourced mechanisms. Draft changes do not publish research assertions. */
internal class ProcessEditor(
    private val page:StudioPage,
    private val read:()->ProcessModel,
    private val change:(ProcessModel)->Unit,
    private val home:()->Unit
) {
    private val model get()=read()
    private val variables get()=model.initial.keys+model.derived.keys
    private fun <T> List<T>.replacing(index:Int,item:T)=toMutableList().apply { set(index,item) }

    fun timing()=with(page) {
        val form=Sheet("Simulation clock")
        val scale=form.select("Unit",ProcessModel.Clock.entries.map { it.name },model.clock.name)
        val horizon=form.text("End time, inclusive",model.horizon.toString())
        form.info("Time begins at 0. Formulas can read the elapsed variable. Triggers after the end are excluded.")
        form.show {
            val end=horizon().toLongOrNull()
            require(end!=null && end in 0..ProcessModel.LIMIT) { "Enter a non-negative whole number up to 10¹⁵" }
            change(model.copy(clock=ProcessModel.Clock.valueOf(scale()),horizon=end))
            home()
        }
    }

    fun variable(formula:Boolean,name:String?=null) {
        val kind=if(formula) "formula" else "input"
        val values=if(formula) model.derived else model.initial
        val form=page.Sheet((if(name==null) "New " else "Edit ")+kind)
        val key=if(name==null) form.text("Variable name",hint="A short name without spaces",max=96)
            else { form.info(name); { name } }
        if(formula) form.info("Available variables include elapsed and "+variables.filter { it!=name }.take(12).joinToString().ifEmpty { "any inputs you add" }+".")
        val input=form.text(if(formula) "Expression" else "Initial value",values[name].orEmpty(),
            if(formula) "Use variables, arithmetic or functions" else "Decimal value",if(formula) 4096 else 128,if(formula) 2 else 1)
        form.show {
            val id=key()
            require(NumericRule.validName(id) && id!=ProcessModel.CURRENT_TIME) { "Start with a letter. Use letters, digits or underscores. elapsed is reserved." }
            require(name!=null || id !in variables) { "Name already in use" }
            val raw=input()
            if(formula) {
                val rule=NumericRule.compile(raw)
                require(id !in rule.references) { "A rule cannot depend on itself" }
            } else NumericRule.decimal(raw)
            change(if(formula) model.copy(derived=model.derived+(id to raw)) else model.copy(initial=model.initial+(id to raw),
                metric=if(model.metric.isEmpty()) id else model.metric))
            if(model.metric.isEmpty()) change(model.copy(metric=id))
            home()
        }
    }
    fun removeVariable(key:String) {
        val readers=model.derived.filterValues { key in NumericRule.compile(it).references }.keys.toMutableSet()
        model.events.forEach { event ->
            if(key in NumericRule.compile(event.guard).references || event.outcomes.any { outcome ->
                    key in outcome.assign || key in NumericRule.compile(outcome.weight).references ||
                        outcome.assign.values.any { key in NumericRule.compile(it).references }
                }) readers.add(event.id)
        }
        require(readers.isEmpty()) { "First update "+readers.take(5).joinToString() }
        page.confirm("Remove $key?","This changes the draft and keeps the saved version.","Remove") {
            val metric=if(key==model.metric) (variables-key).firstOrNull().orEmpty() else model.metric
            change(model.copy(initial=model.initial-key,derived=model.derived-key,metric=metric))
            home()
        }
    }
    fun metric() {
        val keys=variables.toList()
        page.choose("Measure at the end",keys) { change(model.copy(metric=keys[it])); home() }
    }

    fun event(index:Int?=null) {
        val old=index?.let { model.events[it] }
        val form=page.Sheet(if(index==null) "New event" else "Timing and condition")
        val name=form.text("Event name",old?.id.orEmpty(),max=96)
        val linked=model.events.filter { it.id!=old?.id }.map { "After "+it.id }
        val trigger=form.select("Trigger",listOf("Simulation start")+linked,old?.after?.let { "After $it" })
        val delay=form.text("First delay",old?.delay?.toString()?:"0")
        val count=form.text("Number of attempts",old?.repetitions?.toString()?:"1")
        val period=form.text("Interval between attempts",old?.period?.toString()?:"0")
        val wait=form.text("Cooldown after success",old?.cooldown?.toString()?:"0")
        val order=form.text("Priority at equal time",old?.priority?.toString()?:"0")
        form.info("Higher priority runs first. An unmet condition skips that attempt. Repeated attempts continue on schedule.")
        val guard=form.text("Condition · 1 means always",old?.guard?:"1",lines=2)
        form.show(if(old==null) "Add event" else "Save timing") {
            val id=name()
            require(id.isNotBlank() && model.events.none { it.id==id && it.id!=old?.id }) { "Choose a unique event name" }
            fun time(value:String):Long=value.toLongOrNull()?.takeIf { it in 0..ProcessModel.LIMIT }
                ?:error("Times must be non-negative whole numbers up to 10¹⁵")
            val times=count().toIntOrNull()?.takeIf { it in 1..ProcessEngine.MAX_EVENTS } ?:error("Check the number of attempts")
            require(times==1 || time(period())>0) { "Repeated attempts need a positive interval" }
            NumericRule.compile(guard())
            val after=trigger().takeIf { it!="Simulation start" }?.removePrefix("After ")
            val spec=Event(id,old?.outcomes ?: listOf(Outcome("Default",emptyMap())),
                after,time(delay()),time(period()),times,order().toIntOrNull() ?:error("Enter a whole priority"),guard(),time(wait()))
            val rows=if(index==null) model.events+spec else model.events.replacing(index,spec).map {
                if(it.after==old?.id && it.after!=null) it.copy(after=id) else it
            }
            val lookup=rows.associate { it.id to it.after }
            var cursor:String?=after
            val visited=mutableSetOf(id)
            while(cursor!=null) {
                require(visited.add(cursor)) { "The selected trigger introduces a cycle" }
                cursor=lookup[cursor]
            }
            require(rows.size<=512) { "Too many event definitions" }
            change(model.copy(events=rows))
            showEvent(index ?: rows.lastIndex)
        }
    }
    fun showEvent(index:Int) {
        val step=model.events[index]
        with(page) {
            page(step.id,"EVENT","Design",home)
            val info=card()
            label(step.after?.let { "After $it" } ?: "From simulation start",info,15,mint,true)
            label("Delay "+step.delay+"  ·  "+step.repetitions+" attempt(s)  ·  Interval "+step.period,info)
            label("Cooldown "+step.cooldown+"  ·  Priority "+step.priority,info)
            label("Condition    "+step.guard,info,15,ink)
            action("Edit timing and condition",Style.LINK,info) { event(index) }
            heading("Possible outcomes")
            label("One outcome is sampled per successful trigger. Weights can be formulas. All assignments read the same starting values.")
            step.outcomes.forEachIndexed { at,outcome ->
                val panel=card()
                heading(outcome.name,panel)
                label("Weight    "+outcome.weight,panel,15,mint)
                if(outcome.assign.isEmpty()) label("No value changes",panel)
                outcome.assign.forEach { (key,value) ->
                    action("$key  ←  $value",Style.LINK,panel) {
                        choose(key,listOf("Edit change","Remove change")) { choice ->
                            if(choice==0) assignment(index,at,key) else replace(index,at,outcome.copy(assign=outcome.assign-key))
                        }
                    }
                }
                if(outcome.assign.size<model.initial.size) action("Change an input",Style.SECONDARY,panel) { assignment(index,at) }
                action("Edit outcome",Style.LINK,panel) { outcomeForm(index,at) }
                if(step.outcomes.size>1) action("Remove outcome",Style.REMOVE,panel) {
                    confirm("Remove "+outcome.name+"?","This changes the distribution of outcomes.","Remove") {
                        replace(index,at,null)
                    }
                }
            }
            if(step.outcomes.size<128) action("Add outcome") { outcomeForm(index,null) }
            action("Remove event",Style.REMOVE) {
                val dependents=model.events.filter { it.after==step.id }
                require(dependents.isEmpty()) { "First update "+dependents.joinToString { it.id } }
                confirm("Remove "+step.id+"?","This also removes its outcomes.","Remove") {
                    change(model.copy(events=model.events-step))
                    home()
                }
            }
            primary("Done",home)
        }
    }

    private fun replace(step:Int,at:Int?,effect:Outcome?) {
        val current=model.events[step]
        val next=current.outcomes.toMutableList()
        if(effect==null) next.removeAt(requireNotNull(at))
        else if(at==null) next.add(effect) else next[at]=effect
        change(model.copy(events=model.events.replacing(step,current.copy(outcomes=next))))
        showEvent(step)
    }
    private fun outcomeForm(step:Int,at:Int?) {
        val outcomes=model.events[step].outcomes
        val current=at?.let { outcomes[it] }
        val form=page.Sheet("Outcome")
        val name=form.text("Name",current?.name.orEmpty(),max=96)
        val weight=form.text("Weight or expression",current?.weight?:"1")
        form.info("Non-negative weights are relative. At least one outcome must have a positive weight.")
        form.show {
            require(name().isNotBlank() && outcomes.none { it.name==name() && it!=current }) { "Choose a unique name" }
            NumericRule.compile(weight())
            replace(step,at,Outcome(name(),current?.assign.orEmpty(),weight()))
        }
    }
    private fun assignment(step:Int,at:Int,key:String?=null) {
        val outcome=model.events[step].outcomes[at]
        val form=page.Sheet("Change an input")
        val choices=(model.initial.keys-outcome.assign.keys+listOfNotNull(key)).toList()
        val target=form.select("Input",choices,key)
        val value=form.text("New value or expression",outcome.assign[key].orEmpty(),lines=2)
        form.info("Use the input name to refer to its value before this event.")
        form.show {
            NumericRule.compile(value())
            val updated=outcome.assign.toMutableMap()
            if(key!=null) updated.remove(key)
            updated[target()]=value()
            replace(step,at,outcome.copy(assign=updated))
        }
    }
}
