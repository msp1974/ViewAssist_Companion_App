package com.msp1974.vacompanion.utils

/**
 * Gets a Home Assistant dashboard that is still showing "connection lost" after the screen comes
 * back on to reconnect (#333).
 *
 * When the screen goes off the frontend gets `visibilitychange` (hidden) and holds off reconnecting
 * until it gets the matching visible event. On some devices (Amazon Fire tablets in particular) the
 * WebView never delivers it on wake, so the page is visible but waits for ever. Dispatching the
 * event ourselves is what the frontend is waiting for.
 *
 * Two guards, so it does no harm elsewhere: nothing is sent while the page is hidden (the frontend
 * would just suspend again), and nothing unless the frontend itself says it is disconnected. There
 * is deliberately no page reload: if Home Assistant is restarting, a reload would land on an error
 * page and stay there.
 *
 * Pure, so it can be unit tested; CustomWebView runs it.
 */
object HaReconnect {
    // Wait a moment after the screen comes on: the WebView reports itself visible a little later.
    const val INITIAL_DELAY_MS = 400L

    // One wake in five needed a second try, so keep trying for a few seconds while still down.
    const val RETRY_INTERVAL_MS = 2000L
    const val MAX_ATTEMPTS = 6

    /** Returns what it found, one of the [Outcome] words. */
    const val SCRIPT = """
        (function () {
          if (document.hidden) { return 'hidden'; }
          var ha = document.querySelector('home-assistant');
          var hass = ha && ha.hass;
          if (!hass) { return 'no-hass'; }
          if (hass.connected !== false) { return 'connected'; }
          document.dispatchEvent(new Event('visibilitychange'));
          return 'dispatched';
        })();
    """

    /**
     * For when the page has just been started again (the screen saver ended): tell the frontend it
     * is visible whether or not it thinks it is connected, since it may be waiting for exactly that
     * event. Still never when the page is hidden, and the same words come back.
     */
    const val FORCE_SCRIPT = """
        (function () {
          if (document.hidden) { return 'hidden'; }
          var ha = document.querySelector('home-assistant');
          if (!ha || !ha.hass) { return 'no-hass'; }
          document.dispatchEvent(new Event('visibilitychange'));
          return 'dispatched';
        })();
    """

    enum class Outcome {
        /** Home Assistant says it is connected: nothing to do, stop. */
        CONNECTED,

        /** It was disconnected and the visibility event was sent: check again shortly. */
        DISPATCHED,

        /** The page is hidden or the frontend isn't up yet: check again shortly. */
        WAITING,

        /** Not a Home Assistant page (a login page, say): nothing to do, stop. */
        NOT_HOME_ASSISTANT;

        /** True when there is no point checking again. */
        val done: Boolean get() = this == CONNECTED || this == NOT_HOME_ASSISTANT
    }

    /** Reads what `evaluateJavascript` hands back: the script's string result as JSON, or "null". */
    fun parse(raw: String?): Outcome = when (raw?.trim()?.trim('"')) {
        "connected" -> Outcome.CONNECTED
        "dispatched" -> Outcome.DISPATCHED
        else -> Outcome.WAITING
    }
}
