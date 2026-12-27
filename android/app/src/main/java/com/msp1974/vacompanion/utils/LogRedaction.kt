package com.msp1974.vacompanion.utils

/**
 * Hides what could be used to get at Home Assistant in text that is about to be logged: the
 * signature on a signed address (`authSig`), which is what lets whoever has the address download
 * the file without a login (for the screen saver pictures Home Assistant sends).
 */
object LogRedaction {
    private val signature = Regex("""(authSig=)[^&"'\s,}\]]*""")

    fun redact(text: String): String = signature.replace(text, "$1***")
}
