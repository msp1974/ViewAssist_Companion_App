package com.msp1974.vacompanion.utils

import com.msp1974.vacompanion.device.authentication.IAuthenticationService
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/*
 * What the kiosk WebView does with a URL it is asked to navigate to. Pure (no Android classes) so
 * it can be unit tested; CustomWebViewClient acts on the result.
 *
 * Logging in to Home Assistant through an identity provider (hass-oidc-auth) takes the WebView
 * through several pages, some on Home Assistant and some on the provider's own host(s):
 *
 *   /auth/authorize -> 302 /auth/oidc/welcome -> /auth/oidc/redirect       (Home Assistant)
 *   the identity provider's login pages                                    (other origins)
 *   /auth/oidc/callback?code=..&state=..   (a code, but NOT ours)          (Home Assistant)
 *   /auth/authorize?...&skip_oidc_redirect=true                            (Home Assistant)
 *   http(s)://vaca.homeassistant/?code=..                                   (ours: capture it)
 *
 * so Home Assistant's /auth/ pages must load, the provider's pages must load while a login is
 * under way, and only a redirect to the app's own client id is an auth code to exchange.
 *
 * Any other same-origin navigation is cancelled, as it always was. Dashboards navigate to their own
 * address from script (View Assist does, every few seconds); letting those load reloads the page
 * over and over, and the page asks for a token each time.
 */

enum class UrlAction {
    /** The redirect to the app's client id: take its `code` and exchange it for a token. */
    CAPTURE_AUTH_CODE,

    /** Let the WebView load it. */
    LOAD_IN_WEBVIEW,

    /** Cancel it and do nothing: a Home Assistant page navigating to its own address. */
    IGNORE,

    /** `app://<package>`: start that app. */
    LAUNCH_APP,

    /** `intent:...`: start that intent. */
    LAUNCH_INTENT,

    /** Anything else, such as a link to another site: hand it to the system (a browser). */
    OPEN_EXTERNALLY,
}

private const val APP_PREFIX = "app://"
private const val INTENT_PREFIX = "intent:"

/**
 * Whether a navigation inside a frame (an iframe on a dashboard) is left to the frame. Everything
 * above - cancelling a page that reloads itself, sending links to the browser, the login hand-off -
 * is about the page the app shows. A frame has its own pages and links, including another Home
 * Assistant dashboard and its login, so an ordinary web address is simply loaded in the frame. The
 * app:// and intent: schemes still go through [classifyUrl].
 */
fun isFrameNavigationAllowed(url: String): Boolean {
    if (url.startsWith(APP_PREFIX, ignoreCase = true) || url.startsWith(INTENT_PREFIX, ignoreCase = true)) return false
    return url.toHttpUrlOrNull() != null
}

/**
 * Decides what to do with [url]. [haBaseUrl] is the Home Assistant address the device uses and
 * [loginInProgress] is true from the moment a Home Assistant login page starts loading until the
 * login finishes.
 */
fun classifyUrl(url: String, haBaseUrl: String, loginInProgress: Boolean): UrlAction {
    if (url.startsWith(APP_PREFIX, ignoreCase = true)) return UrlAction.LAUNCH_APP
    if (url.startsWith(INTENT_PREFIX, ignoreCase = true)) return UrlAction.LAUNCH_INTENT

    val parsed = url.toHttpUrlOrNull() ?: return UrlAction.OPEN_EXTERNALLY
    // The host, not a substring: a provider URL that merely mentions the client id in its query
    // (redirect_uri=...) is not the redirect back to the app.
    if (parsed.host.equals(IAuthenticationService.CLIENT_ID, ignoreCase = true)) {
        return UrlAction.CAPTURE_AUTH_CODE
    }
    if (isSameOrigin(parsed, haBaseUrl)) {
        return if (isAuthPath(parsed)) UrlAction.LOAD_IN_WEBVIEW else UrlAction.IGNORE
    }
    if (loginInProgress) return UrlAction.LOAD_IN_WEBVIEW
    return UrlAction.OPEN_EXTERNALLY
}

/** True if [url] has the same scheme, host and port as [haBaseUrl]; the path is not compared. */
fun isSameOrigin(url: String?, haBaseUrl: String): Boolean {
    val parsed = url?.toHttpUrlOrNull() ?: return false
    return isSameOrigin(parsed, haBaseUrl)
}

private fun isSameOrigin(url: HttpUrl, haBaseUrl: String): Boolean {
    val ha = haBaseUrl.toHttpUrlOrNull() ?: return false
    // HttpUrl lower-cases the host and fills in the default port, so https://h and https://h:443
    // are the same origin and h.example.com.evil.test or h:81234 are not.
    return url.scheme == ha.scheme && url.host == ha.host && url.port == ha.port
}

/** A Home Assistant page that is part of logging in: /auth/authorize or /auth/oidc/... */
fun isHaLoginPage(url: String?, haBaseUrl: String): Boolean {
    val parsed = url?.toHttpUrlOrNull() ?: return false
    if (!isSameOrigin(parsed, haBaseUrl)) return false
    val path = parsed.encodedPath
    return path == "/auth/authorize" || path.startsWith("/auth/oidc/")
}

/** Any Home Assistant page under /auth/ (login, authorize, the OIDC pages). */
fun isHaAuthPage(url: String?, haBaseUrl: String): Boolean {
    val parsed = url?.toHttpUrlOrNull() ?: return false
    return isSameOrigin(parsed, haBaseUrl) && isAuthPath(parsed)
}

private fun isAuthPath(url: HttpUrl) =
    url.encodedPath == "/auth" || url.encodedPath.startsWith("/auth/")
