package com.gamepilot

import org.junit.Assert.*
import org.junit.Test

class AccountProfilesTest {
    private val base=GameProfile(26,"Attack on Time","com.example.game",6,45,true,
        listOf(GameAction.Tap(.2f,.3f)),adaptive=false,serverZone="Asia/Tokyo")
    private fun second()=AccountProfiles.create(listOf(base),base,"Evening","S4",Edition(26,"Global"))

    @Test fun explicitEnrollmentSeparatesLearningWithoutLosingSafetyPolicy() {
        val added=second()
        assertTrue(added.secondary)
        assertEquals(26,added.gameId)
        assertTrue(added.id>GameRoster.titles.size)
        assertTrue(added.actions.isEmpty() && !added.enabled && added.adaptive)
        assertNotEquals(base.binding,added.binding)
        assertNotEquals(second().binding,added.binding)
        assertEquals(base.serverZone,added.serverZone)
        assertTrue(GameKnowledge.candidates(added,GameGoal(GoalType.REWARDS))==
            GameKnowledge.candidates(base,GameGoal(GoalType.REWARDS)))
        assertEquals("S4",added.realm)
    }

    @Test fun missingOrAmbiguousCredentialsDoNotSelectAPlayer() {
        val added=second()
        val group=listOf(base,added)
        assertTrue(AccountProfiles.routable(base,listOf(base)) { null })
        assertFalse(AccountProfiles.routable(added,listOf(added)) { "12345" })
        assertFalse(AccountProfiles.routable(added,group) { if(it.secondary) "12345" else null })
        assertFalse(AccountProfiles.routable(base,group) { "12345" })
        assertTrue(AccountProfiles.routable(added,group) { if(it.secondary) "67890" else "12345" })
        val unrelated=GameProfile(17,"Unrelated",base.packageName,0,0,false,emptyList())
        assertFalse(AccountProfiles.routable(base,group+unrelated) { it.id.toString().padStart(6,'0') })
    }

    @Test fun invalidGroupsAndEditionSubstitutionFailClosed() {
        val added=second()
        val malformed=listOf(listOf(added),listOf(base,added.copy(accountToken="")),
            listOf(base,added.copy(editionCode="JP")),listOf(base,added.copy(packageName="other")),
            listOf(base,added,added.copy(id=301)),listOf(base,added.copy(gameId=22)))
        malformed.forEach { assertTrue(runCatching { AccountProfiles.validate(it) }.isFailure) }
        assertThrows(IllegalArgumentException::class.java) { Edition(22,"Global") }
        assertThrows(IllegalArgumentException::class.java) { Edition(26,"JP") }
        for(invalid in listOf("NA/W","..","_main","JP:unsafe"," ")) {
            assertThrows(IllegalArgumentException::class.java) { Edition(40,invalid) }
        }
        assertNotEquals(Edition(40,"NA-1").key,Edition(40,"NA-2").key)
    }

    @Test fun arbitraryTitlesKeepTheirEditionAndIndependentCalendar() {
        val parent=GameProfile(101,"Unknown","org.example.game101",3,10,false,emptyList())
        val additional=AccountProfiles.create(listOf(parent),parent,"Alt","B7",Edition(101,"EU-2"))
        assertEquals(101,additional.gameId)
        assertEquals("EU-2",additional.editionCode)
        assertEquals(102,additional.id)
        assertNotEquals(parent.calendar.routine,additional.copy(hour=14).calendar.routine)
        assertThrows(IllegalArgumentException::class.java) {
            AccountProfiles.create(listOf(parent,additional),parent,"Alt","B7",Edition(101,"EU-2"))
        }
    }
}
