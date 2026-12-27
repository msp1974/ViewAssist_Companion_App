package com.msp1974.vacompanion.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebViewUrlPolicyTest {
    private val ha = "https://ha.example.com"
    private val idp = "https://auth.example.org/application/o/authorize/?client_id=abc&state=xyz"

    private fun act(url: String, base: String = ha, login: Boolean = false) = classifyUrl(url, base, login)

    // ---- the whole OIDC flow, in order --------------------------------------------------------

    @Test
    fun oidcFlow() {
        // 1. HA redirects /auth/authorize to the OIDC welcome page, then to the redirect.
        assertEquals(UrlAction.LOAD_IN_WEBVIEW, act("$ha/auth/authorize?client_id=https%3A%2F%2Fvaca.homeassistant&response_type=code"))
        assertEquals(UrlAction.LOAD_IN_WEBVIEW, act("$ha/auth/oidc/welcome", login = true))
        assertEquals(UrlAction.LOAD_IN_WEBVIEW, act("$ha/auth/oidc/redirect", login = true))
        // 2. The identity provider, on its own host(s).
        assertEquals(UrlAction.LOAD_IN_WEBVIEW, act(idp, login = true))
        assertEquals(UrlAction.LOAD_IN_WEBVIEW, act("https://sso.example.org/if/flow/default-authentication-flow/", login = true))
        // 3. The callback has a code that is not ours.
        assertEquals(UrlAction.LOAD_IN_WEBVIEW, act("$ha/auth/oidc/callback?code=abc&state=xyz", login = true))
        // 4. Back to the authorize page, which then finishes.
        assertEquals(UrlAction.LOAD_IN_WEBVIEW, act("$ha/auth/authorize?client_id=http://vaca.homeassistant&redirect_uri=http://vaca.homeassistant&skip_oidc_redirect=true", login = true))
        assertEquals(UrlAction.LOAD_IN_WEBVIEW, act("$ha/auth/oidc/finish", login = true))
        // 5. The redirect to the app's own client id is the code to exchange.
        assertEquals(UrlAction.CAPTURE_AUTH_CODE, act("https://vaca.homeassistant/?code=thecode", login = true))
        assertEquals(UrlAction.CAPTURE_AUTH_CODE, act("http://vaca.homeassistant/?code=thecode", base = "http://192.168.1.5:8123", login = true))
    }

    // ---- what is and isn't the app's auth code ------------------------------------------------

    @Test
    fun clientIdInAHomeAssistantUrlIsNotACode() {
        val encoded = "$ha/auth/authorize?client_id=http%3A%2F%2Fvaca.homeassistant&redirect_uri=http%3A%2F%2Fvaca.homeassistant&skip_oidc_redirect=true"
        val plain = "$ha/auth/authorize?client_id=http://vaca.homeassistant&redirect_uri=http://vaca.homeassistant&skip_oidc_redirect=true"
        for (url in listOf(encoded, plain)) {
            assertEquals(UrlAction.LOAD_IN_WEBVIEW, act(url))
            assertEquals(UrlAction.LOAD_IN_WEBVIEW, act(url, login = true))
        }
    }

    @Test
    fun callbackCodeIsNotOurs() {
        assertEquals(UrlAction.LOAD_IN_WEBVIEW, act("$ha/auth/oidc/callback?code=abc&state=xyz"))
    }

    @Test
    fun providerUrlMentioningTheClientIdIsNotCaptured() {
        val url = "https://auth.example.org/authorize?redirect_uri=https%3A%2F%2Fvaca.homeassistant%2F&code=x"
        assertEquals(UrlAction.LOAD_IN_WEBVIEW, act(url, login = true))
        assertEquals(UrlAction.OPEN_EXTERNALLY, act(url, login = false))
        // Nor is it when the client id is only in the path of another site.
        assertEquals(UrlAction.OPEN_EXTERNALLY, act("https://evil.test/vaca.homeassistant/?code=x"))
        assertEquals(UrlAction.LOAD_IN_WEBVIEW, act("https://evil.test/vaca.homeassistant/?code=x", login = true))
    }

    @Test
    fun dashboardNavigatingToItselfIsCancelled() {
        // View Assist (and others) navigate to their own address from script. Loading these
        // reloaded the page every few seconds, so they are cancelled as they always were.
        assertEquals(UrlAction.IGNORE, act("$ha/view-assist/clock2"))
        assertEquals(UrlAction.IGNORE, act("$ha/lovelace/0?external_auth=1"))
        assertEquals(UrlAction.IGNORE, act("$ha/"))
        assertEquals(UrlAction.IGNORE, act("$ha/view-assist/clock2", login = true))
        assertEquals(UrlAction.IGNORE, act("$ha/authx"))
        assertEquals(UrlAction.IGNORE, act("http://192.168.200.56:8123/view-assist/clock2", base = "http://192.168.200.56:8123"))
    }

    @Test
    fun framesLoadOrdinaryWebAddressesThemselves() {
        assertTrue(isFrameNavigationAllowed("$ha/dashboard-hut/0"))
        assertTrue(isFrameNavigationAllowed("$ha/auth/authorize?client_id=x"))
        assertTrue(isFrameNavigationAllowed("https://other.example.com/page"))
        assertTrue(isFrameNavigationAllowed("HTTP://upper.example.com/"))
    }

    @Test
    fun framesDoNotLaunchAppsOrIntents() {
        assertFalse(isFrameNavigationAllowed("app://com.example.app"))
        assertFalse(isFrameNavigationAllowed("intent://x#Intent;scheme=a;end"))
        assertFalse(isFrameNavigationAllowed("javascript:alert(1)"))
        assertFalse(isFrameNavigationAllowed("not a url"))
    }

    // ---- other sites --------------------------------------------------------------------------

    @Test
    fun providerLoadsInTheWebViewOnlyDuringLogin() {
        assertEquals(UrlAction.LOAD_IN_WEBVIEW, act(idp, login = true))
        assertEquals(UrlAction.OPEN_EXTERNALLY, act(idp, login = false))
    }

    @Test
    fun externalLinkOpensExternallyWhenNotLoggingIn() {
        assertEquals(UrlAction.OPEN_EXTERNALLY, act("https://www.home-assistant.io/docs/"))
        assertEquals(UrlAction.OPEN_EXTERNALLY, act("mailto:someone@example.com"))
        assertEquals(UrlAction.OPEN_EXTERNALLY, act("not a url"))
    }

    @Test
    fun appAndIntentAlwaysWin() {
        for (login in listOf(false, true)) {
            assertEquals(UrlAction.LAUNCH_APP, act("app://com.example.player", login = login))
            assertEquals(UrlAction.LAUNCH_INTENT, act("intent://scan/#Intent;scheme=zxing;end", login = login))
        }
    }

    // ---- same origin --------------------------------------------------------------------------

    @Test
    fun portsAndHostCase() {
        assertTrue(isSameOrigin("https://ha.example.com:443/lovelace", "https://ha.example.com"))
        assertTrue(isSameOrigin("https://ha.example.com/lovelace", "https://ha.example.com:443"))
        assertTrue(isSameOrigin("http://HA.Example.COM:80/", "http://ha.example.com"))
        assertTrue(isSameOrigin("http://ha.local:8123/x", "http://ha.local:8123"))
        assertTrue(isSameOrigin("http://ha.local:8123", "http://ha.local:8123/"))
        assertFalse(isSameOrigin("http://ha.local:8124/x", "http://ha.local:8123"))
        assertFalse(isSameOrigin("http://ha.local/x", "http://ha.local:8123"))
        assertFalse(isSameOrigin("http://ha.example.com/", "https://ha.example.com"))
    }

    @Test
    fun prefixLookAlikesAreOtherOrigins() {
        assertFalse(isSameOrigin("http://ha.local:81234/", "http://ha.local:8123"))
        assertEquals(UrlAction.OPEN_EXTERNALLY, act("http://ha.local:81234/", base = "http://ha.local:8123"))
        assertFalse(isSameOrigin("https://ha.example.com.evil.test/", "https://ha.example.com"))
        assertEquals(UrlAction.OPEN_EXTERNALLY, act("https://ha.example.com.evil.test/", base = "https://ha.example.com"))
        assertFalse(isSameOrigin("https://evil.test/https://ha.example.com", "https://ha.example.com"))
    }

    @Test
    fun badInputIsNotSameOrigin() {
        assertFalse(isSameOrigin(null, ha))
        assertFalse(isSameOrigin("about:blank", ha))
        assertFalse(isSameOrigin("https://ha.example.com/", "not a url"))
    }

    // ---- login pages --------------------------------------------------------------------------

    @Test
    fun loginPages() {
        assertTrue(isHaLoginPage("$ha/auth/authorize?client_id=x", ha))
        assertTrue(isHaLoginPage("$ha/auth/oidc/welcome", ha))
        assertTrue(isHaLoginPage("$ha/auth/oidc/callback?code=a", ha))
        assertFalse(isHaLoginPage("$ha/lovelace/0", ha))
        assertFalse(isHaLoginPage("$ha/auth/token", ha))
        // The same path on another site isn't Home Assistant's login.
        assertFalse(isHaLoginPage("https://auth.example.org/auth/authorize", ha))
        assertFalse(isHaLoginPage("https://ha.example.com.evil.test/auth/authorize", ha))
    }

    @Test
    fun authPages() {
        assertTrue(isHaAuthPage("$ha/auth/authorize", ha))
        assertTrue(isHaAuthPage("$ha/auth/oidc/finish", ha))
        assertFalse(isHaAuthPage("$ha/authx", ha))
        assertFalse(isHaAuthPage("$ha/lovelace", ha))
        assertFalse(isHaAuthPage("https://other.test/auth/authorize", ha))
    }
}
