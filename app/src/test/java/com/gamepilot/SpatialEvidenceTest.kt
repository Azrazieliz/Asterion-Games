package com.gamepilot

import org.junit.Assert.*
import org.junit.Test

class SpatialEvidenceTest {
    private fun line(label:String,x:Int,y:Int,w:Int=80,h:Int=26)=
        SpatialEvidence.Observation(label,SpatialEvidence.Box(x,y,x+w,y+h))

    @Test fun multilingualFullWidthAndNearbyOcrBoxesAgreeWithoutMergingNeighbors() {
        val result=SpatialEvidence.fuse(1080,1900,listOf(
            line("Ｆｒｅｅ　１",10,40), line("free 1",12,41), line("Free  1",9,39),
            line("Free 1",93,41), line("Free 1",10,72)))
        assertEquals(3,result.lines.size)
        assertTrue(result.ambiguous.isEmpty())
        assertFalse(result.conflictingCount)
    }

    @Test fun mismatchedBalanceDoesNotCreditOrAuthorizeEitherReading() {
        val evidence=listOf(line("Stamina 5",85,130),line("Stamina 50",83,131))
        for(order in listOf(evidence,evidence.reversed())) {
            val result=SpatialEvidence.fuse(200,340,order)
            assertTrue(result.conflictingCount)
            assertEquals(evidence.map { it.box }.toSet(),result.ambiguous)
        }
    }

    @Test fun overlappingAndClippedControlsKeepRiskEvidenceAndBlockSelection() {
        val result=SpatialEvidence.fuse(400,200,listOf(line("Buy",5,15),line("Claim",6,15),
            line("Confirm",370,65),line("Inventory",150,140)))
        assertEquals(4,result.lines.size)
        assertEquals(3,result.ambiguous.size)
        assertFalse(result.conflictingCount)
    }

    @Test fun panelDoesNotMaskGridCellsOrConflateRepeatedActions() {
        val panel=line("Inventory",0,0,1080,2000)
        val grid=(0 until 500).flatMap {
            val cell=line("Select",(it%10)*106, (it/10)*40)
            listOf(cell,cell.copy(label="SELECT"))
        }
        val result=SpatialEvidence.fuse(1080,2000,grid+panel)
        assertEquals(501,result.lines.size)
        assertTrue(result.ambiguous.isEmpty())
    }
}
