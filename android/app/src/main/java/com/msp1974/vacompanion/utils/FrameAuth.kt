package com.msp1974.vacompanion.utils

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Gives a Home Assistant dashboard shown in an iframe (a View Assist view with an iframe card) its
 * session (#197).
 *
 * Home Assistant's frontend uses external auth whenever `window.externalApp` exists, and the app's
 * bridge object is put in every frame, not just the top page. So the frame asks the app for a token
 * the same way the top page does, and waits for `window.externalAuthSetToken` in its own window
 * to be called. The app called it in the top page only, so the frame waited for ever and its
 * connection failed.
 *
 * [deliveryScript] runs in the top page, after it has been given the token, and calls the same
 * callback in every frame it can reach. Reaching a frame at all (reading its location) is only
 * allowed for one of the same origin, so a frame from another site, a sandboxed frame or a blank
 * one is skipped by the browser itself and never gets the token. Frames are found by walking the
 * page including its shadow roots, as `window.frames` does not list the ones inside Home
 * Assistant's custom elements.
 *
 * Pure, so it can be unit tested; CustomWebView runs it.
 */
object FrameAuth {
    fun deliveryScript(success: Boolean, accessToken: String = "", expiresIn: Int = 0): String {
        val data = buildJsonObject {
            put("access_token", accessToken)
            put("expires_in", expiresIn)
        }
        val call = if (success) "w.externalAuthSetToken(true, $data)" else "w.externalAuthSetToken(false)"
        return """
            (function () {
              var origin = window.location.origin;
              function give(w) {
                try { if (typeof w.externalAuthSetToken === 'function') { $call; } } catch (e) {}
              }
              function visit(w) {
                var found = [];
                (function scan(root) {
                  root.querySelectorAll('*').forEach(function (e) {
                    if (e.tagName === 'IFRAME' || e.tagName === 'FRAME') found.push(e);
                    if (e.shadowRoot) scan(e.shadowRoot);
                  });
                })(w.document);
                found.forEach(function (e) {
                  try {
                    var cw = e.contentWindow;
                    if (cw && cw.location.origin === origin) { give(cw); visit(cw); }
                  } catch (err) {}
                });
              }
              visit(window);
            })();
        """.trimIndent()
    }
}
