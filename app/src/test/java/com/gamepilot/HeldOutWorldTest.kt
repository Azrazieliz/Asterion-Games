package com.gamepilot

import com.gamepilot.WorldPlanner.Goal
import com.gamepilot.WorldPlanner.Problem
import com.gamepilot.WorldPlanner.Range
import com.gamepilot.WorldPlanner.Rule
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject
import kotlin.random.Random

/** Synthetic environments have no corresponding title, vocabulary, expected
 * answer or action scripts in the app. Simulate independently of search. */
class HeldOutWorldTest {
    private val gate=WorldPlanner.Expression("if(wind<4,1,0)",mapOf("wind" to "gust"))
    private val converter=WorldPlanner.Expression("min(20,old+floor(sqrt_proxy/2)^2)",
        mapOf("old" to "lift","sqrt_proxy" to "span"))
    private val craft=Rule("tension",consume=mapOf("fiber" to 3),produce=mapOf("span" to 2),duration=2)
    private val direct=Rule("dive",consume=mapOf("breath" to 1),produce=mapOf("fiber" to 3),duration=2)
    private val indirect=Rule("braid",consume=mapOf("breath" to 1),produce=mapOf("fiber" to 2,"dye" to 1),duration=2)
    private val launch=Rule("foil",requireFacts=mapOf("span" to Range(2)),consume=mapOf("dye" to 2),
        assign=mapOf("lift" to converter),guard=gate,duration=2,opens=12,closes=39,limit=1)
    private val still=Rule("lee",consume=mapOf("gust" to 3),duration=1,limit=1)
    private val request=Problem(mapOf("gust" to 6L,"breath" to 4L,"span" to 0L,"lift" to 0L,"fiber" to 0L,"dye" to 0L),
        listOf(Goal("lift",Range(4),4,38),Goal("span",Range(4))),listOf(launch,still,craft,direct,indirect),
        reserves=mapOf("breath" to 1),capacities=mapOf("span" to 4),until=38)
    @Test fun changingAHiddenSupplyRuleRequiresReplanningAcrossTimeAndConditionalMechanics() {
        val first=WorldPlanner.solve(request)
        val strategy=requireNotNull(first.plan)
        assertTrue(strategy.steps.last().rule=="foil" && strategy.steps.last().start>=12)
        assertEquals(4L,strategy.result["lift"])
        assertEquals(1L,strategy.result["breath"])
        val changed=request.copy(stock=request.stock+mapOf("fiber" to 1L,"breath" to 3L,"dye" to 1L),
            start=2,rules=listOf(launch,still,craft,direct,indirect.copy(produce=mapOf("fiber" to 1,"dye" to 1))))
        assertNull(WorldPlanner.solve(changed).plan)
        val repair=Rule("kite",consume=mapOf("gust" to 2),produce=mapOf("fiber" to 2),duration=4,limit=1)
        val adapted=requireNotNull(WorldPlanner.solve(changed.copy(rules=changed.rules+repair)).plan)
        assertTrue(adapted.steps.any { it.rule=="kite" })
        assertEquals(4L,adapted.result["lift"])
        assertNull(WorldPlanner.solve(request.copy(until=12)).plan)
        val unknown=WorldPlanner.solve(request.copy(stock=request.stock-"dye"))
        assertNull(unknown.plan)
        assertTrue(unknown.gaps.any { it.fact=="dye" && it.cause==WorldPlanner.Cause.UNKNOWN_BALANCE })
        assertNull(WorldPlanner.solve(request.copy(reserves=mapOf("breath" to 3))).plan)
    }

    @Test fun arbitraryNamesPermutationAndLargeBatchesAreIndependentOfActionOrder() {
        val rng=Random(153881)
        repeat(24) {
            val names=List(5) { "symbol_"+rng.nextLong().toULong().toString(36) }
            val stock=names.associateWith { 0L }+(names[0] to 1000000L)
            val rules=(0 until 4).map { i ->
                Rule("r"+rng.nextInt(),consume=mapOf(names[i] to 2L),produce=mapOf(names[i+1] to 1L))
            }.shuffled(rng)
            val plan=WorldPlanner.solve(Problem(stock,listOf(Goal(names[4],Range(5000L))),rules),budget=200).plan
            assertNotNull(plan)
            val replay=stock.toMutableMap()
            for(step in plan!!.steps) {
                val rule=rules.single { it.id==step.rule }
                val from=rule.consume.keys.single()
                val to=rule.produce.keys.single()
                assertTrue(replay.getValue(from)>=2*step.times)
                replay[from]=replay.getValue(from)-2*step.times
                replay[to]=replay.getValue(to)+step.times
            }
            assertEquals(5000L,replay[names[4]])
            assertEquals(replay,plan.result)
        }
    }

    @Test fun regenerationDeadlinesAndObservationChangesConstrainPlans() {
        val wet=WorldPlanner.Regeneration(first=55,period=40,capacity=3)
        val new=Problem(mapOf("canal" to 0L,"bed" to 0L),listOf(Goal("bed",Range(2))),
            listOf(Rule("sluice",consume=mapOf("canal" to 2),produce=mapOf("bed" to 1),cooldown=60)),
            start=40,until=200,regeneration=mapOf("canal" to wet),waitingCostPerMs=.01)
        val plan=requireNotNull(WorldPlanner.solve(new).plan)
        assertEquals(176L,plan.finish)
        assertTrue(plan.steps.first().rule.isEmpty())
        assertNull(WorldPlanner.solve(new.copy(until=175)).plan)
        assertTrue(runCatching { WorldPlanner.solve(new,admit={false}) }.exceptionOrNull() is InterruptedException)
    }

    @Test fun newLayoutMovingCountersAndAlternativeScreenTopology() {
        val colors=IntArray(240*144) { 0x111823 }
        fun paint(x:Int,y:Int,w:Int,h:Int,color:Int) {
            for(row in y until y+h) colors.fill(color,row*240+x,row*240+x+w)
        }
        repeat(3) { row -> repeat(4) { col -> paint(18+col*50,12+row*32,26,23,0x446aa0+col*9) } }
        paint(22,120,90,6,0x31c050)
        paint(112,120,60,6,0x343a44)
        val layout=LayoutAnalysis.extract(240,144,colors)
        assertTrue(layout.groups.any { it.columns==4 && it.rows==3 })
        assertTrue(layout.meters.any { it.fraction==.6 })
        fun view(time:Long,x:Int,seconds:Int)=SceneFacts.read(time,240,144,listOf(
            SceneFacts.Text("緋色の繊維",x,4,x+44,17),SceneFacts.Text("１９/３０",x+46,3,x+81,18),
            SceneFacts.Text("Breeze 00:01:"+seconds,10,75,122,92),SceneFacts.Text("Open loom",90,96,189,109,ElementRole.CONTROL),
            SceneFacts.Text("Player ID: 123451",40,117,166,128)),layout)
        val before=view(1700,2,43)
        val after=view(2699,92,42)
        assertEquals(mapOf("緋色の繊維" to 19L),after.repeat(before))
        assertEquals(104699L,after.deadlines(before)["breeze"])
        val atlas=SceneAtlas()
        val a=atlas.see(SceneAtlas.Description.from(before),1700)!!
        assertEquals(a,atlas.identify(SceneAtlas.Description.from(after)))
        fun screen(vararg labels:String)=atlas.see(SceneAtlas.Description(labels.toSet(),emptySet(),emptySet(),emptySet()),3000)!!
        val b=screen("fins","chambers")
        val c=screen("torrents","sails")
        val d=screen("canal","foam")
        atlas.observe(a,"open loom",b,4000,300)
        atlas.observe(b,"drift",c,5000,350)
        atlas.observe(a,"shortcut",c,6000,100)
        val restored=SceneAtlas.read(JSONObject(atlas.document().toString()))
        assertEquals("shortcut",restored.routes(a,setOf("sails"),{true}).first().transitions.first().action)
        restored.observe(a,"shortcut",d,7000,100)
        restored.observe(a,"shortcut",d,8000,100)
        assertEquals(listOf("open loom","drift"),restored.routes(a,setOf("sails"),{true}).first().transitions.map { it.action })
        assertTrue(restored.routes(a,setOf("sails"),{ it!="drift" }).isEmpty())
    }
}
