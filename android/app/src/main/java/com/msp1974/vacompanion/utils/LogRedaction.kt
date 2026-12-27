package com.msp1974.vacompanion.utils

/** Hides secrets in text that is about to be logged. */
object LogRedaction {
    private val json = Regex("""(immich_api_key"\s*:\s*")[^"]*""")
    private val map = Regex("""(immich_api_key=)[^,}\s]*""")

    fun redact(text: String): String = map.replace(json.replace(text, "$1***"), "$1***")
}
