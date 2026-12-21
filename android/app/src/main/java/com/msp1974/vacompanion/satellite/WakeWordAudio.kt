package com.msp1974.vacompanion.satellite

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

data class WakeWordAudio(val phrase: String, val boundarySamples: Int)

internal class WakeWordAudioOffer {
    @Volatile private var phrases = emptyList<String>()

    fun update(value: JsonElement?) {
        phrases = (value as? JsonArray).orEmpty().mapNotNull {
            (it as? JsonPrimitive)?.takeIf { phrase -> phrase.isString }
                ?.content?.trim()?.takeIf(String::isNotEmpty)
        }
    }

    fun supports(phrase: String) = phrases.any { it.equals(phrase.trim(), ignoreCase = true) }
}
