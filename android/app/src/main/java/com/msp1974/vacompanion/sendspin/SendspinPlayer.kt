package com.msp1974.vacompanion.sendspin

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Patterns
import com.msp1974.sendspin.NativeSendspin
import com.msp1974.sendspin.NativeSendspinCallbacks
import com.msp1974.vacompanion.broadcasts.VacaBroadcastMessage
import com.msp1974.vacompanion.audio.AudioOutputRouter
import com.msp1974.vacompanion.players.VoicePlayerService
import com.msp1974.vacompanion.settings.APPConfig
import com.msp1974.vacompanion.utils.Event
import com.msp1974.vacompanion.utils.EventListener
import timber.log.Timber
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import java.net.URISyntaxException
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * One Sendspin player: the native sendspin-cpp engine plus the Android audio output and the
 * playback feedback loop that keeps it synchronised with the server.
 *
 * Home Assistant / Music Assistant connect to this device (it is advertised over mDNS by
 * [SendspinAdvertiser]) and stream audio to it. Audio focus is handled the same way as the other
 * players, so music ducks while the voice assistant is listening or speaking.
 *
 * Bad construction (e.g. no free port) is reported through [isRunning] rather than an exception.
 */
class SendspinPlayer(
    private val context: Context,
    private val config: APPConfig,
    clientId: String,
    playerName: String,
    softwareVersion: String,
) : NativeSendspinCallbacks, EventListener {

    private val output = SendspinAudioOutput()
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val destroyed = AtomicBoolean(false)

    // Bumped on every change so a slow lookup for an old setting can't overwrite a newer one.
    private val preferredGeneration = AtomicInteger()
    private val resolver = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "sendspin-resolve").apply { isDaemon = true }
    }

    @Volatile
    private var handle = 0L

    @Volatile
    private var feedbackThread: Thread? = null

    /** The port the Sendspin server connects to, valid while [isRunning]. */
    var port = 0
        private set

    val isRunning: Boolean get() = handle != 0L

    val isConnected: Boolean get() = handle != 0L && NativeSendspin.nativeIsConnected(handle)

    // Player volume as the server sees it (0-100), and the ducking applied on top of it.
    @Volatile private var volume = prefs.getInt(PREF_VOLUME, config.musicVolume).coerceIn(0, 100)
    @Volatile private var muted = prefs.getBoolean(PREF_MUTED, false)
    @Volatile private var ducked = false
    @Volatile private var duckRampGain = 1f
    private var hasAudioFocus = false
    private var focusRequest: AudioFocusRequest? = null

    // What the now-playing overlay shows; see publishNowPlaying().
    private val nowPlayingLock = Any()
    private var streamActive = false
    private var groupPlaying = false
    private var title = ""
    private var artist = ""
    private var album = ""
    private var artworkUrl: String? = null
    private var durationMs = 0L
    private var positionMs = 0L
    private var positionAtMs = 0L
    private var speed = -1
    private var commands = emptySet<String>()
    private var shuffle = false
    private var repeat = "off"
    private var colors = SendspinColors()
    private var published = SendspinNowPlaying()

    private val focusAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    init {
        output.setPreferredDevice(AudioOutputRouter.resolvePreferredDevice(context, config))
        applyGain()

        val formats = intArrayOf(
            // codec, channels, sample rate, bit depth - in the order offered to the server.
            NativeSendspin.CODEC_FLAC, 2, SAMPLE_RATE, 16,
            NativeSendspin.CODEC_PCM, 2, SAMPLE_RATE, 16,
            NativeSendspin.CODEC_OPUS, 2, SAMPLE_RATE, 16,
            NativeSendspin.CODEC_FLAC, 1, SAMPLE_RATE, 16,
            NativeSendspin.CODEC_PCM, 1, SAMPLE_RATE, 16,
            NativeSendspin.CODEC_OPUS, 1, SAMPLE_RATE, 16,
        )

        // The default port may be taken (e.g. another Sendspin client on the device). The library
        // doesn't report a failed bind from start(), so find a free port first.
        val candidate = (BASE_PORT until BASE_PORT + PORT_ATTEMPTS).firstOrNull { isPortFree(it) }
        if (candidate == null) {
            Timber.e("Sendspin: no free port in $BASE_PORT..${BASE_PORT + PORT_ATTEMPTS - 1}")
        } else {
            val created = NativeSendspin.nativeCreate(
                callbacks = this,
                clientId = clientId,
                name = playerName,
                productName = "View Assist Companion App",
                manufacturer = "VACA",
                softwareVersion = softwareVersion,
                serverPort = candidate,
                audioBufferCapacity = AUDIO_BUFFER_BYTES,
                formats = formats,
            )
            if (created != 0L) {
                if (NativeSendspin.nativeStart(created)) {
                    handle = created
                    port = candidate
                } else {
                    NativeSendspin.nativeDestroy(created)
                }
            }
        }

        if (handle == 0L) {
            Timber.e("Sendspin: failed to start")
        } else {
            NativeSendspin.nativeUpdateVolume(handle, volume)
            NativeSendspin.nativeUpdateMuted(handle, muted)
            applyPreferredServer()
            config.eventBroadcaster.addListener(this)
            startFeedbackLoop()
            Timber.i("Sendspin: listening on port $port")
        }
    }

    private fun isPortFree(port: Int): Boolean = try {
        ServerSocket(port).use { true }
    } catch (_: IOException) {
        false
    }

    // ---- Preferred server --------------------------------------------------------------

    // Works out the preferred server's IPv4 address - looking a hostname up off the main thread -
    // and hands it, with the URL to connect out to, to the native player. Strict: with a server
    // chosen but not (yet) resolvable, every other server is refused rather than accepted, and the
    // lookup is retried.
    private fun applyPreferredServer() {
        val generation = preferredGeneration.incrementAndGet()
        // Chosen by id: that alone decides which server is accepted, so there is no address to
        // work out. The address it last connected from is only a place to try connecting out to.
        val serverId = SendspinServerSetting.idOf(config.sendspinPreferredServer)
        if (serverId.isNotEmpty()) {
            val hint = config.sendspinSeenServers.firstOrNull { it.id == serverId }?.address.orEmpty()
            pushPreferredServer(
                ip = "",
                connectUrl = if (Patterns.IP_ADDRESS.matcher(hint).matches()) connectUrl(hint) else "",
                serverId = serverId,
            )
            return
        }
        // An older setting: the server's web URL, which limits it to that address.
        val url = SendspinServerSetting.urlOf(config.sendspinPreferredServer)
        if (url.isBlank()) {
            pushPreferredServer("", "")
            return
        }
        val host = try {
            URI(if ("://" in url) url else "http://$url").host
        } catch (_: URISyntaxException) {
            null
        }
        if (host.isNullOrBlank()) {
            Timber.w("Sendspin: preferred server '$url' has no host, refusing all servers")
            pushPreferredServer(UNRESOLVED, "")
            return
        }
        if (Patterns.IP_ADDRESS.matcher(host).matches()) {
            pushPreferredServer(host, connectUrl(host))
            return
        }
        // Refuse everything until the name resolves.
        pushPreferredServer(UNRESOLVED, "")
        resolveHost(host, generation)
    }

    private fun resolveHost(host: String, generation: Int) {
        if (destroyed.get()) return
        try {
            resolver.execute {
                if (generation != preferredGeneration.get()) return@execute
                val ip = try {
                    InetAddress.getAllByName(host).firstOrNull { it is Inet4Address }?.hostAddress
                } catch (e: Exception) {
                    null
                }
                if (generation != preferredGeneration.get()) return@execute
                if (ip != null) {
                    Timber.i("Sendspin: preferred server $host resolved to $ip")
                    pushPreferredServer(ip, connectUrl(ip))
                    // Re-resolve now and then in case its address changes.
                    resolver.schedule({ recheckHost(host, ip, generation) }, RESOLVE_REFRESH_MS, TimeUnit.MILLISECONDS)
                } else {
                    Timber.w("Sendspin: can't resolve preferred server '$host', refusing all servers; retrying")
                    resolver.schedule({ resolveHost(host, generation) }, RESOLVE_RETRY_MS, TimeUnit.MILLISECONDS)
                }
            }
        } catch (_: RejectedExecutionException) {
            // Shutting down.
        }
    }

    private fun recheckHost(host: String, current: String, generation: Int) {
        if (generation != preferredGeneration.get() || destroyed.get()) return
        val ip = try {
            InetAddress.getAllByName(host).firstOrNull { it is Inet4Address }?.hostAddress
        } catch (e: Exception) {
            null
        }
        if (generation != preferredGeneration.get()) return
        if (ip != null && ip != current) {
            Timber.i("Sendspin: preferred server $host moved to $ip")
            pushPreferredServer(ip, connectUrl(ip))
        }
        try {
            resolver.schedule({ recheckHost(host, ip ?: current, generation) }, RESOLVE_REFRESH_MS, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun connectUrl(ip: String) = "ws://$ip:$SERVER_SENDSPIN_PORT$SERVER_SENDSPIN_PATH"

    private fun pushPreferredServer(ip: String, connectUrl: String, serverId: String = "") {
        val h = handle
        if (h != 0L) NativeSendspin.nativeSetPreferredServer(h, serverId, ip, connectUrl)
    }

    fun destroy() {
        if (!destroyed.compareAndSet(false, true)) return
        config.eventBroadcaster.removeListener(this)
        feedbackThread?.interrupt()
        feedbackThread = null
        resolver.shutdownNow()
        mainHandler.removeCallbacksAndMessages(null)
        val h = handle
        handle = 0L
        if (h != 0L) NativeSendspin.nativeDestroy(h)
        output.release()
        abandonAudioFocus()
        resetNowPlaying()
        Timber.i("Sendspin: stopped")
    }

    // ---- Playback feedback ---------------------------------------------------------------

    // The library schedules audio against how much has actually been presented, so report that
    // frequently from a thread that isn't starved by UI work.
    private fun startFeedbackLoop() {
        val thread = Thread {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            while (!destroyed.get()) {
                val h = handle
                if (h != 0L) {
                    output.pollPlayed()?.let { played ->
                        NativeSendspin.nativeNotifyAudioPlayed(h, played.frames.toInt(), played.atUs)
                    }
                }
                try {
                    Thread.sleep(FEEDBACK_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
        thread.name = "SendspinFeedback"
        thread.isDaemon = true
        feedbackThread = thread
        thread.start()
    }

    // ---- NativeSendspinCallbacks ---------------------------------------------------------

    override fun onAudioWrite(buffer: ByteBuffer, length: Int, timeoutMs: Int): Int =
        output.write(buffer, length, timeoutMs)

    override fun onStreamStart(sampleRate: Int, channels: Int, bitDepth: Int) {
        Timber.d("Sendspin: stream start rate=$sampleRate channels=$channels bitDepth=$bitDepth")
        synchronized(nowPlayingLock) { streamActive = true }
        publishNowPlaying()
        // Only one source at a time: the music player yields to Sendspin.
        config.eventBroadcaster.notifyEvent(Event("sendspinPlaybackStarted", "", ""))
        if (!output.start(sampleRate, channels, bitDepth)) return
        // The voice assistant may already hold focus; a fresh request then wins outright rather
        // than ducking us, so start ducked ourselves and let onVoicePlaybackEnded() release it.
        ducked = voiceHoldsFocus()
        duckRampGain = if (ducked) duckLevel() else 1f
        applyGain()
        requestAudioFocus()
    }

    override fun onStreamEnd() {
        Timber.d("Sendspin: stream end")
        output.pause()
        abandonAudioFocus()
        synchronized(nowPlayingLock) { streamActive = false }
        publishNowPlaying()
    }

    override fun onVolumeChanged(volume: Int) {
        this.volume = volume
        prefs.edit().putInt(PREF_VOLUME, volume).apply()
        applyGain()
    }

    /** Sets the volume from this device rather than the server, and tells the server. */
    private fun setVolumeFromDevice(percent: Int) {
        val value = percent.coerceIn(0, 100)
        onVolumeChanged(value)
        val h = handle
        if (h != 0L) NativeSendspin.nativeUpdateVolume(h, value)
    }

    override fun onMuteChanged(muted: Boolean) {
        this.muted = muted
        prefs.edit().putBoolean(PREF_MUTED, muted).apply()
        applyGain()
    }

    override fun onServerSeen(serverId: String, name: String, address: String, accepted: Boolean) {
        Timber.i("Sendspin: server '$name' ($serverId) ${if (accepted) "accepted" else "refused"}")
        // Keep it, so Home Assistant can offer it by name.
        val before = config.sendspinSeenServers
        val after = SeenServers.record(before, serverId, name, address, System.currentTimeMillis())
        if (after !== before) {
            config.sendspinSeenServers = after
            config.eventBroadcaster.notifyEvent(Event("sendspinServersChanged", before.size, after.size))
        }

        // A server chosen the older way, by its web URL, is now known by id: switch the setting to
        // the id so it no longer depends on the address, and tell HA so its select follows.
        val setting = config.sendspinPreferredServer
        if (accepted && SendspinServerSetting.urlOf(setting).isNotEmpty()) {
            val pinned = SendspinServerSetting.forId(serverId)
            Timber.i("Sendspin: preferred server '$setting' is '$name', now chosen by its id")
            config.pendingHaSettings["sendspin_preferred_server"] = pinned
            config.sendspinPreferredServer = pinned
            config.eventBroadcaster.notifyEvent(Event("sendSettingToHA", "sendspin_preferred_server", pinned))
        }
    }

    override fun onConnectionChanged(connected: Boolean, serverName: String?) {
        Timber.i("Sendspin: ${if (connected) "connected to $serverName" else "disconnected"}")
        if (!connected) {
            output.pause()
            abandonAudioFocus()
            resetNowPlaying()
        }
    }

    override fun onMetadata(
        title: String?,
        artist: String?,
        album: String?,
        artworkUrl: String?,
        progressMs: Long,
        durationMs: Long,
        speed: Int,
    ) {
        synchronized(nowPlayingLock) {
            this.title = title.orEmpty()
            this.artist = artist.orEmpty()
            this.album = album.orEmpty()
            this.artworkUrl = artworkUrl
            this.durationMs = durationMs.coerceAtLeast(0)
            this.positionMs = progressMs.coerceAtLeast(0)
            this.positionAtMs = SystemClock.elapsedRealtime()
            this.speed = speed
        }
        publishNowPlaying()
    }

    override fun onMetadataCleared() {
        resetNowPlaying()
    }

    // Ducking is by area/custom zone, not Sendspin group, so the group id isn't needed.
    override fun onGroupChanged(groupId: String) {}

    override fun onPlaybackStateChanged(playing: Boolean) {
        synchronized(nowPlayingLock) { groupPlaying = playing }
        publishNowPlaying()
    }

    override fun onControllerState(commands: String, shuffle: Boolean, repeat: String) {
        synchronized(nowPlayingLock) {
            this.commands = commands.split(',').filter { it.isNotEmpty() }.toSet()
            this.shuffle = shuffle
            this.repeat = repeat
        }
        publishNowPlaying()
    }

    override fun onColors(backgroundDark: Int, backgroundLight: Int, onDark: Int, onLight: Int) {
        synchronized(nowPlayingLock) {
            colors = SendspinColors(backgroundDark, backgroundLight, onDark, onLight)
        }
        publishNowPlaying()
    }

    private fun resetNowPlaying() {
        synchronized(nowPlayingLock) {
            streamActive = false
            groupPlaying = false
            title = ""
            artist = ""
            album = ""
            artworkUrl = null
            durationMs = 0
            positionMs = 0
            speed = -1
            commands = emptySet()
            shuffle = false
            repeat = "off"
            colors = SendspinColors()
        }
        publishNowPlaying()
    }

    // Tells the UI what to show, as a config event like the other cross-component state. Only
    // changes are sent.
    private fun publishNowPlaying() {
        val old: SendspinNowPlaying
        val new: SendspinNowPlaying
        synchronized(nowPlayingLock) {
            config.sendspinPlaying = streamActive
            val hasTrack = title.isNotBlank() || artist.isNotBlank()
            new = SendspinNowPlaying(
                title = title,
                artist = artist,
                album = album,
                artworkUrl = artworkUrl,
                durationMs = durationMs,
                positionMs = positionMs,
                positionAtMs = positionAtMs,
                speed = speed,
                active = (streamActive || groupPlaying) && hasTrack,
                playing = groupPlaying && speed != 0,
                commands = commands,
                shuffle = shuffle,
                repeat = repeat,
                colors = colors,
            )
            if (new == published) return
            old = published
            published = new
        }
        config.eventBroadcaster.notifyEvent(Event("sendspinNowPlaying", old, new))
    }

    // ---- Gain / ducking ------------------------------------------------------------------

    private fun applyGain() {
        // musicGain is below 1 only where the music and voice volumes are linked (#281)
        val level = volume / 100f * config.musicGain
        val effective = when {
            muted -> 0f
            ducked -> minOf(level, duckRampGain)
            else -> level
        }
        output.setGain(effective)
    }

    private fun duckLevel(): Float = (config.duckingVolume / 50f).coerceIn(0f, 1f)

    // VoicePlayerService is @UnstableApi (media3), so using it needs an opt-in.
    @androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
    private fun voiceHoldsFocus(): Boolean = VoicePlayerService.sInstance?.hasAudioFocus == true

    private fun duck() {
        mainHandler.removeCallbacks(unduckStep)
        ducked = true
        duckRampGain = duckLevel()
        applyGain()
    }

    // Brings the volume back gradually so music doesn't jump when the assistant finishes.
    private fun unduck() {
        if (!ducked) return
        mainHandler.removeCallbacks(unduckStep)
        unduckStep.run()
    }

    private val unduckStep = object : Runnable {
        override fun run() {
            if (!ducked) return
            duckRampGain += UNDUCK_STEP
            if (duckRampGain >= volume / 100f || duckRampGain >= 1f) {
                ducked = false
                duckRampGain = 1f
            } else {
                mainHandler.postDelayed(this, UNDUCK_INTERVAL_MS)
            }
            applyGain()
        }
    }

    private fun requestAudioFocus() {
        if (hasAudioFocus) return
        val request = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(focusAttributes)
            .setAcceptsDelayedFocusGain(true)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener({ change ->
                when (change) {
                    AudioManager.AUDIOFOCUS_GAIN -> {
                        hasAudioFocus = true
                        if (!voiceHoldsFocus()) unduck()
                    }
                    AudioManager.AUDIOFOCUS_LOSS,
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                        hasAudioFocus = false
                        duck()
                    }
                }
            }, mainHandler)
            .build()
            .also { focusRequest = it }
        hasAudioFocus = audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonAudioFocus() {
        focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        hasAudioFocus = false
    }

    // ---- Config events -------------------------------------------------------------------

    override fun onEventTriggered(event: Event) {
        when (event.eventName) {
            "sendspin_preferred_server" -> {
                applyPreferredServer()
            }
            "audioOutputId" ->
                output.setPreferredDevice(AudioOutputRouter.resolvePreferredDevice(context, config))
            "musicGain" -> applyGain()
            // A set-volume action while Sendspin is the thing playing (0-100).
            "sendspinSetVolume" -> (event.newValue as? Float)?.let { setVolumeFromDevice(it.toInt()) }
            // A transport button on the now-playing overlay.
            "sendspinCommand" -> {
                val command = event.newValue as? String ?: return
                val h = handle
                if (h != 0L) NativeSendspin.nativeSendCommand(h, command, 0)
            }
            // The assistant finished speaking: no focus callback of our own fires if we started
            // ducked (see onStreamStart), so release the duck here.
            "voicePlaybackEnded" -> mainHandler.post { if (!voiceHoldsFocus()) unduck() }
            "duckingVolume" -> mainHandler.post { if (ducked) duck() }
            // The music player was asked to play: stop Sendspin so the two don't play over each other.
            "musicPlayerStarting" -> {
                val h = handle
                val active = synchronized(nowPlayingLock) { streamActive || groupPlaying }
                if (h != 0L && active) NativeSendspin.nativeSendCommand(h, "stop", 0)
            }
            // Another VACA device heard a wake word / finished its pipeline (UDP broadcast).
            // React if we're in the sender's duck group (same area or custom zone).
            "remoteWakeWordDetected" -> mainHandler.post {
                if (isRelevantTo(event) && isGroupPlaying()) {
                    duck()
                    // Failsafe in case the matching "pipeline completed" broadcast is lost.
                    mainHandler.removeCallbacks(remoteUnduck)
                    mainHandler.postDelayed(remoteUnduck, REMOTE_DUCK_TIMEOUT_MS)
                }
            }
            "remotePipelineCompleted" -> mainHandler.post { if (isRelevantTo(event)) remoteUnduck.run() }
        }
    }

    private fun isRelevantTo(event: Event): Boolean =
        (event.newValue as? VacaBroadcastMessage)
            ?.isRelevantTo(config.duckGroupKey) == true

    private fun isGroupPlaying(): Boolean = synchronized(nowPlayingLock) { groupPlaying }

    private val remoteUnduck: Runnable = object : Runnable {
        override fun run() {
            mainHandler.removeCallbacks(this)
            if (ducked && !voiceHoldsFocus()) unduck()
        }
    }

    companion object {
        private const val PREFS = "sendspin_player"
        private const val PREF_VOLUME = "volume"
        private const val PREF_MUTED = "muted"

        // Sendspin's default client port; fall back upward if it is already in use.
        const val BASE_PORT = 8928
        private const val PORT_ATTEMPTS = 4

        // Where Music Assistant's Sendspin server listens, for connecting out to the preferred
        // server (the preferred-server setting holds its web URL, which is a different port).
        private const val SERVER_SENDSPIN_PORT = 8927
        private const val SERVER_SENDSPIN_PATH = "/sendspin"
        // Passed to the native player when the preferred server can't be worked out yet: matches
        // no address, so every server is refused.
        private const val UNRESOLVED = "unresolved"
        private const val RESOLVE_RETRY_MS = 10_000L
        private const val RESOLVE_REFRESH_MS = 60_000L

        private const val SAMPLE_RATE = 48_000
        private const val AUDIO_BUFFER_BYTES = 1_000_000
        private const val FEEDBACK_INTERVAL_MS = 10L

        private const val UNDUCK_STEP = 0.1f
        private const val UNDUCK_INTERVAL_MS = 100L
        private const val REMOTE_DUCK_TIMEOUT_MS = 60_000L
    }
}
