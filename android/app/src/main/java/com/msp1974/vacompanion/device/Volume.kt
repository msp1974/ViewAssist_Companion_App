package com.msp1974.vacompanion.device


import android.app.NotificationManager
import android.content.Context
import android.content.Context.AUDIO_SERVICE
import android.content.Context.NOTIFICATION_SERVICE
import android.database.ContentObserver
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.msp1974.vacompanion.settings.APPConfig
import com.msp1974.vacompanion.utils.Event
import com.msp1974.vacompanion.utils.FirebaseManager
import timber.log.Timber
import javax.inject.Inject
import kotlin.math.min

/**
 * Applies [VolumeMix] on a device with linked music and voice volumes: the system volume is the
 * larger of the two settings and the players scale the other (config.musicGain / voiceGain).
 */
internal class LinkedVolume(private val config: APPConfig, private val volumes: AudioVolumeManager) {
    /** The system volume we last set, so a different one read back is from outside the app. */
    @Volatile private var lastMaster = -1

    val active: Boolean get() = config.volumeStreamsLinked == "yes"

    /** Works out and records whether the device links them. Only asks the system once. */
    fun detectIfNeeded() {
        if (config.volumeStreamsLinked.isNotEmpty()) return
        when (volumes.detectLinkedNotificationAndMusic()) {
            true -> config.volumeStreamsLinked = "yes"
            false -> config.volumeStreamsLinked = "no"
            null -> {}
        }
        Timber.i("Music and voice volumes linked by the device: ${config.volumeStreamsLinked.ifEmpty { "unknown" }}")
    }

    fun apply() {
        val mix = VolumeMix.mix(config.musicVolume, config.notificationVolume)
        lastMaster = mix.master
        volumes.setVolume(AudioManager.STREAM_MUSIC, mix.master)
        config.musicGain = mix.musicGain
        config.voiceGain = mix.voiceGain
        Timber.d("Linked volumes: music ${config.musicVolume} voice ${config.notificationVolume} -> system ${mix.master}, gains ${mix.musicGain} / ${mix.voiceGain}")
    }

    /**
     * The system volume read back after a change. If it is not what we set, something else moved it
     * (a volume key): both settings follow in proportion and are returned for HA, else null.
     */
    fun onSystemVolume(index: Int): Pair<Int, Int>? {
        if (index == lastMaster) return null
        val max = volumes.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val (music, voice) = VolumeMix.scaled(config.musicVolume, config.notificationVolume, lastMaster, index, max)
        Timber.d("Linked volumes: system volume moved $lastMaster -> $index, music/voice $music/$voice")
        // Both settings are changed together, then applied once: applying after each would set the
        // system volume from a half-updated pair.
        updatingSettings = true
        try {
            config.musicVolume = music
            config.notificationVolume = voice
        } finally {
            updatingSettings = false
        }
        apply()
        return music to voice
    }

    /** True while [onSystemVolume] is changing the settings, so their change events are not applied. */
    @Volatile var updatingSettings = false
}

class VolumeObserver(
    private val context: Context,
    private val onVolumeChanged: (musicVolume:Int, notificationVolume:Int, alarmVolume:Int) -> Unit
) : ContentObserver(Handler(Looper.getMainLooper())) {

    private val audioManager = context.getSystemService(AUDIO_SERVICE) as AudioManager

    override fun onChange(selfChange: Boolean, uri: Uri?) {
        super.onChange(selfChange, uri)

        // We check the "music" stream specifically, but you can check others
        val musicVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val notificationVolume = audioManager.getStreamVolume(AudioManager.STREAM_NOTIFICATION)
        val alarmVolume = audioManager.getStreamVolume(AudioManager.STREAM_ALARM)
        onVolumeChanged(musicVolume, notificationVolume, alarmVolume)
    }

    fun register() {
        context.contentResolver.registerContentObserver(
            Settings.System.CONTENT_URI,
            true,
            this
        )
    }

    fun unregister() {
        context.contentResolver.unregisterContentObserver(this)
    }
}

internal class AudioVolumeManager(context: Context) {
    private val audioManager = context.getSystemService(AUDIO_SERVICE) as AudioManager

    fun getStreamMaxVolume(stream: Int): Int {
        return audioManager.getStreamMaxVolume(stream)
    }

    fun setVolume(stream: Int, volume: Int) {
        audioManager.setStreamVolume(stream, min(getStreamMaxVolume(stream) ,volume).toInt(), 0)
    }

    fun getVolume(stream: Int): Float {
        return audioManager.getStreamVolume(stream).toFloat() / getStreamMaxVolume(stream).toFloat()
    }

    fun getIndex(stream: Int): Int = audioManager.getStreamVolume(stream)

    /**
     * Whether setting the notification volume also moves the music volume, as it does on a Meta
     * Portal+. Asked of the system by trying it - the model can't be relied on - and put back
     * straight away. Null if it couldn't be tried (Do Not Disturb stops a notification volume
     * change, or there is no room to probe); the caller tries again next start.
     */
    fun detectLinkedNotificationAndMusic(): Boolean? {
        val max = min(getStreamMaxVolume(AudioManager.STREAM_MUSIC), getStreamMaxVolume(AudioManager.STREAM_NOTIFICATION))
        val music = getIndex(AudioManager.STREAM_MUSIC)
        val notification = getIndex(AudioManager.STREAM_NOTIFICATION)
        val probe = VolumeMix.probeIndex(notification, music, max) ?: return null
        return try {
            audioManager.setStreamVolume(AudioManager.STREAM_NOTIFICATION, probe, 0)
            val linked = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) == probe
            audioManager.setStreamVolume(AudioManager.STREAM_NOTIFICATION, notification, 0)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, music, 0)
            linked
        } catch (e: Exception) {
            Timber.w("Could not probe for linked volumes: ${e.message}")
            runCatching {
                audioManager.setStreamVolume(AudioManager.STREAM_NOTIFICATION, notification, 0)
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, music, 0)
            }
            null
        }
    }
}

class VolumeManager(val context: Context) {
    @Inject
    lateinit var deviceManager: DeviceManager

    private val config get() = deviceManager.config

    val firebase = FirebaseManager.getInstance(context)

    fun setVolume(stream: Int, volume: Int) {
        try {
            val audioManager = AudioVolumeManager(context)
            audioManager.setVolume(stream, volume)
            Timber.d("Set volume $stream to $volume")
        } catch (e: Exception) {
            Timber.d("Error setting volume: ${e.message.toString()}")
            firebase.logException(e)
        }
    }

    fun setDoNotDisturb(enable: Boolean) {
        val notificationManager =  context.getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val isInDND = notificationManager.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
        if (isInDND != enable) {
            if (notificationManager.isNotificationPolicyAccessGranted) {
                Timber.d("Setting do not disturb to $enable")
                if (enable) {
                    notificationManager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_NONE)
                } else {
                    notificationManager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
                }
            } else {
                Timber.w("Unable to set do not disturb, notification policy access not granted")
                config.eventBroadcaster.notifyEvent(
                    Event(
                        "showToastMessage",
                        "",
                        "Unable to set do not disturb.  Permission not granted."
                    )
                )
            }
        }
    }
}
