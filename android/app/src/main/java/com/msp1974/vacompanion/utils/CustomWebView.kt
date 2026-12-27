package com.msp1974.vacompanion.utils

import androidx.core.net.toUri
import android.annotation.SuppressLint
import kotlin.jvm.JvmOverloads
import android.content.Context
import android.view.MotionEvent
import android.content.res.Resources.NotFoundException
import android.util.AttributeSet
import android.webkit.*
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebSettingsCompat.DARK_STRATEGY_PREFER_WEB_THEME_OVER_USER_AGENT_DARKENING
import androidx.webkit.WebViewFeature
import com.msp1974.vacompanion.device.sensors.NetworkStatus
import com.msp1974.vacompanion.jsinterface.ViewAssistCallback
import com.msp1974.vacompanion.jsinterface.WebAppInterface
import com.msp1974.vacompanion.jsinterface.WebViewJavascriptInterface
import com.msp1974.vacompanion.settings.PageLoadingStage
import com.msp1974.vacompanion.broadcasts.BroadcastSender
import com.msp1974.vacompanion.device.DeviceManager
import com.msp1974.vacompanion.device.authentication.AuthenticationException
import com.msp1974.vacompanion.jsinterface.ExternalAuthCallback
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.json.JSONObject
import timber.log.Timber

@SuppressLint("SetJavaScriptEnabled", "ViewConstructor")
class CustomWebView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : WebView(context, attrs, defStyleAttr) {

    private val job = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.Default + job)

    private lateinit var customWebviewClient: CustomWebViewClient
    private lateinit var deviceManager: DeviceManager
    private val config get() = deviceManager.config
    private var reAuthRequired: Boolean = false
    private var revokeRequired: Boolean = false

    private val gestureDetector = WebViewGestureDetector()
    private val log = Logger()
    private var requestDisallow = false
    private var gestureCancelSent = false
    private val androidInterface: Any = object : Any() {
        @JavascriptInterface
        fun requestScrollEvents() {
            requestDisallow = true
        }
    }

    fun setOnGestureListener(listener: WebViewGestureDetector.OnGestureListener) {
        gestureDetector.setOnGestureListener(listener)
    }

    fun initialise(deviceManager: DeviceManager, customWebViewClient: CustomWebViewClient) {
        log.d("Initialising WebView")

        this.deviceManager = deviceManager
        this.customWebviewClient = customWebViewClient

        webViewClient = customWebViewClient
        setFocusable(true)
        setFocusableInTouchMode(true)

        setRendererPriorityPolicy(RENDERER_PRIORITY_IMPORTANT, false)
        setLayerType(LAYER_TYPE_HARDWARE, null)

        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            javaScriptCanOpenWindowsAutomatically = true
            allowFileAccess = true
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            safeBrowsingEnabled = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            textZoom = 100
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = false
            displayZoomControls = false
            cacheMode = WebSettings.LOAD_DEFAULT

            webChromeClient = CustomWebChromeClient(context)
        }

        refreshDarkMode(config.darkMode)

        // Add JS interfaces
        removeJavascriptInterface("Android")
        addJavascriptInterface(androidInterface, "Android")

        if (webViewClient::class == CustomWebViewClient::class) {
            val webViewClientA = webViewClient as CustomWebViewClient
            removeJavascriptInterface("ViewAssistApp")
            addJavascriptInterface(WebAppInterface(webViewClientA.config, viewAssistEventHandler), "ViewAssistApp")

            removeJavascriptInterface("externalApp")
            addJavascriptInterface(WebViewJavascriptInterface(this, externalAuthCallback), "externalApp")
        }

        scope.launch {
            deviceManager.networkStatus.collect {
                if (it.status == NetworkStatus.Available) {
                    if (reAuthRequired) {
                        Timber.d("Requesting previously postponed re-authorisation")
                        reAuthRequired = false
                        requestAuthorisation()
                    }
                    if (revokeRequired) {
                        revokeRequired = false
                        safeRevokeSession()
                    }
                }
            }
        }
    }
    

    suspend fun requestAuthorisation(forceRefresh: Boolean = false, view: WebView = this) {
        try {
            if (config.refreshToken.isNotBlank()) {
                deviceManager.authenticationManager.ensureValidSession(forceRefresh)
                withContext(Dispatchers.Main) {
                    callAuthJS(view, true)
                    setPageLoadingState(PageLoadingStage.AUTHORISED)
                }
            } else {
                withContext(Dispatchers.Main) {
                    view.loadUrl(deviceManager.authenticationManager.getExternalAuthUrl())
                }
            }
        } catch (ex: AuthenticationException) {
            Timber.e(ex, "AuthenticationException: Error authenticating with HA")
            if (config.refreshToken.isBlank()) {
                // The refresh token was cleared after repeated rejections - show HA's login.
                Timber.w("Refresh token cleared, loading HA login screen")
                withContext(Dispatchers.Main) {
                    view.loadUrl(deviceManager.authenticationManager.getExternalAuthUrl())
                }
                return
            }
            BroadcastSender.sendBroadcast(
                config.context,
                BroadcastSender.TOAST_MESSAGE,
                "Error: Unable to authenticate with HomeAssistant - ${ex.message}"
            )
            withContext(Dispatchers.Main) {
                // Home Assistant's external-auth contract requires an explicit failure.
                // Never inject the previous token after a failed refresh.
                callAuthJS(view, false)
            }
        } catch (ex: Exception) {
            Timber.e(ex, "Exception: Error authenticating -> $ex")
        }
    }

    /**
     * revokeSession() can itself throw (e.g. an AuthenticationException wrapping a network/TLS
     * failure against a misconfigured HA URL) - calls from an unguarded coroutine launch, or from
     * inside another catch block, need this instead of a bare call so a failed revoke can't crash
     * the app. Losing the server-side revoke here is harmless: the token isn't cleared locally
     * until the call succeeds (see AuthenticationManager.revokeSession()), so nothing is left in
     * an inconsistent state - it'll simply be retried the next time a revoke is requested.
     */
    private suspend fun safeRevokeSession() {
        try {
            deviceManager.authenticationManager.revokeSession()
        } catch (ex: Exception) {
            Timber.e(ex, "Error revoking HA session")
        }
    }


    val externalAuthCallback = object : ExternalAuthCallback {
        // These arrive on the JavaBridge thread, so the page is checked on the main thread. The
        // externalApp interface is on every page this WebView shows, including the identity
        // provider's during an OIDC login: only Home Assistant's own pages may use it.
        override fun onRequestExternalAuth(view: WebView, payload: String) {
            post {
                if (!isShowingHomeAssistant()) {
                    Timber.w("Ignored an external auth request from a page that is not Home Assistant: ${view.url?.substringBefore('?')}")
                    return@post
                }
                if (deviceManager.networkStatus.value.status == NetworkStatus.Available) {
                    val json = Json { ignoreUnknownKeys = true }
                    val payloadJson = json.parseToJsonElement(payload).jsonObject
                    val forceRefresh = payloadJson["force"]?.jsonPrimitive?.boolean ?: false
                    scope.launch {
                        requestAuthorisation(forceRefresh, view)
                    }
                } else {
                    Timber.w("Requested authentication with HA while network was unavailable")
                    reAuthRequired = true
                }
            }
        }
        override fun onRequestRevokeExternalAuth(view: WebView) {
            post {
                if (!isShowingHomeAssistant()) {
                    Timber.w("Ignored an external auth revoke from a page that is not Home Assistant: ${view.url?.substringBefore('?')}")
                    return@post
                }
                if (deviceManager.networkStatus.value.status == NetworkStatus.Available) {
                    scope.launch {
                        safeRevokeSession()
                    }
                } else {
                    Timber.w("Requested authentication revoke when network unavailable")
                }
            }
        }

    }

    private fun callAuthJS(view: WebView, success: Boolean) {
        // The access token goes to Home Assistant's own pages only, never to whatever else is
        // showing (the identity provider's login page, say).
        if (!isSameOrigin(view.url, deviceManager.authenticationManager.getBaseUrl().toString())) {
            Timber.w("Not giving the access token to a page that is not Home Assistant: ${view.url?.substringBefore('?')}")
            return
        }
        val script = if (success) {
            val tokenExpiry = ((config.tokenExpiry - System.currentTimeMillis()) / 1000).toInt().coerceAtLeast(0)
            "window.externalAuthSetToken(true, {\n" +
                "\"access_token\": \"${config.accessToken}\",\n" +
                "\"expires_in\": $tokenExpiry\n" +
                "});"
        } else {
            "window.externalAuthSetToken(false);"
        }
        view.evaluateJavascript(script, null)
        // A dashboard in an iframe asks for a token the same way and waits for its own callback
        // (#197, see FrameAuth), which the call above does not reach.
        val expiresIn = ((config.tokenExpiry - System.currentTimeMillis()) / 1000).toInt().coerceAtLeast(0)
        view.evaluateJavascript(FrameAuth.deliveryScript(success, config.accessToken, expiresIn), null)
    }

    val viewAssistEventHandler = object : ViewAssistCallback {
        override fun onEvent(event: String, data: String) {
            //if (event == "location-changed") {
            //    Handler(Looper.getMainLooper()).post({
            //        setPageLoadingState(PageLoadingStage.LOADED)
            //    })
            //}
            Timber.d("Event received: $event, $data")
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val gestureHandled = gestureDetector.onTouchEvent(event, height)
        if (requestDisallow) {
            requestDisallowInterceptTouchEvent(true)
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> requestDisallow = false
        }

        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            gestureCancelSent = false
        }

        // Once a native gesture (L-gesture / 2-finger bottom swipe) has been recognised, stop
        // feeding the page and send it a single ACTION_CANCEL so it does not keep a dangling
        // touch/pinch in progress. Multi-pointer events are otherwise passed through untouched
        // (incl. ACTION_POINTER_DOWN/UP) so pages can use pinch-zoom and other multi-touch.
        if (gestureHandled) {
            if (!gestureCancelSent) {
                gestureCancelSent = true
                val cancel = MotionEvent.obtain(event)
                cancel.action = MotionEvent.ACTION_CANCEL
                super.onTouchEvent(cancel)
                cancel.recycle()
            }
            return true
        }

        return super.onTouchEvent(event)
    }

    fun refreshDarkMode(isDark: Boolean) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(settings, isDark)
        } else if (WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK)) {
            WebSettingsCompat.setForceDark(
                settings,
                if (isDark) WebSettingsCompat.FORCE_DARK_ON else WebSettingsCompat.FORCE_DARK_OFF
            )
        }

        if (isDark && WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK_STRATEGY)) {
            WebSettingsCompat.setForceDarkStrategy(
                settings,
                DARK_STRATEGY_PREFER_WEB_THEME_OVER_USER_AGENT_DARKENING
            )
        }
    }

    fun setZoomLevel(level: Int) {
        if (level == 0) {
            settings.useWideViewPort = true
        } else {
            settings.useWideViewPort = false
            setInitialScale(level)
        }

    }

    fun setTextSize(level: Int) {
        if (level == 0) {
            settings.textZoom = 100
        } else {
            settings.textZoom = level
        }

    }

    fun setPageLoadingState(stage: PageLoadingStage) {
        val w = webViewClient as CustomWebViewClient
        w.setPageLoadingState(stage)
    }

    fun refresh() {
        val url = deviceManager.authenticationManager.getHAUrl()
        log.d("CustomWebView - refresh -> Loading URL: $url")
        loadUrl(url)
    }

    /**
     * Navigates to [target]. A full URL (one with a scheme and host) is loaded as given.
     *
     * Anything else is a path within Home Assistant. If a Home Assistant page is already showing,
     * the frontend's own router is asked to change location via JS, which transitions between
     * views without reloading the page or re-authenticating. Otherwise (nothing loaded yet, or
     * some other site is showing) the path is appended to the HA base URL and loaded, with
     * external_auth=1 so the frontend authenticates through the app as it does for [refresh].
     */
    fun navigate(target: String) {
        val trimmed = target.trim()
        if (trimmed.isEmpty()) return

        val parsed = trimmed.toUri()
        if (parsed.scheme != null && !parsed.host.isNullOrEmpty()) {
            log.d("CustomWebView - navigate -> Loading URL: $trimmed")
            post { loadUrl(trimmed) }
            return
        }

        val path = "/" + trimmed.trimStart('/')
        post {
            if (isShowingHomeAssistant()) {
                log.d("CustomWebView - navigate -> Changing HA location to: $path")
                // Same mechanism the HA frontend's own navigate() uses: push the new location
                // and notify its router.
                evaluateJavascript(
                    "(function(){" +
                        "history.pushState(null, \"\", ${JSONObject.quote(path)});" +
                        "window.dispatchEvent(new CustomEvent(\"location-changed\", {detail: {replace: false}}));" +
                        "})();",
                    null
                )
            } else {
                val base = deviceManager.authenticationManager.getBaseUrl().toString().removeSuffix("/")
                val full = "$base$path".toUri()
                val url = if (full.getQueryParameter("external_auth") == null) {
                    full.buildUpon().appendQueryParameter("external_auth", "1").build().toString()
                } else {
                    full.toString()
                }
                log.d("CustomWebView - navigate -> Loading URL: $url")
                loadUrl(url)
            }
        }
    }

    private var reconnectJob: Job? = null

    /**
     * After the screen comes on, makes sure a dashboard stuck on "connection lost" reconnects
     * (#333, see [HaReconnect]). Does nothing when Home Assistant is connected, so it is safe to call
     * on every wake. A newer call replaces one still waiting.
     *
     * With [force] the first try sends the visibility event whether or not HA looks connected, for
     * when the page has just been started again and may be waiting for exactly that.
     */
    fun reconnectHaIfDisconnected(reason: String, force: Boolean = false) {
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(HaReconnect.INITIAL_DELAY_MS)
            // Until the forced event has gone (the page may still be hidden or coming up).
            var forcePending = force
            for (attempt in 1..HaReconnect.MAX_ATTEMPTS) {
                val outcome = withContext(Dispatchers.Main) {
                    if (!isShowingHomeAssistant()) {
                        HaReconnect.Outcome.NOT_HOME_ASSISTANT
                    } else {
                        suspendCancellableCoroutine { cont ->
                            val script = if (forcePending) HaReconnect.FORCE_SCRIPT else HaReconnect.SCRIPT
                            evaluateJavascript(script) { cont.resume(HaReconnect.parse(it)) }
                        }
                    }
                }
                if (outcome == HaReconnect.Outcome.DISPATCHED) {
                    if (forcePending) {
                        forcePending = false
                        Timber.i("Sent the page a visibilitychange after $reason")
                    } else {
                        Timber.i("Home Assistant was disconnected after $reason: asked the page to reconnect (attempt $attempt of ${HaReconnect.MAX_ATTEMPTS})")
                    }
                }
                // After the forced event, carry on: check that it did connect.
                if (outcome.done) break
                delay(HaReconnect.RETRY_INTERVAL_MS)
            }
        }
    }

    // True if the page currently in the WebView is served by the configured HA server.
    private fun isShowingHomeAssistant(): Boolean =
        isSameOrigin(url, deviceManager.authenticationManager.getBaseUrl().toString())

    companion object {
        fun getView(context: Context): CustomWebView {
            return try {
                CustomWebView(context)
            } catch (e: NotFoundException) {
                CustomWebView(context.applicationContext)
            }
        }
    }
}
