package com.msp1974.vacompanion

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.NotificationManager
import android.app.UiModeManager
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.ComponentName
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.StrictMode
import android.provider.Settings
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.msp1974.vacompanion.ui.screensaver.ScreenSaverType
import com.msp1974.vacompanion.utils.LogRedaction
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.core.net.toUri
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import com.msp1974.vacompanion.broadcasts.BroadcastSender
import com.msp1974.vacompanion.device.BrightnessGuard
import com.msp1974.vacompanion.device.DeviceManager
import com.msp1974.vacompanion.device.ScreenOnMode
import com.msp1974.vacompanion.device.ScreenUtils
import com.msp1974.vacompanion.device.sensors.ActivityEvents
import com.msp1974.vacompanion.service.VAForegroundService
import com.msp1974.vacompanion.settings.BackgroundTaskStatus
import com.msp1974.vacompanion.settings.PageLoadingStage
import com.msp1974.vacompanion.ui.VADialog
import com.msp1974.vacompanion.ui.VAViewModel
import com.msp1974.vacompanion.ui.components.UUIDEditDialog
import com.msp1974.vacompanion.ui.components.VADialog
import com.msp1974.vacompanion.ui.layouts.BlackScreen
import com.msp1974.vacompanion.ui.layouts.ConnectionScreen
import com.msp1974.vacompanion.ui.layouts.ScreenSaverOverlay
import com.msp1974.vacompanion.ui.layouts.SettingsLayout
import com.msp1974.vacompanion.ui.layouts.WebViewScreen
import com.msp1974.vacompanion.ui.theme.AppTheme
import com.msp1974.vacompanion.utils.CustomWebView
import com.msp1974.vacompanion.utils.CustomWebViewClient
import com.msp1974.vacompanion.utils.Event
import com.msp1974.vacompanion.utils.EventListener
import com.msp1974.vacompanion.utils.FirebaseManager
import com.msp1974.vacompanion.utils.Helpers
import com.msp1974.vacompanion.utils.Permissions
import com.msp1974.vacompanion.utils.SoundControl
import com.msp1974.vacompanion.utils.Updater
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import javax.inject.Inject
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@AndroidEntryPoint
class MainActivity : AppCompatActivity(), EventListener, ComponentCallbacks2 {

    @Inject lateinit var deviceManager: DeviceManager
    private val deviceInfo get() = deviceManager.deviceInfo

    val viewModel: VAViewModel by viewModels()

    private val config get() = deviceManager.config
    
    private var firebaseManager: FirebaseManager? = null

    private lateinit var webView: CustomWebView
    private lateinit var webViewClient: CustomWebViewClient

    private lateinit var screen: ScreenUtils
    private lateinit var updater: Updater
    private lateinit var permissions: Permissions
    private var screenOrientation: Int = 0
    private var updateProcessComplete: Boolean = true
    private var initialised: Boolean = false
    private var hasNetwork: Boolean = false
    private var screenOffStartUp: Boolean = false
    private var screenOffInProgress: Boolean = false
    private var screenModeJob: Job? = null
    private var screenDelayJob: Job? = null
    private var lastScreenStateEvent: Long = 0
    private var motionDetected: Boolean = false
    private val snackbarHostState = SnackbarHostState()

    companion object {
        // Safety-net ceiling for waitForWebViewLoadStarted() - see its own doc comment.
        private const val SCREEN_OFF_STARTUP_WAIT_TIMEOUT_SECS = 30
    }



    @SuppressLint("HardwareIds", "SetTextI18n")
    override fun onCreate(savedInstanceState: Bundle?) {

        val splashscreen = installSplashScreen()
        super.onCreate(savedInstanceState)

        // setDarkMode() only runs when the setting changes, and the system-wide night mode it also
        // sets is refused on devices where it is locked (e.g. the Echo Show 8), so apply the
        // app's own night mode at startup. This is what makes the WebView report prefers-color-scheme.
        AppCompatDelegate.setDefaultNightMode(
            if (config.darkMode) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
        )

        screen = ScreenUtils(this, config)
        // The orientation is otherwise only applied when the setting changes, so a new Activity
        // would start with the manifest default whatever mode is configured.
        screen.setScreenOrientation(this, config.screenOrientationMode)
        updater = Updater(this, deviceManager)
        permissions = Permissions(this, deviceManager, this)

        var keepSplashScreen = true

        enableEdgeToEdge()

        splashscreen.setKeepOnScreenCondition { keepSplashScreen }

        onBackPressedDispatcher.addCallback(this, onBackButton)

        val policy = StrictMode.ThreadPolicy.Builder().permitAll().build()
        StrictMode.setThreadPolicy(policy)

        setStatus(getString(R.string.status_initialising))
        keepSplashScreen = false

        // Wake screen on boot if off - keep black.
        if (!screen.isScreenOn()  && screen.isScreenOff()) {
            Timber.i("Performing screen off startup....")
            screenOffStartUp = true
            applyScreenMode(ScreenOnMode.ON_DARK)
        } else {
            screenOffStartUp = false
            Timber.i("Performing screen on startup....")
            applyScreenMode(ScreenOnMode.ON)
        }

        setContent {
            val vaUiState by viewModel.vacaState.collectAsState()

            // Whatever the screen is showing that someone is using keeps the activity sensor on.
            // (Not while the screen is blank or the screen saver covers it: nobody is looking.)
            val screenVisible = !vaUiState.screenBlank && !vaUiState.screenSaverOverlay
            val dashboardShowing = screenVisible && vaUiState.satelliteRunning
            LaunchedEffect(
                dashboardShowing, vaUiState.showMenu, screenVisible, vaUiState.satelliteRunning,
                vaUiState.alertDialog != null, vaUiState.onboardingDeviceId != null,
            ) {
                ActivityEvents.hold(config, "menu", dashboardShowing && vaUiState.showMenu)
                ActivityEvents.hold(config, "connection", screenVisible && !vaUiState.satelliteRunning)
                ActivityEvents.hold(config, "dialog", vaUiState.alertDialog != null || vaUiState.onboardingDeviceId != null)
            }
            AppTheme(darkMode = vaUiState.darkMode, dynamicColor = false) {
                Scaffold(
                    snackbarHost = { SnackbarHost(snackbarHostState) },
                    containerColor = Color.Black
                ) { padding ->
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = Color.Black
                    ) {
                        when {
                            vaUiState.screenBlank -> BlackScreen()
                            vaUiState.satelliteRunning -> {
                                Box(modifier = Modifier.fillMaxSize()) {
                                    WebViewScreen(webView)
                                    if (vaUiState.showMenu) {
                                        SettingsLayout(
                                            viewModel = viewModel,
                                            onClose = {
                                                viewModel.setShowMenu(false)
                                            },
                                            modifier = Modifier.padding(padding)
                                        )
                                    }
                                }
                            }
                            else -> {
                                Box(modifier = Modifier.padding(padding)) {
                                    ConnectionScreen()
                                }
                            }
                        }

                        // The screen saver covers it all, and the dashboard keeps running under it.
                        if (vaUiState.screenSaverOverlay) ScreenSaverOverlay(screenSaverType, nightModeOn, screenSaverImages, config.screenSaverInterval)

                        vaUiState.onboardingDeviceId?.let { defaultId ->
                            UUIDEditDialog(
                                onDismissRequest = {},
                                onConfirmation = { onOnboardingDeviceIdSet(it) },
                                onClose = {},
                                initText = defaultId,
                                confirmText = "Continue",
                                dismissText = null,
                                title = "Welcome to VACA",
                                message = "Set a unique ID for this device. It is used to identify it in Home Assistant.",
                                dismissible = false,
                            )
                        }

                        when {
                            vaUiState.alertDialog != null -> {
                                VADialog(
                                    onDismissRequest = {
                                        vaUiState.alertDialog!!.onDismiss()
                                    },
                                    onConfirmation = {
                                        vaUiState.alertDialog!!.onConfirm()
                                    },
                                    dialogTitle = vaUiState.alertDialog!!.title,
                                    dialogText = vaUiState.alertDialog!!.message,
                                    confirmText = vaUiState.alertDialog!!.confirmText,
                                    dismissText = vaUiState.alertDialog!!.dismissText
                                )
                            }
                        }
                    }
                }
            }
        }

        // Deferred until after setContent() has had a chance to post the first frame - neither
        // is needed for it (ConnectionScreen renders first; webView isn't touched until the
        // satellite actually starts, well after this runs). Running them before setContent used
        // to sit in front of the splash screen's dismissal for no benefit, since WebView
        // construction and Firebase init are two of the costlier parts of a cold start.
        lifecycleScope.launch {
            initWebView()
            firebaseManager = try {
                FirebaseManager.getInstance(this@MainActivity)
            } catch (e: Exception) {
                Timber.w("Firebase unavailable: ${e.message}")
                null
            }
            setFirebaseUserProperties()
        }

        // Status only - nothing is requested here once onboarded.
        updatePermissionStatus()

        if (!config.onboarded) {
            // First run - get the device ID before any permission requests or service start.
            Timber.i("First time app run: Onboarding device...")
            screenOffStartUp = false
            setScreenSettings()
            viewModel.showOnboarding()
        } else {
            Timber.i("App previously onboarded.  Initialising...")
            if (config.pairedDeviceId.isNotEmpty()) {
                config.uuid = config.storedOrLegacyUuid()
            }
            if (Permissions.needsLocalNetworkPermission() && !permissions.hasPermission(Permissions.ACCESS_LOCAL_NETWORK)) {
                // Android 17+ blocks the Wyoming server, mDNS and UDP broadcast without this, and
                // installs onboarded before it was required would otherwise never be asked.
                // Wake the screen so the system dialog is visible, then carry on either way
                // (if denied, the Permissions button on the connection screen stays red).
                Timber.i("Local network permission missing - requesting before initialising")
                screenOffStartUp = false
                setScreenSettings()
                permissions.requestPermission(Permissions.ACCESS_LOCAL_NETWORK) { granted ->
                    Timber.i("ACCESS_LOCAL_NETWORK granted = $granted")
                    config.hasLocalNetworkPermission = granted
                    updatePermissionStatus()
                    initialise()
                }
            } else {
                initialise()
            }
        }
    }

    private fun onOnboardingDeviceIdSet(deviceId: String) {
        viewModel.completeOnboardingDeviceId(deviceId)
        requestPermissionsAndInitialise()
    }

    // Only used on first run - once onboarded, no permission requests are made at startup.
    private fun requestPermissionsAndInitialise() {
        Timber.d("Checking permissions")
        updatePermissionStatus()
        if (!viewModel.vacaState.value.permissions.hasCorePermissions || !viewModel.vacaState.value.permissions.hasOptionalPermissions) {
            // Turn on screen for startup to show permission request
            screenOffStartUp = false

            setScreenSettings()
            permissions.requestCorePermissions { checkAndRequestWriteSettingsPermission() }
        } else {
            Timber.d("All permissions already granted")
            initialise()
        }
    }

    private fun currentScreenMode(): ScreenOnMode {
        return if (screen.isScreenOn()) {
            if (viewModel.vacaState.value.screenBlank || viewModel.vacaState.value.screenSaverOverlay) {
                ScreenOnMode.ON_DARK
            } else {
                ScreenOnMode.ON
            }
        } else {
            ScreenOnMode.OFF
        }
    }

    // True while the WebView has been stopped because the screen saver is showing (unless the
    // setting "Screen saver does not stop dashboard" is on). Main thread only.
    private var webViewStoppedForScreenSaver = false

    // The screen saver's type and night mode, read by the screen saver when it is drawn.
    private var screenSaverType by mutableStateOf(ScreenSaverType.DEFAULT)
    private var nightModeOn by mutableStateOf(false)
    private var screenSaverImages by mutableStateOf<List<String>>(emptyList())

    /**
     * Stops the WebView while the screen saver shows and starts it again when it ends, with the
     * page told it is visible, which the HA frontend waits for before it reconnects (#333).
     */
    private fun syncWebViewWithScreenSaver() {
        if (!::webView.isInitialized) return
        val stop = !config.screenSaverKeepsWebView && deviceManager.status.value.screenSaverOverlay
        if (stop && !webViewStoppedForScreenSaver) {
            Timber.i("Screen saver: stopping the dashboard")
            webViewStoppedForScreenSaver = true
            webView.onPause()
            webView.pauseTimers()
        } else if (!stop && webViewStoppedForScreenSaver) {
            Timber.i("Screen saver ended: starting the dashboard")
            webViewStoppedForScreenSaver = false
            if (!deviceManager.status.value.screenBlank) {
                webView.onResume()
                webView.resumeTimers()
                webView.reconnectHaIfDisconnected("the screen saver ended", force = true)
            }
        }
    }

    private fun applyScreenMode(mode: ScreenOnMode) {
        Timber.d("MainActivity - Applying screen mode: $mode")
        val s = Thread.currentThread().getStackTrace()
        Timber.i("StackTrace: ${s.contentToString()}")

        screenSaverType = config.screenSaverType
        nightModeOn = config.nightMode
        screenSaverImages = config.screenSaverImages
        screenModeJob?.cancel()
        screenModeJob = lifecycleScope.launch {
            if (mode == ScreenOnMode.OFF) screenOffInProgress = true
            try {
                screen.setScreenMode(
                    mode = mode,
                    window = window,
                    isDeviceAdmin = permissions.isDeviceAdmin(),
                    setOverlay = { viewModel.setScreenBlank(it) },
                    setScreenSaver = { viewModel.setScreenSaverOverlay(it) },
                )
                syncWebViewWithScreenSaver()
            } finally {
                screenOffInProgress = false
                config.screenSaver = mode == ScreenOnMode.ON_DARK
            }
        }
    }

    fun setScreenSettings() {
        // Hide system bars
        Timber.d("Setting screen settings: Initialised: $initialised, ScreenOffStart: $screenOffStartUp, Sat Running: ${viewModel.vacaState.value.satelliteRunning}")
        screen.hideSystemUI(window, !config.showStatusBar)
    }

    fun initWebView() {
        webViewClient = CustomWebViewClient(viewModel)
        webView = CustomWebView.getView(this)
        webView.initialise(deviceManager, webViewClient)
        webView.layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        )
    }

    val onBackButton = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {}
    }

    fun setFirebaseUserProperties() {
        firebaseManager?.setUserProperty("webview_version", deviceInfo.software.webViewVersion)
        firebaseManager?.setUserProperty("device_signature", Helpers.getDeviceName().toString())

        firebaseManager?.setCustomKeys(mapOf(
            "Webview" to deviceInfo.software.webViewVersion,
            "Device" to Helpers.getDeviceName().toString(),
            "UUID" to config.uuid
        ))
    }

    fun initialise() {
        lifecycleScope.launch {
            initialiseApp()
        }
    }

    suspend fun initialiseApp() {
        Timber.d("Initialising.....")

        if (!screenOffStartUp) {
            screen.setScreenAlwaysOn(window, true)
        }

        hasNetwork = Helpers.isNetworkAvailable(this)
        while (!hasNetwork) {
            setStatus(getString(R.string.status_waiting_for_network))
            Timber.w("No Network...")
            delay(2.seconds)
            hasNetwork = Helpers.isNetworkAvailable(this)
        }
        Timber.d("Network active")

        while (!screen.isScreenOn()) {
            Timber.d("Waiting for screen on...")
            delay(1.seconds)
        }
        Timber.d("Screen on")

        if (initialised) return

        // Make volume keys adjust music stream
        volumeControlStream = AudioManager.STREAM_MUSIC

        // Add broadcast receiver
        val filter = IntentFilter().apply {
            addAction(BroadcastSender.SATELLITE_STARTED)
            addAction(BroadcastSender.SATELLITE_CLIENT_UPDATED)
            addAction(BroadcastSender.SATELLITE_STOPPED)
            addAction(BroadcastSender.VERSION_MISMATCH)
            addAction(BroadcastSender.RUN_UPDATE)
            addAction(BroadcastSender.WEBVIEW_CRASH)
            addAction(BroadcastSender.TOAST_MESSAGE)
            addAction(BroadcastSender.CLOSE_APP)
            addAction(BroadcastSender.OPEN_PERMISSION_SCREEN)
        }
        LocalBroadcastManager.getInstance(this)
            .registerReceiver(satelliteBroadcastReceiver, filter)

        val screenIntentFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
        }
        registerReceiver(satelliteBroadcastReceiver, screenIntentFilter)



        config.eventBroadcaster.addListener(this)
        config.currentActivity = "Main"

        // Start background tasks
        runBackgroundTasks()
    }

    // Initiate wake word broadcast receiver
    val satelliteBroadcastReceiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            Timber.d("Broadcast received: ${intent.action}")
            when (intent.action) {
                BroadcastSender.SATELLITE_STARTED -> {
                    setScreenSettings()
                    webView.setZoomLevel(config.zoomLevel)
                    config.screenOn = screen.isScreenOn()
                    val url = deviceManager.authenticationManager.getHAUrl()
                    Timber.d("Satellite started -> loading URL: $url")
                    webView.loadUrl(url)
                }
                BroadcastSender.SATELLITE_CLIENT_UPDATED -> {
                    val webviewState = viewModel.vacaState.value.webViewPageLoadingStage
                    if ( webviewState == PageLoadingStage.ERROR || webviewState == PageLoadingStage.AUTH_REQUIRED) {
                        webView.refresh()
                    }
                }
                BroadcastSender.SATELLITE_STOPPED -> {
                    if (!config.backgroundTaskRunning) {
                        finishAndRemoveTask()
                    }
                }
                BroadcastSender.VERSION_MISMATCH -> {
                    applyScreenMode(ScreenOnMode.ON)
                    runUpdateRoutine()
                }
                BroadcastSender.RUN_UPDATE -> {
                    applyScreenMode(ScreenOnMode.ON)
                    downloadAndInstallUpdate()
                }
                BroadcastSender.OPEN_PERMISSION_SCREEN -> {
                    val specificPermission = intent.getStringExtra("extra")
                    if (specificPermission != null) {
                        openPermissionScreen(specificPermission)
                    } else {
                        permissions.requestCorePermissions { checkAndRequestWriteSettingsPermission() }
                    }
                }
                BroadcastSender.WEBVIEW_CRASH -> {
                    initWebView()
                    val url = deviceManager.authenticationManager.getHAUrl()
                    Timber.d("Webview crash -> loading URL: $url")
                    webView.loadUrl(url)
                }
                BroadcastSender.CLOSE_APP -> {
                    terminateApp()
                }
                Intent.ACTION_SCREEN_ON -> {
                    // A dashboard can be left on "connection lost" after the screen was off (#333).
                    if (::webView.isInitialized) webView.reconnectHaIfDisconnected("screen on")
                    // Handles if screen woken by hardware button
                    if (initialised && !config.screenOn) {
                        config.screenOn = true
                    }
                }
                Intent.ACTION_SCREEN_OFF -> {
                    // Nobody is using another app with the screen off.
                    ActivityEvents.hold(config, "foreground", false)
                    //Handles if screen off by hardware button or timeout
                    if (config.screenOn) {
                        config.screenOn = false
                    }
                }
                NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED -> {
                    val dndEnabled = SoundControl.isDoNotDisturbEnabled(context)
                    if (deviceManager.status.value.isDND != dndEnabled) {
                        deviceManager.updateDNDStatus(dndEnabled)
                    }
                }
                BroadcastSender.TOAST_MESSAGE -> {
                    val msg = intent.getStringExtra("extra") ?: ""
                    if (msg.isNotEmpty()) {
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }



    fun setStatus(status: String) {
        viewModel.setStatusMessage(status)
    }

    fun runUpdateRoutine() {
        try {
            updateProcessComplete = false
            setStatus(getString(R.string.status_checking_for_update))
            lifecycleScope.launch {
                checkForUpdate()
            }
        } catch (_: Exception) {
            setStatus(getString(R.string.status_app_update_required, config.minRequiredApkVersion))
        }
    }

    // Listening to the orientation config
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (newConfig.orientation != screenOrientation) {
            Timber.d("Orientation changed to ${newConfig.orientation}")
        }
    }

    override fun onResume() {
        super.onResume()
        Timber.d("Main Activity resumed")
        ActivityEvents.hold(config, "foreground", false)

        // Only resume the webview if it should currently be visible - not while the screen is
        // intentionally blank (off), otherwise this would wake up any autoplaying dashboard video
        // (e.g. a live camera card) and drive media.codec CPU while blank. (The screen saver is a
        // layer over the running dashboard, so it is not that.)
        if (::webView.isInitialized && !viewModel.vacaState.value.screenBlank && !webViewStoppedForScreenSaver) {
            webView.onResume()
            webView.resumeTimers()
            webView.reconnectHaIfDisconnected("resume")
        }

        // Permissions can be changed in system settings while the app is backgrounded.
        updatePermissionStatus()

        // The camera may have been taken away while backgrounded (motion/face detection, preview).
        deviceManager.camera.onAppForeground()

        // Catch if background tasks not running
        if (initialised && Helpers.isNetworkAvailable(this) && config.backgroundTaskStatus == BackgroundTaskStatus.NOT_STARTED ) {
            Timber.e("Background task starting on resume as is is not running")
            lifecycleScope.launch {
                runBackgroundTasks()
            }
        }
        setScreenSettings()
    }

    override fun onPause() {
        Timber.d("Main Activity paused")
        // Another app has the screen (one opened from the App Launcher, Android's settings...): that
        // is someone using the device. Not when the screen has simply gone off, or for a rotation.
        val screenInteractive = (getSystemService(POWER_SERVICE) as PowerManager).isInteractive
        if (screenInteractive && !isChangingConfigurations && !isFinishing) {
            ActivityEvents.hold(config, "foreground", true)
        }
        // Stop any WebView processing (including in-page video/WebRTC decode) while not visible,
        // rather than relying on the view merely being detached from the window.
        if (::webView.isInitialized) {
            webView.onPause()
            webView.pauseTimers()
        }
        super.onPause()
    }

    override fun onDestroy() {
        Timber.d("Main Activity destroyed")
        try {
            screen.setScreenTimeout(config.screenTimeout)
            config.eventBroadcaster.removeListener(this)
            // The app is closing (not just recreated for a rotation): don't leave the screen saver's
            // lowest brightness behind, and the screen saver itself off.
            if (isFinishing) {
                BrightnessGuard.restore(this)
                viewModel.setScreenSaverOverlay(false)
                config.screenSaver = false
            }
            LocalBroadcastManager.getInstance(this).unregisterReceiver(satelliteBroadcastReceiver)
            unregisterReceiver(satelliteBroadcastReceiver)
        } catch (e: Exception) {
            Timber.e("Error destroying MainActivity: ${e.message}")
        } finally {
            super.onDestroy()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) ActivityEvents.trigger(config, "key")
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        // Every touch reaches here, whether it ends up a swipe, a tap or a navigation.
        if (ev?.actionMasked == MotionEvent.ACTION_DOWN) ActivityEvents.trigger(config, "touch")
        if (config.screenSaver) {
            config.screenSaver = false
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun terminateApp() {
        finishAffinity()
    }

    private suspend fun runBackgroundTasks() {
        if ( config.backgroundTaskStatus != BackgroundTaskStatus.NOT_STARTED ) {
            Timber.w("Background task already running.  Not starting from MainActivity")
            firebaseManager?.logEvent(FirebaseManager.MAIN_ACTIVITY_BACKGROUND_TASK_ALREADY_RUNNING, mapOf())
            if (viewModel.vacaState.value.satelliteRunning) {
                webView.setZoomLevel(config.zoomLevel)
                val url = deviceManager.authenticationManager.getHAUrl()
                Timber.d("Run background tasks -> loading URL: $url")
                webView.loadUrl(url)
            } else {
                setStatus(getString(R.string.status_waiting_for_connection))
            }
            return
        }
        config.backgroundTaskStatus = BackgroundTaskStatus.STARTING

        if (!updateProcessComplete) {
            delay(1.seconds)
            runUpdateRoutine()
            return
        }
        Timber.d("Starting background tasks")
        setStatus(getString(R.string.status_waiting_for_connection))
        try {
            Intent(this.applicationContext, VAForegroundService::class.java).also {
                it.action = VAForegroundService.Actions.START.toString()
                startService(it)
            }
        } catch (ex: Exception) {
            Timber.w("Error starting background tasks - ${ex.message}")
            config.backgroundTaskStatus = BackgroundTaskStatus.NOT_STARTED
        }

        if (screenOffStartUp) {
            Timber.d("Screen off startup.  Waiting for satellite + page load before reverting to screen off")
            waitForWebViewLoadStarted()
            applyScreenMode(ScreenOnMode.OFF)
            screenOffStartUp = false
            initialised = true
        } else {
            applyScreenMode(ScreenOnMode.ON)
            initialised = true
            Timber.d("Initialised")
        }
    }

    // startService() above is fire-and-forget - it says nothing about whether the satellite
    // has actually started or the WebView has begun loading. The satellite only starts once HA
    // connects and sends run-satellite, which is also what triggers webView.loadUrl() (see
    // BroadcastSender.SATELLITE_STARTED handling). A fixed delay before applyScreenMode(OFF)
    // was racing that: if it fired first, the WebView - now invisible/not interactive - could
    // get throttled by Android mid-load, so the page was still not fully loaded whenever the
    // screen was later turned back on. Polling both conditions instead of guessing a duration
    // means screen-off only happens once loading has genuinely begun. Capped at
    // SCREEN_OFF_STARTUP_WAIT_TIMEOUT_SECS as a safety net - if the satellite never starts (auth
    // failure, HA never connects), the screen stays in the dim/overlay-blanked ON_DARK state
    // rather than waiting forever, same fallback intent the old fixed delay had.
    private suspend fun waitForWebViewLoadStarted() {
        val ready = withTimeoutOrNull(SCREEN_OFF_STARTUP_WAIT_TIMEOUT_SECS.seconds) {
            while (!viewModel.vacaState.value.satelliteRunning ||
                viewModel.vacaState.value.webViewPageLoadingStage != PageLoadingStage.LOADED) {
                delay(100.milliseconds)
            }
            applyScreenMode(ScreenOnMode.ON_DIM)
            delay(6000.milliseconds)
            true
        }
        if (ready == null) {
            Timber.w(
                "Satellite/page load did not start within ${SCREEN_OFF_STARTUP_WAIT_TIMEOUT_SECS}s - " +
                    "reverting to screen off anyway"
            )
        }
    }

    override fun onEventTriggered(event: Event) {
        var consumed = true
        runOnUiThread {
            if (!screenOffInProgress) {
                when (event.eventName) {
                    "screenAlwaysOn" -> {
                        val enabled = event.newValue as Boolean
                        screen.setScreenAlwaysOn(window, enabled)
                    }
                    // applyBrightness() picks night mode's brightness over these while night mode is on.
                    "screenAutoBrightness", "screenBrightness", "nightMode", "brightnessNightMode" -> {
                        // Not while the screen is blank or the screen saver is showing: they keep the
                        // brightness at its lowest.
                        val state = viewModel.vacaState.value
                        if (screen.isScreenOn() and !state.screenBlank and !state.screenSaverOverlay) {
                            screen.applyBrightness(window)
                        } else if (state.screenSaverOverlay && !state.screenBlank &&
                            !ScreenSaverType.lowersBrightness(config.screenSaverType)
                        ) {
                            // A screen saver to be seen follows the brightness and night mode; the black one doesn't.
                            screen.applyBrightness(window)
                        }
                    }
                    "screenTimeout" -> screen.setScreenTimeout(config.screenTimeout)
                    "screenSaverKeepsWebView" -> syncWebViewWithScreenSaver()
                    "screenSaverType" -> {
                        screenSaverType = event.newValue as String
                        // Changed while it is showing: the brightness goes with the type.
                        if (config.screenSaver && !screenOffStartUp) applyScreenMode(ScreenOnMode.ON_DARK)
                    }
                    "hideSystemUI", "show_status_bar" -> screen.hideSystemUI(window, !config.showStatusBar)
                    else -> consumed = false
                }
                if (consumed) {
                    Timber.d("MainActivity - Setting: ${event.eventName} - ${LogRedaction.redact(event.newValue.toString())}")
                }
            }


            consumed = true

            when (event.eventName) {
                "zoomLevel" -> webView.setZoomLevel(event.newValue as Int)
                "textSize" -> webView.setTextSize(event.newValue as Int)
                "darkMode" -> setDarkMode(event.newValue as Boolean)
                "nightMode" -> nightModeOn = event.newValue as Boolean
                "screenSaverImages" -> screenSaverImages = config.screenSaverImages
                "refresh" -> webView.refresh()
                "navigate" -> webView.navigate(event.newValue as String)
                "screenOn" -> if (!screenOffStartUp) viewModel.viewModelScope.launch { handleScreenOnChange(event.newValue as Boolean) }
                "screenSaver" -> if (!screenOffStartUp) onScreenSaver(event.newValue as Boolean)
                "screenOrientationMode" -> screen.setScreenOrientation(this@MainActivity, event.newValue as String)
                "deviceBump" -> if (config.screenOnBump) applyScreenMode(ScreenOnMode.ON)
                "proximity" -> if (config.screenOnProximity && event.newValue as Float == 0f) applyScreenMode(ScreenOnMode.ON)
                "motion" -> onMotion(event.newValue as Boolean)
                "showToastMessage" -> Toast.makeText(
                    this,
                    event.newValue as String,
                    Toast.LENGTH_SHORT
                ).show()
                "showToastError" -> showSnackbar("${event.newValue}")
                else -> consumed = false
            }
            if (consumed) {
                Timber.d("MainActivity - Event: ${event.eventName} - ${LogRedaction.redact(event.newValue.toString())}")
            }
        }
    }

    suspend fun handleScreenOnChange(screenOn: Boolean) {
        val now = System.currentTimeMillis()
        if (now - lastScreenStateEvent > 5000) {
            if (screen.isScreenOn() != screenOn) {
                Timber.d("Screen state changed to $screenOn")
                applyScreenMode(if (screenOn) ScreenOnMode.ON else ScreenOnMode.OFF)
                lastScreenStateEvent = now
            }
        } else {
            if (screenDelayJob != null && screenDelayJob!!.isActive) screenDelayJob!!.cancelAndJoin()
            screenDelayJob = lifecycleScope.launch {
                delay(2.seconds)
                applyScreenMode(if (config.screenOn) ScreenOnMode.ON else ScreenOnMode.OFF)
                lastScreenStateEvent = now
            }
        }
    }

    fun onScreenSaver(enabled: Boolean) {
        applyScreenMode(
            if (enabled) {
                ScreenOnMode.ON_DARK
            } else {
                if (screen.isScreenOn()) ScreenOnMode.ON else ScreenOnMode.OFF
            }
        )
    }

    fun onMotion(isDetected: Boolean) {
        if (isDetected && !motionDetected) {
            if (config.screenOnMotion && currentScreenMode() != ScreenOnMode.ON) {
                applyScreenMode(ScreenOnMode.ON)
            }
            if (!config.screenAlwaysOn) screen.setScreenAlwaysOn(window, true)
        } else {
            if (!config.screenAlwaysOn) screen.setScreenAlwaysOn(window, false)
        }
        motionDetected = isDetected
    }

    fun setDarkMode(isDark: Boolean) {
        Timber.d("Setting dark mode: $isDark")
        try {
            if (isDark) {
                AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
            } else {
                AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
            }

            // Set device dark mode
            val uiModeManager = getSystemService(UI_MODE_SERVICE) as UiModeManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                uiModeManager.setApplicationNightMode(if (isDark) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO)
            } else {
                uiModeManager.nightMode =
                    if (isDark) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO
            }
        } catch (e: Exception) {
            Timber.w("Error setting dark mode: ${e.message}")
        }

        webView.refreshDarkMode(isDark)
    }

    private fun showSnackbar(message: String) {
        lifecycleScope.launch {
            snackbarHostState.showSnackbar(
                message = message,
                withDismissAction = true,
                duration = SnackbarDuration.Short
            )
        }
    }

    private fun updatePermissionStatus() {
        val corePermissions = permissions.hasCorePermissions()
        val optionalPermissions = permissions.hasOptionalPermissions()
        Timber.d("Core permissions: $corePermissions")
        Timber.d("Optional permissions: $optionalPermissions")
        viewModel.setPermissionsStatus(corePermissions, optionalPermissions)
    }

    // Runtime permissions go through Permissions.requestPermission(), which uses its own
    // dedicated ActivityResultLauncher/callback per request - so requesting one permission here
    // (e.g. BLUETOOTH_CONNECT for a Bluetooth mic, requested well after startup) can't trigger
    // logic meant for a different request, unlike the old shared onRequestPermissionsResult()
    // override this replaced.
    private fun openPermissionScreen(permission: String) {
        Timber.d("Opening permission screen: $permission")
        when (permission) {
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CAMERA,
            Manifest.permission.POST_NOTIFICATIONS,
            Manifest.permission.WRITE_EXTERNAL_STORAGE,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.ACCESS_FINE_LOCATION -> {
                val onResult = { granted: Boolean ->
                    updatePermissionStatus()
                    if (granted) {
                        BroadcastSender.sendBroadcast(this, BroadcastSender.PERMISSION_GRANTED, permission)
                        if (permission == Manifest.permission.CAMERA) {
                            config.hasCameraPermission = true
                        }
                        if (permission == Manifest.permission.RECORD_AUDIO) {
                            config.hasRecordAudioPermission = true
                            config.eventBroadcaster.notifyEvent(Event("recordAudioPermissionGranted", "", ""))
                        }
                        if (permission == Manifest.permission.ACCESS_FINE_LOCATION) {
                            config.eventBroadcaster.notifyEvent(Event("locationPermissionGranted", "", ""))
                        }
                    }
                }
                if (permission == Manifest.permission.ACCESS_FINE_LOCATION) {
                    // Android 12+ ignores a request for precise location unless approximate
                    // location is requested with it (the user then chooses which to grant).
                    permissions.requestPermissions(
                        listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
                    ) { results -> onResult(results[Manifest.permission.ACCESS_FINE_LOCATION] == true) }
                } else {
                    permissions.requestPermission(permission, onResult)
                }
            }
            "WRITE_SETTINGS" -> {
                val intent = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, "package:$packageName".toUri())
                onWriteSettingsPermissionActivityResult.launch(intent)
            }
            "NOTIFICATION_POLICY" -> {
                val intent = Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                onNotificationAccessPolicyPermissionActivityResult.launch(intent)
            }
            "DEVICE_ADMIN" -> {
                val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                intent.putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, ComponentName(this, VACADeviceAdminReceiver::class.java))
                intent.putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, "This application requires Device Admin rights to be able to control the screen.")
                onDeviceAdminPermissionActivityResult.launch(intent)
            }
        }
    }

    private val onWriteSettingsPermissionActivityResult = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        updatePermissionStatus()
        checkAndRequestNotificationAccessPolicyPermission()
    }

    private fun checkAndRequestWriteSettingsPermission() {
        if (config.canSetScreenWritePermission && !Settings.System.canWrite(applicationContext)) {
            val alertDialog = AlertDialog.Builder(this)
            Timber.d("Requesting write settings permission")
            alertDialog.apply {
                setTitle("Write Settings Permission Required")
                setMessage("This application needs this permission to control the Auto brightness setting.  If your device requires explicit permission, the screen will launch for you to enable it.")
                setPositiveButton("Got it") { _: DialogInterface?, _: Int ->
                    try {
                        val intent = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS)
                        onWriteSettingsPermissionActivityResult.launch(intent)
                    } catch (_: Exception) {
                        Timber.i("Device does not require explicit permission")
                        config.canSetScreenWritePermission = false
                        checkAndRequestNotificationAccessPolicyPermission()
                    }
                }
            }.create().show()
        } else {
            Timber.d("Write settings permission ${if (!config.canSetScreenWritePermission) "not required" else "granted"}")
            checkAndRequestNotificationAccessPolicyPermission()
        }
    }

    private val onNotificationAccessPolicyPermissionActivityResult = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        Timber.i("Notification access policy permission result -> ${it.resultCode}")
        if (it.resultCode == RESULT_CANCELED) {
            config.canSetNotificationPolicyAccess = false
        }
        updatePermissionStatus()
        checkAndRequestDeviceAdminPermission()
    }

    private fun checkAndRequestNotificationAccessPolicyPermission() {
        val notificationManager =  this.getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (config.canSetNotificationPolicyAccess && !notificationManager.isNotificationPolicyAccessGranted) {
            // If not granted, prompt the user to give permission.
            val alertDialog = AlertDialog.Builder(this)
            Timber.d("Requesting notification access policy permission")
            alertDialog.apply {
                setTitle("Notification Policy Access Permission Required")
                setMessage("This application needs this permission to control the Do Not Disturb setting.  If your device has this capability and requires explicit permission, the screen will launch for you to enable it.")
                setPositiveButton("Got it") { _: DialogInterface?, _: Int ->
                    try {
                        val intent = Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                        onNotificationAccessPolicyPermissionActivityResult.launch(intent)
                    } catch (_: Exception) {
                        Timber.i("Device does not require explicit permission")
                        checkAndRequestDeviceAdminPermission()
                    }
                }
            }.create().show()
        } else {
            Timber.d("Notification access policy permission already granted or not supported")
            config.hasPostNotificationPermission = true
            checkAndRequestDeviceAdminPermission()
        }
    }

    private val onDeviceAdminPermissionActivityResult = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        Timber.i("Device Admin permission result -> ${it.resultCode}")
        updatePermissionStatus()
        initialise()
    }

    private fun checkAndRequestDeviceAdminPermission() {
        if (!deviceInfo.software.isAndroidThings && !permissions.isDeviceAdmin()) {
            val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
            intent.putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, ComponentName(this, VACADeviceAdminReceiver::class.java))
            intent.putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, "This application requires Device Admin rights to be able to control the screen.")
            onDeviceAdminPermissionActivityResult.launch(intent)
        } else {
            Timber.d("Device admin permission already granted or not supported")
            updatePermissionStatus()
            initialise()
        }
    }

    private suspend fun checkForUpdate() {
        try {
            Timber.d("Checking for update")
            if (updater.isUpdateAvailable(config.minRequiredApkVersion)) {
                Timber.d("Update available - ${updater.latestRelease.downloadURL}")

                val a = VADialog(
                    title = "Update Required",
                    message = "You require a minimum of v${config.minRequiredApkVersion} of this app to connect to your server.  Do you wish to download and install this version now?",
                    confirmCallback = {
                        downloadAndInstallUpdate()
                    },
                    dismissCallback = {
                        updateProcessComplete = true
                        viewModel.vacaState.value.updates.updateAvailable = true
                        setStatus(
                            getString(
                                R.string.status_app_update_required,
                                config.minRequiredApkVersion
                            )
                        )
                    }
                )
                viewModel.showUpdateDialog(a)
            } else {
                updateProcessComplete = true
                setStatus("Incompatible version. In app update not available")
            }
        } catch (ex: Exception) {
            Timber.e("Error checking for update - ${ex.message}")
            updateProcessComplete = true
            setStatus("Incompatible version. In app update not available")
        }
    }

    @SuppressLint("RequestInstallPackagesPolicy")
    @Suppress("DEPRECATION")
    private fun downloadAndInstallUpdate() {
        setStatus(getString(R.string.status_downloading_update))
        // The status line is only drawn on the connect screen, so also tell the user over the dashboard
        Toast.makeText(this, "Downloading update, the install prompt appears when it is done", Toast.LENGTH_LONG).show()
        updater.requestDownload { uri ->
            if (uri != "") {
                Timber.d("Download complete = $uri")
                setStatus(getString(R.string.status_installing_update))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val intent = Intent(Intent.ACTION_INSTALL_PACKAGE)
                    intent.setData(uri.toUri())
                    intent.setFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    onUpdateAppActivityResult.launch(intent)
                } else {
                    val intent = Intent(Intent.ACTION_VIEW)
                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    intent.setDataAndType(
                        uri.toUri(),
                        "application/vnd.android.package-archive"
                    )
                    onUpdateAppActivityResult.launch(intent)
                }
            } else {
                val b = VADialog(
                    title = "Error downloading update",
                    message = if (updater.usesHomeAssistant) {
                        "The update could not be downloaded from Home Assistant. Check that Home Assistant is reachable and the APK is still in its vaca/custom/apk folder, then try again."
                    } else {
                        "There was an error downloading the update.  This could be caused by a lack of disk space or an error accessing the internet."
                    },
                    confirmText = "OK",
                    dismissText = "",
                    confirmCallback = {
                        updateProcessComplete = true
                        setStatus(getString(R.string.status_app_update_required, config.minRequiredApkVersion))
                    },
                    dismissCallback = {}
                )
                viewModel.showUpdateDialog(b)
            }
        }
    }

    private val onUpdateAppActivityResult = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        updateProcessComplete = true
        setStatus("Incompatible version. In app update not available")
    }

    override fun onTrimMemory(level: Int) {
        // Try and prevent the app being killed by memory manager
        if (level >= TRIM_MEMORY_UI_HIDDEN) {
            // Release memory related to UI elements, such as bitmap caches.
            firebaseManager?.logEvent(FirebaseManager.TRIM_MEMORY_UI_HIDDEN, mapOf())
            Runtime.getRuntime().gc()

        }

        if (level >= TRIM_MEMORY_BACKGROUND) {
            // Release memory related to background processing, such as by
            // closing a database connection.
            firebaseManager?.logEvent(FirebaseManager.TRIM_MEMORY_BACKGROUND, mapOf())
            Runtime.getRuntime().gc()
        }

        super.onTrimMemory(level)
    }
}
