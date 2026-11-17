package com.msp1974.vacompanion.satellite

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import com.msp1974.vacompanion.players.AlarmService
import com.msp1974.vacompanion.players.SoundEffectsPlayer
import com.msp1974.vacompanion.players.ThinkingSoundPlayer
import com.msp1974.vacompanion.players.MusicPlayerService
import com.msp1974.vacompanion.players.VoicePlayerService
import com.msp1974.vacompanion.settings.APPConfig
import com.msp1974.vacompanion.utils.Event
import timber.log.Timber

@SuppressLint("UnsafeOptInUsageError")
class SatelliteMediaManager(val context: Context, val config: APPConfig) {
    val soundPlayer = SoundEffectsPlayer(context, config)
    val thinkingPlayer = ThinkingSoundPlayer(context, config)
    val voicePlayer = VoiceManager(context, config)
    val musicPlayer = MusicManager(context)
    val alarmPlayer = AlarmManager(context)

    suspend fun stopAll() {
        Timber.d("Stopping media manager")
        soundPlayer.stop()
        thinkingPlayer.release()
        voicePlayer.stop()
        musicPlayer.stop()
        alarmPlayer.stop()
    }

    class AlarmManager(val context: Context) {
        val alarmService = Intent(context, AlarmService::class.java)

        fun start(uri: String) {
            alarmService.putExtra("uri", uri)
            context.startService(alarmService)
        }

        fun stop() {
            context.stopService(alarmService)
        }

        fun isSounding(): Boolean {
            return AlarmService.sInstance != null
        }
    }

    class MusicManager(val context: Context) {
        val musicService = Intent(context, MusicPlayerService::class.java)

        fun play(url: String, volume: Float) {
            musicService.putExtra("url", url)
            musicService.putExtra("volume", volume)
            context.startService(musicService)
        }

        fun pause() {
            MusicPlayerService.sInstance?.pause()
        }

        fun resume() {
            MusicPlayerService.sInstance?.resume()
        }

        fun stop() {
            context.stopService(musicService)
        }

        fun setVolume(volume: Float) {
            MusicPlayerService.sInstance?.setVolume(volume)
        }
    }


    class VoiceManager(val context: Context, val config: APPConfig) {
        val voiceService = Intent(context, VoicePlayerService::class.java)

        // Always starts the service, even if one is already running: that re-requests audio focus
        // (which ducks the music) if it was abandoned, and it queues behind any stop already sent
        // rather than racing a service that is about to be destroyed.
        fun start() {
            context.startService(voiceService)
        }

        fun play(rate: Int, width: Int, channels: Int) {
            VoicePlayerService.sInstance?.start(rate, width, channels)
        }

        fun requestAudioFocus() {
            VoicePlayerService.sInstance?.hasAudioFocus?.let {
                if (!it) {
                    VoicePlayerService.sInstance?.requestAudioFocus()
                }
            }
        }

        fun abandonAudioFocus() {
            VoicePlayerService.sInstance?.hasAudioFocus?.let {
                if (it) {
                    VoicePlayerService.sInstance?.abandonAudioFocus()
                }
            }
        }

        // Lets players that duck for the assistant (music, Sendspin) know it has finished.
        private fun notifyPlaybackEnded() {
            MusicPlayerService.sInstance?.onVoicePlaybackEnded()
            config.eventBroadcaster.notifyEvent(Event("voicePlaybackEnded", "", ""))
        }

        fun flush() {
            if (isRunning()) {
                VoicePlayerService.sInstance?.stop(false)
                notifyPlaybackEnded()
            }
        }

        fun forceStop(releaseAudioFocus: Boolean = true) {
            if (isRunning()) {
                stop(true, releaseAudioFocus)
                notifyPlaybackEnded()
            }
        }

        fun stop(force: Boolean = false, releaseAudioFocus: Boolean = true) {
            try {
                VoicePlayerService.sInstance?.stop(force, releaseAudioFocus)
                context.stopService(voiceService)
            } catch (e: Exception) {
                Timber.e(e)
            }
            notifyPlaybackEnded()
        }

        fun writeData(data: ByteArray) {
            VoicePlayerService.sInstance?.writeAudio(data)
        }

        fun isReady(): Boolean {
            return try {
                VoicePlayerService.sInstance!!.isReady
            } catch (e: Exception) {
                false
            }
        }

        fun isPlaying(): Boolean {
            return try {
                VoicePlayerService.sInstance!!.isPlaying
            } catch (e: Exception) {
                false
            }
        }

        fun isRunning(): Boolean {
            return VoicePlayerService.sInstance != null
        }
    }
}