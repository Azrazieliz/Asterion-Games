package com.gamepilot

import com.gamepilot.IdentityEvidence.Decision.*
import org.junit.Assert.*
import org.junit.Test

class IdentityEvidenceTest {
    private val reader = IdentityEvidence()
    private fun read(at: Long, label: String = "UID: player77", linked: String? = "player77") =
        reader.inspect(listOf(label), at, at, linked)

    @Test fun ambiguousAndForeignIdsHoldBeforeAnyActionOrLearning() {
        assertEquals(CONFLICT, read(10, "UID: player77  User ID: guest123").decision)
        assertEquals(CONFLICT, read(2000, "玩家ID：12345").decision)
        assertEquals(CANDIDATE, read(3500).decision)
        assertEquals(CONFLICT, read(4000, "UID: guest123").decision)
        assertEquals(CANDIDATE, read(4500).decision)
        assertEquals(CONFIRMED, read(5400).decision)
    }

    @Test fun staleDuplicateAndReorderedFramesCannotConfirmIdentity() {
        assertEquals(CANDIDATE, read(2000).decision)
        assertEquals(NONE, read(2000).decision)
        assertEquals(NONE, read(1000).decision)
        assertEquals(NONE, reader.inspect(listOf("UID: player77"), 3000, 8000, null).decision)
        assertEquals(NONE, reader.inspect(listOf("UID: player77"), 8001, 8000, null).decision)
        assertEquals(CANDIDATE, read(13000).decision)
        assertEquals(CANDIDATE, read(13899).decision)
        assertEquals(CONFIRMED, read(13900).decision)
    }

    @Test fun localizedSplitAndInlineLabelsCanCorroborateOneAnother() {
        assertEquals(CANDIDATE, reader.inspect(listOf("ユーザーID：", "１２３４５"), 0, 0, null).decision)
        assertEquals("12345", read(1100, "玩家ID：12345", null).player)
        assertEquals(setOf("12345"), IdentityEvidence.identifiers(listOf("Profile", "ID: 12345")))
    }

    @Test fun arbitraryIdsButtonsAndTruncatedTokensAreNotAccountEvidence() {
        assertTrue(IdentityEvidence.identifiers(listOf("ID: 12345", "fluid 12345", "Account ID", "Settings",
            "uid: " + "2".repeat(33), "Player", "12345")).isEmpty())
    }
}
