package com.msp1974.vacompanion.device.sensors

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import com.msp1974.vacompanion.audio.AudioInRouter
import com.msp1974.vacompanion.audio.addressOrBlank
import kotlinx.coroutines.launch

class MicInputSensor(private val context: Context) : Sensor {

    companion object {
        internal val basicSensor = Sensor.BasicSensor(
            "mic_input",
            type = -4, // Custom type
            name = "Microphone Input Sensor",
        )
    }

    override var onUpdate: ((String, Any) -> Unit)? = null
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var currentState = MicInputState()

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            updateInputs()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            updateInputs()
        }
    }

    // Device connect/disconnect isn't the only thing that changes the active mic - a
    // MicrophoneInput (re)starting also (re)resolves it without adding/removing any device, so
    // that needs its own trigger to be reflected here.
    private val activeMicInputListener: () -> Unit = { updateInputs() }

    init {
        audioManager.registerAudioDeviceCallback(deviceCallback, null)
        AudioInRouter.addActiveMicInputListener(activeMicInputListener)
    }

    private fun updateInputs() {
        val devices = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        
        val filteredDevices = devices.filter { device ->
            AudioInRouter.isUsableMicrophoneType(device.type)
        }

        val inputNames = filteredDevices.map { device ->
            // The address ("bottom", "back") is what tells apart devices of one type, such as
            // a tablet's two built-in mics, which would otherwise collapse into one entry.
            val address = if (device.type == AudioDeviceInfo.TYPE_BUILTIN_MIC && device.addressOrBlank.isNotBlank()) " - ${device.addressOrBlank}" else ""
            "${device.productName} (${AudioInRouter.getDeviceTypeName(device.type)})$address"
        }.distinct()

        val activeInput = AudioInRouter.activeMicInput

        val newState = MicInputState(
            availableInputs = inputNames,
            activeInput = activeInput
        )

        if (newState != currentState) {
            currentState = newState
            Sensor.sensorWorkerScope.launch {
                onSensorUpdated(basicSensor.id, currentState)
            }
        }
    }

    override fun hasSensor(context: Context): Boolean = true

    override fun requiredPermissions(): Array<String> = emptyArray()

    override suspend fun getAvailableSensors(context: Context): List<Sensor.BasicSensor> {
        return listOf(basicSensor)
    }

    override suspend fun requestSensorUpdate(context: Context) {
        updateInputs()
    }

    override fun stop() {
        audioManager.unregisterAudioDeviceCallback(deviceCallback)
        AudioInRouter.removeActiveMicInputListener(activeMicInputListener)
    }
}
