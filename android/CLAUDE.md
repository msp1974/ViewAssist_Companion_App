# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

View Assist Companion App (VACA / package `com.msp1974.vacompanion`) — an Android app that turns a tablet/kiosk device into a Home Assistant "View Assist" satellite: it shows a kiosk WebView pointed at a Home Assistant dashboard, and runs an always-listening voice satellite (wake word detection → audio streaming → TTS playback) speaking the [Wyoming protocol](https://github.com/rhasspy/wyoming) over a local TCP server that Home Assistant connects to.

## Build / lint / run

This is a Gradle Android project (Kotlin, Jetpack Compose, Hilt DI). Use the Gradle wrapper; there is no separate lint/test command setup beyond the Android Gradle Plugin defaults, and there are currently no unit/instrumentation tests checked in.

```
./gradlew assembleDebug              # build debug APK
./gradlew assembleRelease            # build release APK (needs KEYSTORE_FILE/KEYSTORE_PASSWORD/KEY_ALIAS/KEY_PASSWORD env vars)
./gradlew lint                       # Android lint
./gradlew printVersionName           # prints app/build.gradle.kts versionName (used by CI/env)
```

On Windows use `gradlew.bat` instead of `./gradlew`.

Note: every Gradle sync/build **increments and persists `version.properties`** (`VERSION_CODE`) as a side effect of evaluating `app/build.gradle.kts` — this file will show as modified after essentially any build, independent of code changes. Don't be alarmed by it appearing in `git status`/`git diff`; only worry if `VERSION_CODE` changes are being deliberately committed.

There are 3 Gradle modules (`settings.gradle.kts`):
- `:app` — the application itself.
- `:microfeatures` — an Android library with a JNI/CMake component (`src/main/cpp`, TensorFlow Lite + kissfft) providing the "micro frontend" (audio → spectrogram features) used by the microWakeWord engine.

## High-level architecture

### Two independent "screens" driven by one Activity

`MainActivity` hosts a single Compose tree that switches between:
- **ConnectionScreen** — shown before the satellite/webview is up (status text, connection state).
- **WebViewScreen** — the actual kiosk view once the satellite has started, loading the Home Assistant dashboard URL via a `CustomWebView`. `SettingsLayout` overlays this when the on-device settings menu is open.
- **BlackScreen** — replaces the dashboard when the screen is intentionally blank (the simulated "off"). The screen saver (`screenSaver` config flag, `ScreenOnMode.ON_DARK`) is different: `ScreenSaverOverlay`, a black layer drawn over whatever is showing in the same Activity, at minimum brightness, which takes the touches. BlackScreen stops and hides the WebView. What the saver shows is `APPConfig.screenSaverType` (`screen_saver_type`, `ui/screensaver/ScreenSaverType`: `black`, `clock`; a select in HA and an option in the Display config): to add a type, add a value to `ScreenSaverType.ALL`, a branch in `ScreenSaverOverlay`, and the HA select option and translations. Only `black` lowers the brightness; the others use the normal brightness, which is the night one while night mode is on (`ScreenUtils.setScreenMode`). The clock moves to a new place every minute (`ClockPlacement`) so nothing burns in. Unless `APPConfig.screenSaverKeepsWebView` (`screen_saver_keeps_webview`, off by default) is set, `MainActivity.syncWebViewWithScreenSaver` pauses the WebView while the saver shows and, when it ends, resumes it and sends the page a `visibilitychange` (`CustomWebView.reconnectHaIfDisconnected(force = true)`).

State is centralized in `VAViewModel` (`ui/VAViewModel.kt`) via a single `vacaState` `StateFlow`, and cross-cutting settings/events flow through `APPConfig.eventBroadcaster` (an `EventNotifier`/`EventListener` pub-sub — see `utils/Events.kt`), which both `MainActivity` and `Satellite` subscribe to for things like screen mode, dark mode, mute state, etc. Don't wire new cross-component state through direct references between `MainActivity`/`Satellite`/`VAViewModel` — go through `config.eventBroadcaster` or `BroadcastSender` (`broadcasts/BroadcastSender.kt`, backed by `LocalBroadcastManager` + explicit `Context.registerReceiver`) the way existing code does.

### DI and app-wide singletons

Hilt (`@HiltAndroidApp` on `VACAApplication`, `@AndroidEntryPoint` on `MainActivity`/`VAForegroundService`). The one hand-wired module is `di/AppModule.kt`, providing the single `DeviceManager` singleton. `DeviceManager` (`device/DeviceManager.kt`) is the root object graph: it owns `APPConfig` (`settings/Settings.kt` — the mutable, `SharedPreferences`-backed app config, with `Delegates.observable` properties that fire `eventBroadcaster` notifications on change), `DeviceInfo`, `SensorManager`, and `AuthenticationManager` (HA long-lived token auth), and exposes `StateFlow`s for network/server/sensor/UI status.

### Wyoming server → Satellite → AudioPipeline (the core voice flow)

This is the part most feature work touches. Layers, outside-in:

1. **`wyoming/WyomingTCPServer`** (abstract, instantiated anonymously in `VAForegroundService`/`BackgroundTask`) — raw Ktor TCP server + mDNS/Zeroconf advertisement (`wyoming/Zeroconf.kt`) that Home Assistant discovers and connects to. Owns the client connection map, handles the Wyoming handshake events (`describe`/`info`, `capabilities`, `ping`), and on `run-satellite` creates a `Satellite` instance and forwards all other packets to it. Only one `Satellite` runs at a time; it re-pairs (`handleSatelliteTakeover`) if a new client reconnects with a different `clientId`. Devices are "paired" to the first HA server IP that starts a satellite (`config.pairedDeviceID`) and reject other IPs.
2. **`satellite/Satellite`** (abstract, instantiated anonymously in `WyomingTCPServer`) — the per-connection satellite session. Owns the `SatelliteWakeWorkHandler` (wake word listening loop), a `SatelliteAudioPipeline` (only one active at a time, representing one voice interaction), `SatelliteMediaManager` (music/sound-effect/voice/alarm players), `SatelliteAudioLog` (in-memory diagnostic conversation/audio log surfaced in the on-device diagnostics overlay), and custom Wyoming "events" (`event_type: action|settings|capabilities` — VACA's own extension on top of stock Wyoming, handled in `customEventHandler`/`handleAction`). Handles wake-word-detected → start pipeline, and routes settings/actions coming from the HA custom integration (play/pause media, alarms, toast messages, manual wake, refresh).
3. **`satellite/SatelliteAudioPipeline`** (abstract, instantiated anonymously per-interaction in `Satellite.startAudioPipeline`) — a state machine (`PipelineStage`: STARTING → LISTENING → VOICE_STARTED/STOPPED → AWAITING_RESPONSE → AWAITING_TTS → STREAMING_TTS → ENDED) driving one ASR→intent→TTS round trip over Wyoming messages, plus a watchdog timer that force-ends stuck pipelines. `pipelineStage` is monotonic (can't move backwards). Mic audio is pumped in via `sendMicAudio`; TTS audio comes back and is written to `SatelliteMediaManager.voicePlayer`.
4. **Wake word engines** (`wakeword/`) — `WakeWordEngine` is a thin selector over two implementations of abstract `WakeWordEngineProvider`: `microwakeword/MicroWakeWordEngine` (TFLite models + the native microfrontend from `:microfeatures`) and `openwakeword/OpenWakeWordEngine` (ONNX/TFLite via `ml/OnnxModelRunner` / `TfliteModelRunner`, selectable per `WakeWordEngineModel.OPENWAKEWORD` vs `OPENWAKEWORD_RT`). `SatelliteWakeWorkHandler` wraps whichever engine is active and normalizes it to `AudioResult`/`WakeWordDetection` callbacks consumed by `Satellite`. Audio capture itself goes through `audio/MicrophoneInput`. Its gain control and noise suppression are WebRTC's audio processing (AGC2 + noise suppression + high-pass), run natively via the `:webrtc-apm` module and wrapped by `audio/WebRtcMicProcessor` (the only app file that touches that module); the platform's own AGC/noise-suppression effects are deliberately not attached, only its echo canceller. WebRTC's output level is fixed, so the `mic_gain` setting (+-10 dB) is applied afterwards as a plain output gain (`WebRtcMicProcessor.applyGainDb`). The only other thing that alters mic gain is the optional `suppress_wake_sound` setting: `audio/MicSuppressor` turns the mic right down (-60 dB) from just before the wake sound plays until shortly after it ends, so a spoken wake sound isn't transcribed (`Satellite.playWakeWordDetectionSound`). `audio/MicLevelMonitor` measures the raw microphone level before any processing,, and supplies the wake word level used in arbitration and calibration (loudest 80 ms frame over the last 2 s). It doesn't change any audio. `audio/AudioDSP` holds small PCM conversion helpers.

Wyoming wire format lives in `wyoming/Packet.kt` (`WyomingPacket`, JSON header + optional binary payload) and `wyoming/WyomingTypes.kt` (event name constants, `SatelliteState`, custom event type constants). `WyomingInfoBuilder`/`WyomingCapabilitiesBuilder` construct the `info`/`capabilities` response payloads describing this device to HA.

### WebView ↔ native bridge

`utils/CustomWebView` + `utils/CustomWebViewClient` host the HA dashboard; `jsinterface/JavascriptInterface.kt` is the `@JavascriptInterface`-annotated bridge exposed into the page for JS-to-native calls (e.g. reading device info/settings from dashboard-side custom cards).

### Wake word arbitration (several devices hear one wake word)

Full description in [docs/wake-word-arbitration.md](docs/wake-word-arbitration.md); keep it in step with the code. In brief:

- Devices talk over UDP broadcast (`broadcasts/VacaUdpBroadcast`) and elect one master. Arbitration is **by wake word**: every device listening for a wake word that heard it, in any room, reports to the master, which picks one using `broadcasts/WakeWordArbiter` (pure, unit-tested): the loudest **calibrated** mic level if it clearly beats the next (3 dB), else the device that last answered (5 min), else the highest score, else the lowest device id. **Ducking is separate and still follows the area / custom-zone duck group** (`APPConfig.duckGroupKey`).
- Devices announce themselves every 10 s (`presence`, `broadcasts/PeerPresence`): a device with no other device listening for its wake word answers at once without arbitrating, and the master decides early once every such device has reported instead of waiting out the 150 ms window. A peer unheard for 35 s is dropped, so a device that doesn't announce itself (an older version) can lead to two answers; keep all devices on the same build.
- On detection every candidate device (`Satellite.handleWakeWordDetection`) plays the wake sound, starts an `audio/DetectionBuffer` (a subscription to the mic keeping frames from that moment) and reports. The winner starts the pipeline, which streams the kept audio and then live audio in order (`SatelliteAudioPipeline` is given `buffer.frames` in place of the live mic flow); losers cancel the buffer. Only the winner wakes the screen. A report arriving after the decision is told it lost at once.
- Everything under Settings → Experimental → Voice assistant is stored on the device in SharedPreferences and survives a restart (the app logs them as `Experimental settings: ...` when wake word detection starts). Two of them: `wake_word_arbitration` (on by default; off = the device answers every wake word it hears and neither reports nor reports interruptions) and the ducking scope `duck_scope` (`area` default, `zone`, or `disabled` = it neither sends nor reacts to `duck`; a disabled device has a blank duck group). The custom ducking zone, "Suppress wake sound" and "Microphone calibration" settings are in the same group.
- **Only devices that reported hearing the wake word take part in a decision.** A device that didn't hear it is never asked to stop or counted as busy. A device that hears the wake word while it is itself responding (`Satellite.isResponding`) interrupts at once (stops its pipeline, starts no new one, doesn't wait for a decision) and, if other devices listen for that wake word, reports with `responding = true`: the arbiter's rule 0 makes a responding reporter always win, so the others that heard it stand down. A device that interrupts isn't remembered as the last to answer.
- `wakeword/DetectionRearmGate` (tagged `REARM-FILTER`, removable on its own) ignores the rest of a wake word that has already fired: further detections are dropped until the score falls under half the threshold or the engine pauses for 300 ms.
- The level compared is the raw mic level before processing (`audio/MicLevelMonitor`, loudest 80 ms frame over the last 2 s) plus `APPConfig.wakeLevelOffsetDb`, set by the Microphone calibration wizard (`audio/WakeLevelCalibration` for the logic, `ui/components/MicrophoneCalibrationDialog`; Settings → Experimental → Voice assistant; SharedPreferences, not sent to HA). The wizard names the wake word and takes 5 detections in a normal voice (their median is offset to -30 dB, giving the calibration offset); while it runs detections only record a reading.

### Activity sensor

`device/sensors/ActivitySensor` reports `activity` (true/false) to HA and `ActivityTracker` (pure, unit-tested with a fake clock) holds the logic: a **trigger** (`ActivityEvents.trigger(config, source)`) makes the device active and restarts the timeout (`APPConfig.activityTimeout`, seconds, 0 = never inactive, key `activity_timeout`); a **hold** (`ActivityEvents.hold(config, key, held)`) keeps it active while a condition lasts and the timeout restarts when the last one is released. Report both through `config.eventBroadcaster` like other cross-cutting state. The sensor also listens to existing events (`currentPath`, `deviceBump`, `proximity`, `motion`, `screenOn`, `screenSaver`). Holds whose end could go unreported lapse by themselves (`ActivityEvents.MAX_HOLD_MS`). Any trigger ends a running screen saver, except that wake word, bump, motion and proximity follow their "screen on with..." setting (`endsScreenSaver`); a touch always ends it. Going inactive starts the screen saver if `APPConfig.screenSaverOnInactive` (`screen_saver_on_inactive`, off by default) is set and the screen is on. Music and Sendspin playing are deliberately neither a trigger nor a hold. Note the sensor is about people, so don't add periodic or automatic events as triggers (that would keep it on for ever).

### Foreground service lifecycle

`MainActivity` starts `service/VAForegroundService` (a `LifecycleService`), which in turn creates and starts `service/BackgroundTask` (the `WyomingTCPServer` subclass) — this is what keeps the Wyoming server/satellite alive while the Activity is backgrounded or the screen is off. `config.backgroundTaskStatus`/`config.backgroundTaskRunning` track this so `MainActivity.onResume` can detect and restart a dead background task.

### Settings/config persistence

`APPConfig` wraps default `SharedPreferences` plus a mix of transient in-memory fields. Most user-facing settings (wake word, thresholds, screen behavior, custom sounds, etc.) are `Delegates.observable` properties — changing one automatically notifies `eventBroadcaster` listeners (UI, `Satellite`, `MainActivity` screen handling) rather than requiring manual wiring. Server-driven settings arrive as a JSON blob over the custom Wyoming `settings` event and are applied via `APPConfig.processSettings`.

### Sendspin player

Optional (setting `APPConfig.sendspinEnabled`, key `sendspin_enabled`, settable on-device in Configuration or pushed by HA). `service/BackgroundTask` starts `sendspin/SendspinManager`, which runs a `SendspinPlayer` (native sendspin-cpp engine from the `:sendspin` module + `SendspinAudioOutput` AudioTrack) and advertises it over mDNS via `SendspinAdvertiser`; Music Assistant connects to it. It ducks via audio focus and the `voicePlaybackEnded` event, and publishes track info as the `sendspinNowPlaying` event, which `ui/components/NowPlayingOverlay` shows over the web view (transport buttons go back as `sendspinCommand` events). `APPConfig.sendspinPreferredServer` (key `sendspin_preferred_server`, blank = Auto) restricts the player to one server, chosen by the **server id** in its hello (`id:<server id>`, see `sendspin/SendspinServers.kt`), so a change of address, a VPN (Tailscale) or NAT doesn't matter (issue #422). The native bridge (`sendspin_jni.cpp`) reports every server whose hello arrives (`onServerSeen`, accepted or refused); `SendspinPlayer` keeps the last ten (`sendspin_seen_servers`) and sends them to HA in the capabilities (`sendspin_servers`), where the "Sendspin Music Assistant Server" select offers them by name. An older value, a web URL like `http://192.168.200.240:8095`, still works as an address limit (hostname resolved off the main thread, strict until it resolves) and is switched to `id:` by the device as soon as that server is accepted, with the new value sent to HA. The address a server last connected from is only a hint for connecting out (`connect_to`, backoff 1-30 s); it never decides who is accepted. The HA integration must never fill the setting in from the Music Assistant config entry's url. See `sendspin/README.md`.

### Bluetooth proxy

Optional (setting `APPConfig.bluetoothProxyEnabled`, key `bluetooth_proxy_enabled`, settable on-device in Configuration or pushed by HA). `service/BackgroundTask` starts `btproxy/BluetoothProxyManager`, which makes the device look like an ESPHome Bluetooth-proxy node to Home Assistant: `BtProxyApiServer` (pure-JVM ESPHome native API server on port 6053, **plaintext framing only** - no Noise encryption, so no key must be set in HA; hand-rolled protobuf in `ProtoIo`/`ApiMessages`), `BleScanner` (raw advertisement batching/dedupe), `GattManager` (connect/services/read/write/notify, 3 slots, per-connection op queue, synthetic ATT handles) and `BtProxyAdvertiser` (`_esphomelib._tcp` mDNS). Needs `BLUETOOTH_SCAN`+`BLUETOOTH_CONNECT` (or `ACCESS_FINE_LOCATION` pre-Android 12), requested via the `OPEN_PERMISSION_SCREEN` broadcast. Scanning continues with the screen off (#427): Android suspends unfiltered scans then, so `BleScanner` uses a match-all filter plus a non-empty one that nothing matches (Android 14+ ignores blank filters when deciding), the foreground service declares the location type so the scan keeps its location access, and the scan is renewed every 9 minutes before Android's time limit (10 min from Android 14, 30 before). Not checked on every device.

### Dashboard reconnect after the screen was off

On some devices (Fire tablets) the WebView never sends the `visibilitychange` (visible) event after the screen comes back on, and the HA frontend, which stopped reconnecting when it was hidden, stays on "connection lost" (#333). `CustomWebView.reconnectHaIfDisconnected` (called on `ACTION_SCREEN_ON` and `onResume`) waits 400 ms, then every 2 s for up to 6 tries, runs `HaReconnect.SCRIPT` and, only if the page is visible and `hass.connected === false`, dispatches that event itself. It never reloads the page (a restarting HA would leave it on an error page). The frontend's names (`home-assistant` element, `hass.connected`) are what it depends on.

### Custom/downloadable assets

Wake sounds, alarms, and custom wake word models can be supplied by the HA-side integration and are fetched via `utils/CustomFileDownloader` / `satellite/SatelliteCustomFilesHandler` into app-private storage, then indexed via `data/AvailableWakeSounds`, `data/AvailableAlarms`, `wakeword/AvailableWakeWords`.

## Conventions to follow

- Long-lived per-connection/per-interaction objects (`Satellite`, `SatelliteAudioPipeline`, the anonymous `WyomingTCPServer`/wake-word-handler subclasses) are written as **abstract classes with callback methods** (`onEvent`, `onStateChange`, `onFinish`, etc.) instantiated as anonymous objects at their call site, rather than passed-in interface/lambda parameters. Match this pattern when extending these areas rather than introducing a parallel callback-interface style.
- Cross-cutting state changes propagate via `Event`/`EventListener`/`EventNotifier` (`utils/Events.kt`) through `config.eventBroadcaster`, or via `BroadcastSender` string-constant broadcast actions for coarser app-level signals (satellite started/stopped, version mismatch, close app, etc.). Prefer these existing channels over new direct cross-references between `MainActivity`, `Satellite`, and the UI layer.
- `Timber` is the logging facade everywhere (planted in `VACAApplication`); there's also a thin `utils/Logger` wrapper used in some older code — prefer `Timber` directly for new code, matching most of the codebase.

## Home Assistant integration (`../custom_components/vaca`)

The integration lives in the parent repo (`custom_components/vaca`, subclassing HA core's Wyoming satellite). It must work with three HA versions at once:

1. **The minimum supported version** in `../hacs.json` (`"homeassistant"`, currently 2026.9.0).
2. **HA `master`** - the branch of the current stable release.
3. **HA `dev`** - the next release.

Rules:

- Before writing integration code, read the minimum version from `../hacs.json`, then check every HA API, import and base-class behaviour you rely on against all three sources, e.g. `https://raw.githubusercontent.com/home-assistant/core/<ref>/homeassistant/components/...` with `<ref>` the release tag from `hacs.json`, `master` and `dev`. Never check against `dev` alone: `async_get_selected_pipeline_id` is exported by `assist_pipeline` on `dev` and importing it broke the integration on an older core.
- **Deprecated or removed API:** keep a variant for each HA version that needs one. Pick it by feature detection (`try`/`except ImportError`, `getattr`, `inspect.signature`) rather than by comparing version numbers, so the right path is chosen on every version. Keep one clearly named helper per difference so the variants sit side by side and the old one is easy to delete.
- **New design (a replaced API, a new base-class hook, a new entity pattern):** support the new design and the old one. Prefer the new one where it exists, fall back to the old, and never make the integration require the new one unless `hacs.json` is raised (don't raise it just to use a newer API; tell the user instead).
- **Deprecation comment (no runtime warning):** wherever you keep an old variant because `master` or the `hacs.json` version still needs it, mark it with a comment starting `DEPRECATED-HA` that says which HA versions the old path is for and which version replaced it, e.g. `# DEPRECATED-HA (2026.12 and earlier): the intent timer handler, replaced by the timer list in HA 2027.1. Remove once the hacs.json minimum is 2027.1 or later.` Do not log a warning or call HA's deprecation helpers for it. The comment is how we find old paths to delete when the `hacs.json` minimum is raised: `grep -rn DEPRECATED-HA custom_components`.
- Say in your summary which variants you added, which HA versions each one covers, and anything you could not verify against one of the three sources.
- Run `/ha-compat` (`python ../tools/ha_compat_check.py`) after touching integration code, and before a release. It lists every import, override and `super()` call that breaks or is deprecated at the `hacs.json` version, `master` or `dev`.
