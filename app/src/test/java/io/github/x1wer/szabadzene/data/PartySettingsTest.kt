package io.github.x1wer.szabadzene.data

import io.github.x1wer.szabadzene.data.settings.PartySettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PartySettingsTest {

    @Test
    fun recentNameMovesToFrontWithoutDuplicates() {
        val names = listOf("Anna", "Béla", "Cili")
        assertEquals(listOf("béla", "Anna", "Cili"), PartySettings.withRecentName(names, "  béla "))
        assertEquals(listOf("Dani", "Anna", "Béla", "Cili"), PartySettings.withRecentName(names, "Dani"))
        // Üres név nem kerül a listába.
        assertEquals(names, PartySettings.withRecentName(names, "   "))
    }

    @Test
    fun recentNamesAreCapped() {
        val many = (1..PartySettings.MAX_RECENT_NAMES).map { "N$it" }
        val result = PartySettings.withRecentName(many, "Új")
        assertEquals(PartySettings.MAX_RECENT_NAMES, result.size)
        assertEquals("Új", result.first())
        assertFalse("N${PartySettings.MAX_RECENT_NAMES}" in result)
    }

    @Test
    fun namesRoundTripAndBadTextIsCleaned() {
        val names = listOf("Kati", "Árpád")
        assertEquals(names, PartySettings.decodeNames(PartySettings.encodeNames(names)))
        assertEquals(listOf("Kati"), PartySettings.decodeNames("Kati\n\n kati \n  "))
        assertEquals(emptyList<String>(), PartySettings.decodeNames(null))
    }

    @Test
    fun cleanNameTrimsAndLimitsLength() {
        assertNull(PartySettings.cleanName("  "))
        assertEquals("Zoli", PartySettings.cleanName(" Zoli "))
        assertEquals(PartySettings.MAX_NAME_LENGTH, PartySettings.cleanName("x".repeat(100))!!.length)
    }

    @Test
    fun lockOnlyCountsWhilePartyIsOn() {
        assertFalse(PartySettings(enabled = false, guestLock = true).locked)
        assertTrue(PartySettings(enabled = true, guestLock = true).locked)
    }
}
