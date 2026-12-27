package com.msp1974.vacompanion.utils

import android.annotation.SuppressLint
import android.app.Activity
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.app.AlertDialog
import android.app.Application
import androidx.webkit.WebViewClientCompat
import com.msp1974.vacompanion.R
import com.msp1974.vacompanion.broadcasts.BroadcastSender
import com.msp1974.vacompanion.settings.PageLoadingStage
import com.msp1974.vacompanion.ui.VAViewModel
import timber.log.Timber
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import androidx.core.net.toUri
import androidx.lifecycle.viewModelScope
import com.msp1974.vacompanion.device.authentication.AuthenticationException
import com.msp1974.vacompanion.device.sensors.ActivityEvents
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class CustomWebViewClient(val viewModel: VAViewModel): WebViewClientCompat()  {
    val log = Logger()
    val config = viewModel.deviceManager.config
    private val firebase = FirebaseManager.getInstance(config.context)
    private val resources = viewModel.resources

    companion object {

        private const val APP_PREFIX = "app://"
        private const val ERROR_URL = "file:///android_asset/web/error.html"
    }

    override fun onRenderProcessGone(
        view: WebView,
        detail: RenderProcessGoneDetail?
    ): Boolean {
        log.e("Webview render process gone: $detail")
        var reason = FirebaseManager.RENDER_PROCESS_CRASHED
        if (detail?.didCrash() != true) {
            reason = FirebaseManager.RENDER_PROCESS_KILLED
        }
        firebase.logEvent (reason, mapOf("detail" to detail.toString()))
        try {
            view.reload()
        } catch (e: Exception) {
            log.e("Failed to reload webview: $e")
            // Broadcast to activity to handle webview restart
            BroadcastSender.sendBroadcast(config.context, BroadcastSender.WEBVIEW_CRASH)
        }
        return true
    }

    // True from when a Home Assistant login page starts loading until the login finishes (the
    // app's auth code is captured, or Home Assistant itself loads). While it is set, the identity
    // provider's pages load in this WebView: its state cookie is here, and there may be no other
    // browser on the device.
    @Volatile
    private var loginInProgress = false
        set(value) {
            if (field != value) {
                field = value
                // Someone signing in is using the device (#314).
                ActivityEvents.hold(config, "sign_in", value)
            }
        }

    // Blank if the configured address can't be parsed, which matches no page.
    private fun haBaseUrl(): String =
        try {
            viewModel.deviceManager.authenticationManager.getBaseUrl().toString()
        } catch (_: Exception) {
            ""
        }

    // Navigations inside a frame (an iframe in a dashboard or a View Assist view) are the frame's own
    // business: this client's rules are for the page the app shows. Treated the same, a link or
    // login redirect inside an iframe on Home Assistant was cancelled or sent to the browser.
    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        val url = request.url.toString()
        if (!request.isForMainFrame && isFrameNavigationAllowed(url)) {
            Timber.d("Frame navigation: ${url.substringBefore('?').substringBefore('#')}")
            return false
        }
        @Suppress("DEPRECATION")
        return shouldOverrideUrlLoading(view, url)
    }

    // Returning true cancels the navigation; false lets the WebView carry on with it. (Calling
    // view.loadUrl(url) instead would restart it and lose the redirect/POST context.)
    @Deprecated("Deprecated in Java")
    override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
        try {
            val haBase = haBaseUrl()
            val action = classifyUrl(url, haBase, loginInProgress)
            // The query can hold an auth code or state, so only the host and path are logged.
            Timber.d("URL requested: ${url.substringBefore('?').substringBefore('#')} -> $action (login in progress: $loginInProgress)")
            if (action == UrlAction.LOAD_IN_WEBVIEW) {
                if (isHaLoginPage(url, haBase)) loginInProgress = true
                return false
            }
            if (action == UrlAction.IGNORE) return true

            val pm: PackageManager = config.context.packageManager
            val activityContext = config.context.takeIf { it is Application || it is Activity } ?: return false
            when (action) {
                UrlAction.CAPTURE_AUTH_CODE -> captureAuthCode(view, url)
                UrlAction.LAUNCH_APP -> {
                    Timber.d("Launching the app")
                    val intent = pm.getLaunchIntentForPackage(url.substring(APP_PREFIX.length))
                    if (intent != null) {
                        intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
                        activityContext.startActivity(intent)
                    } else {
                        Timber.w("No intent to launch app found")
                    }
                }
                UrlAction.LAUNCH_INTENT -> {
                    Timber.d("Launching the intent")
                    val intent = Intent.parseUri(url, Intent.URI_INTENT_SCHEME)
                    val intentPackage = intent.`package`?.let { pm.getLaunchIntentForPackage(it) }
                    if (intentPackage == null && !intent.`package`.isNullOrEmpty()) {
                        Timber.w("No app found for intent prefix")
                    } else {
                        activityContext.startActivity(intent)
                    }
                }
                UrlAction.OPEN_EXTERNALLY -> {
                    Timber.d("Launching browser")
                    val browserIntent = Intent(Intent.ACTION_VIEW, url.toUri())
                    browserIntent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    activityContext.startActivity(browserIntent)
                }
                UrlAction.LOAD_IN_WEBVIEW, UrlAction.IGNORE -> Unit
            }
        } catch (e: Exception) {
            Timber.e(e, "Unable to override the URL")
        }
        return true
    }

    // The redirect back to the app's client id carries the auth code: exchange it for a token.
    private fun captureAuthCode(view: WebView, url: String) {
        val authCode = url.toUri().getQueryParameter("code") ?: ""
        if (authCode == "") return
        loginInProgress = false
        // Get access token using auth token
        viewModel.viewModelScope.launch {
            try {
                viewModel.deviceManager.authenticationManager.getAccessToken(authCode)
                withContext(Dispatchers.Main) {
                    if (config.accessToken != "") {
                        setPageLoadingState(PageLoadingStage.AUTHORISED)
                        view.loadUrl(viewModel.deviceManager.authenticationManager.getHAUrl())
                    } else {
                        view.loadUrl(viewModel.deviceManager.authenticationManager.getExternalAuthUrl())
                    }
                }
            } catch (e: AuthenticationException) {
                // Not retried by reloading the login page: with a session still open at the
                // identity provider that would sign in again and fail again, forever.
                Timber.e("Failed to get access token: $e")
                BroadcastSender.sendBroadcast(
                    config.context,
                    BroadcastSender.TOAST_MESSAGE,
                    "Error: Unable to authenticate with HomeAssistant - ${e.message}"
                )
            }
        }
    }

    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
        if (url != ERROR_URL) {
            setPageLoadingState(PageLoadingStage.STARTED)
        }
        // Also set here, not only in shouldOverrideUrlLoading: loadUrl() and the login page's own
        // navigation don't go through it. The provider's pages leave it alone; Home Assistant
        // loading anywhere outside /auth/ means the login is over.
        val haBase = haBaseUrl()
        if (isHaLoginPage(url, haBase)) {
            loginInProgress = true
        } else if (isSameOrigin(url, haBase) && !isHaAuthPage(url, haBase)) {
            loginInProgress = false
        }
        super.onPageStarted(view, url, favicon)
    }

    override fun onPageFinished(view: WebView?, url: String?) {
        if (url != ERROR_URL && viewModel.vacaState.value.webViewPageLoadingStage == PageLoadingStage.AUTHORISED) {
            Handler(Looper.getMainLooper()).postDelayed({
                setPageLoadingState(PageLoadingStage.LOADED)
            }, 1000)
            Timber.d("Page finished loading: $url")
        }
        super.onPageFinished(view, url)
    }

    fun setPageLoadingState(stage: PageLoadingStage) {
        viewModel.setWebViewPageLoadingState(stage)
    }

    @Deprecated("Deprecated in Java")
    override fun onReceivedError(
        view: WebView,
        errorCode: Int,
        description: String,
        failingUrl: String
    ) {
        Timber.e("Received error: $errorCode: $description")
        setPageLoadingState(PageLoadingStage.ERROR)
        view.loadUrl(ERROR_URL)
    }

    @SuppressLint("WebViewClientOnReceivedSslError")
    override fun onReceivedSslError(
        view: WebView,
        handler: SslErrorHandler,
        error: SslError
    ) {
        log.e("SSL Error: $error")
        if (!config.ignoreSSLErrors) {
            var message = resources.getString(R.string.dialog_message_ssl_generic)
            when (error.primaryError) {
                SslError.SSL_UNTRUSTED -> message =
                    resources.getString(R.string.dialog_message_ssl_untrusted)
                SslError.SSL_EXPIRED -> message =
                    resources.getString(R.string.dialog_message_ssl_expired)
                SslError.SSL_IDMISMATCH -> message =
                    resources.getString(R.string.dialog_message_ssl_mismatch)
                SslError.SSL_NOTYETVALID -> message =
                    resources.getString(R.string.dialog_message_ssl_not_yet_valid)
            }
            message += resources.getString(R.string.dialog_message_ssl_continue)
            val alertDialog = AlertDialog.Builder(view.context)
            alertDialog.apply {
                setTitle(resources.getString(R.string.dialog_title_ssl_error))
                setMessage(message)
                setPositiveButton(resources.getString(R.string.dialog_button_yes)) { _: DialogInterface?, _: Int ->
                    handler.proceed()
                    config.ignoreSSLErrors = true
                }
                setNeutralButton(resources.getString(R.string.dialog_button_always_yes)) { _: DialogInterface?, _: Int ->
                    config.ignoreSSLErrors = true
                    config.alwaysIgnoreSSLErrors = true
                    handler.proceed()
                }
                setNegativeButton(resources.getString(R.string.dialog_button_no)) { _: DialogInterface?, _: Int ->
                    super.onReceivedSslError(view, handler, error)
                    setPageLoadingState(PageLoadingStage.ERROR)
                    view.loadUrl(ERROR_URL)
                }
            }.create().show()
        } else {
            handler.proceed()
        }
    }

    override fun doUpdateVisitedHistory(
        view: WebView,
        url: String,
        isReload: Boolean,
    ) {
        // Only Home Assistant's own pages: not the identity provider's, and about:blank has no path.
        if (isSameOrigin(url, haBaseUrl())) {
            url.toHttpUrlOrNull()?.let { config.currentPath = it.encodedPath }
        }
    }

}
