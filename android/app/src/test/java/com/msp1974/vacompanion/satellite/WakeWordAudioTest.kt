package com.msp1974.vacompanion.satellite

import kotlinx.serialization.json.Json
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordAudioTest {
    @Test
    fun offerIsOptInAndComparesHumanPhrases() {
        val offer = WakeWordAudioOffer()
        assertFalse(offer.supports("Okay Nabu"))
        offer.update(Json.parseToJsonElement("""["  oKaY nAbU  ",42,{},null,""]"""))
        assertTrue(offer.supports(" Okay Nabu "))
        assertFalse(offer.supports("okay_nabu"))
        assertFalse(offer.supports("42"))
        assertFalse(offer.supports(""))
        assertFalse(WakeWordAudioOffer().supports("Okay Nabu"))

        offer.update(Json.parseToJsonElement("[]"))
        assertFalse(offer.supports("Okay Nabu"))
    }
}
