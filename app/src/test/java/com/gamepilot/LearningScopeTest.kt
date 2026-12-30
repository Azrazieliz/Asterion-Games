package com.gamepilot

import org.junit.Assert.*
import org.junit.Test

class LearningScopeTest {
    private val game=GameProfile(27,"A","com.example.first",3,14,false,emptyList())
    private val edition=Edition(27,"EU")

    @Test fun installationChangesDoNotAdoptLegacyResultsByProfileNumber() {
        val original=LearningScope.identity(game,edition)
        assertEquals("",LearningScope.select(game,edition,original))
        val replacement=game.copy(packageName="com.example.second")
        assertNotEquals("",LearningScope.select(replacement,edition,original))
        assertNotEquals("",LearningScope.select(game,Edition(27,"NA"),original))
        assertEquals("",LearningScope.select(game.copy(hour=6,title="Original"),edition,original))
    }

    @Test fun distinctProfilesAndFreshTokensDoNotShareTrajectories() {
        val secondary=AccountProfiles.create(listOf(game),game,"Two","World 1",edition)
        val old=LearningScope.identity(secondary,edition)
        val fresh=AccountProfiles.create(listOf(game),game,"Two","World 1",edition)
        assertNotEquals(old,LearningScope.identity(fresh,edition))
        assertNotEquals("",LearningScope.select(secondary,edition,old))
        assertTrue(LearningScope.valid(old))
        assertFalse(LearningScope.valid("admin@two"))
        assertFalse(LearningScope.valid("a".repeat(63)))
    }
}
