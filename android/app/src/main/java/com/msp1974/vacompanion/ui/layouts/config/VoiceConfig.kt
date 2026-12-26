package com.msp1974.vacompanion.ui.layouts.config

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import com.msp1974.vacompanion.ui.VAViewModel

private const val WAKE = "Wake word"

fun voiceConfig(vm: VAViewModel): ConfigSection {
    val c = vm.config
    return ConfigSection(
        "Voice Assistant", Icons.Default.Mic, listOf(
            ConfigItem.Options(WAKE, "Detection engine", null, Icons.Default.Memory,
                key = "wake_word_engine",
                optionsProvider = {
                    val engines = mutableListOf("microwakeword", "openwakeword", "openwakeword_rt")
                    if (!c.availableWakeWords?.get("PRYON").isNullOrEmpty()) {
                        engines.add("pryon")
                    }
                    friendlyOptions(*engines.toTypedArray())
                },
                get = { c.wakeWordEngine }, set = { c.wakeWordEngine = it }),
            ConfigItem.Options(WAKE, "Wake word", "Choices depend on the detection engine", Icons.Default.RecordVoiceOver,
                key = "wake_word",
                optionsProvider = {
                    val engine = c.wakeWordEngine.uppercase()
                    c.availableWakeWords?.get(engine).orEmpty().map { ConfigOption(it.id, friendly(it.id)) }
                        .ifEmpty { listOf(ConfigOption(c.wakeWord, friendly(c.wakeWord))) }
                },
                get = { c.wakeWord }, set = { c.wakeWord = it }),
            ConfigItem.Options(WAKE, "Wake word 2", "Optional. Uses the same engine, and Home Assistant can answer it with a different assistant", Icons.Default.RecordVoiceOver,
                key = "wake_word_2",
                optionsProvider = {
                    val engine = c.wakeWordEngine.uppercase()
                    listOf(ConfigOption("none", "None")) +
                        c.availableWakeWords?.get(engine).orEmpty().map { ConfigOption(it.id, friendly(it.id)) }
                },
                get = { c.wakeWord2 }, set = { c.wakeWord2 = it }),
            ConfigItem.FloatValue(WAKE, "Detection threshold", "How sure the device must be before it responds",
                Icons.Default.Tune, key = "wake_word_threshold", min = 1f, max = 10f, step = 0.5f,
                get = { c.wakeWordThreshold * 10 }, set = { c.wakeWordThreshold = it / 10f }),
            ConfigItem.Options(WAKE, "Wake sound", "Sound played when the wake word is heard", Icons.Default.MusicNote,
                key = "wake_word_sound",
                optionsProvider = {
                    listOf(ConfigOption("none", "None")) +
                        c.availableWakeSounds.map { ConfigOption(it.id, it.name) }
                },
                get = { c.wakeWordSound }, set = { c.wakeWordSound = it }),
            ConfigItem.Options(WAKE, "Wake sound 2", "Sound played when the second wake word is heard", Icons.Default.MusicNote,
                key = "wake_word_sound_2",
                optionsProvider = {
                    listOf(ConfigOption("none", "None")) +
                        c.availableWakeSounds.map { ConfigOption(it.id, it.name) }
                },
                get = { c.wakeWordSound2 }, set = { c.wakeWordSound2 = it }),
            ConfigItem.Toggle(WAKE, "Continue conversation",
                "Keep listening after a reply always.  When off the assistant will keep listening for a response to a question only", Icons.Default.Forum,
                key = "continue_conversation", get = { c.continueConversation }, set = { c.continueConversation = it }),
        )
    )
}
