package com.msp1974.vacompanion.utils

/**
 * Extra logging for tracing a problem in one area, chosen with the "Extra device logging" select in
 * Home Assistant (setting `extra_logging`). Normal logging is unchanged; code that logs more
 * checks [isOn] for its area first. Home Assistant sends the choice each time the device connects,
 * so it isn't stored here, and it is "none" until then.
 */
object ExtraLogging {
    const val NONE = "none"
    const val BT_PROXY = "bt_proxy"

    val ALL = listOf(NONE, BT_PROXY)

    @Volatile
    var selected: String = NONE
        private set

    /** Choose what to log extra; an unknown value means none. */
    fun select(value: String?) {
        selected = normalise(value)
    }

    fun normalise(value: String?): String = if (value in ALL) value!! else NONE

    fun isOn(area: String): Boolean = area != NONE && selected == area
}
