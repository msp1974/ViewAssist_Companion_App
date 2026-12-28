package com.msp1974.vacompanion.wakeword

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import com.msp1974.vacompanion.utils.CustomFileDownloader.Companion.CUSTOM_DIR
import com.msp1974.vacompanion.utils.CustomFileDownloader.Companion.WAKEWORDS_DIR
import com.msp1974.vacompanion.wakeword.microwakeword.providers.MicroWakeWordAssetProvider
import com.msp1974.vacompanion.wakeword.microwakeword.providers.MicroWakeWordCustomProvider
import com.msp1974.vacompanion.wakeword.models.Micro
import com.msp1974.vacompanion.wakeword.models.WakeWord
import com.msp1974.vacompanion.wakeword.models.WakeWordWithId
import com.msp1974.vacompanion.wakeword.openwakeword.providers.OpenWakeWordAssetProvider
import com.msp1974.vacompanion.wakeword.openwakeword.providers.OpenWakeWordCustomProvider
import com.msp1974.vacompanion.wakeword.pryon.PryonWakeWordEngine
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.ByteBuffer
import kotlin.io.path.Path

typealias AvailableWakeWordsType = MutableMap<String, List<WakeWordWithId>>
interface AvailableWakeWordProvider{
    suspend fun get(): AvailableWakeWordsType
}

class AvailableWakeWords(
    val context: Context,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO
): AvailableWakeWordProvider {

    override suspend fun get(): AvailableWakeWordsType = withContext(dispatcher) {
        val availableWakeWords: AvailableWakeWordsType =
            mutableMapOf()

        for (wakeWordType in WakeWordEngineModel.entries) {
            val targetDir = Path(
                context.filesDir.absolutePath,
                CUSTOM_DIR,
                WAKEWORDS_DIR,
                wakeWordType.toString().lowercase()
            )

            when (wakeWordType) {
                WakeWordEngineModel.MICROWAKEWORD -> {
                    val assets = MicroWakeWordAssetProvider(context.assets).get()
                    val custom = MicroWakeWordCustomProvider(context, targetDir).get()
                    availableWakeWords[wakeWordType.toString()] = assets + custom
                }

                WakeWordEngineModel.OPENWAKEWORD -> {
                    val assets = OpenWakeWordAssetProvider(
                        context.assets,
                        extension = OpenWakeWordAssetProvider.ONNX_EXT
                    ).get()
                    val custom = OpenWakeWordCustomProvider(context, targetDir).get()
                    availableWakeWords[wakeWordType.toString()] = assets + custom
                }

                WakeWordEngineModel.OPENWAKEWORD_RT -> {
                    val assets = OpenWakeWordAssetProvider(
                        context.assets,
                        extension = OpenWakeWordAssetProvider.TFLITE_EXT
                    ).get()
                    val custom = OpenWakeWordCustomProvider(
                        context,
                        targetDir,
                        extension = OpenWakeWordAssetProvider.TFLITE_EXT
                    ).get()
                    availableWakeWords[wakeWordType.toString()] = assets + custom
                }

                WakeWordEngineModel.PRYON -> {
                    availableWakeWords[wakeWordType.toString()] = getPryonWakeWords()
                }
            }
        }
        return@withContext availableWakeWords
    }

    private fun getPryonWakeWords(): List<WakeWordWithId> = runCatching {
        LocalSocket(LocalSocket.SOCKET_STREAM).use { sock ->
            sock.connect(LocalSocketAddress(PryonWakeWordEngine.SOCKET_PATH, LocalSocketAddress.Namespace.FILESYSTEM))
            val helloLine = BufferedReader(InputStreamReader(sock.inputStream, Charsets.UTF_8)).readLine() ?: return emptyList()
            val obj = Json.parseToJsonElement(helloLine).jsonObject
            if (obj["available"]?.jsonPrimitive?.booleanOrNull != true) return emptyList()
            val models = obj["models"]?.jsonArray ?: return emptyList()
            models.mapNotNull { el ->
                val m = el.jsonObject
                val modelName = m["model"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val wakeWords = m["wake_words"]?.jsonArray?.mapNotNull { it.jsonPrimitive.content } ?: listOf(modelName)
                val primaryWord = wakeWords.firstOrNull() ?: modelName
                WakeWordWithId(
                    id = modelName.lowercase(),
                    wakeWord = WakeWord(
                        type = "pryon",
                        wake_word = primaryWord.lowercase().replaceFirstChar { it.uppercase() },
                        model = modelName,
                        micro = Micro(probability_cutoff = 0.5f, sliding_window_size = 1),
                        author = "Amazon"
                    ),
                    load = { ByteBuffer.allocate(0) }
                )
            }
        }
    }.getOrElse { emptyList() }
}