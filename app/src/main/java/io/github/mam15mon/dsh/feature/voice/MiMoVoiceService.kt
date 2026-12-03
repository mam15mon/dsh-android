package io.github.mam15mon.dsh.feature.voice

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal object MiMoVoiceService {
    internal const val ENDPOINT = "https://api.xiaomimimo.com/v1/chat/completions"
    internal const val MODEL = "mimo-v2.5-asr"
    internal const val MAX_BASE64_BYTES = 10 * 1024 * 1024
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS).writeTimeout(30, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).build()

    suspend fun transcribe(
        key: String,
        language: String = "auto",
        stopping: () -> Boolean,
        onEvent: (VoiceEvent) -> Unit,
        onPartial: (String) -> Unit,
    ): String {
        val pcm = ByteArrayOutputStream()
        CloudVoiceService.capture(stopping, onEvent) { samples, count ->
            val buffer = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (index in 0 until count) buffer.putShort(samples[index])
            pcm.write(buffer.array())
        }
        if (pcm.size() == 0) return ""
        onEvent(VoiceEvent.Transcribe)
        val base64 = Base64.getEncoder().encodeToString(encodeWav(pcm.toByteArray()))
        if (base64.toByteArray(Charsets.UTF_8).size > MAX_BASE64_BYTES) throw CloudVoiceException(VoiceError.Audio)
        val request = Request.Builder().url(ENDPOINT)
            .header("Authorization", "Bearer $key")
            .header("Content-Type", "application/json")
            .post(buildRequestJson(base64, language).toRequestBody("application/json".toMediaType()))
            .build()
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, error: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(CloudVoiceException(VoiceError.Network))
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use {
                            if (!it.isSuccessful) throw CloudVoiceException(when (it.code) {
                                400, 401, 403, 404 -> VoiceError.CloudConfig
                                429 -> VoiceError.Busy
                                else -> VoiceError.CloudService
                            })
                            val source = it.body?.source() ?: throw CloudVoiceException(VoiceError.CloudService)
                            val text = StringBuilder()
                            while (continuation.isActive) {
                                val line = source.readUtf8Line() ?: break
                                if (line.startsWith("data:") && line.substringAfter(':').trim() == "[DONE]") break
                                val delta = parseSseDelta(line) ?: continue
                                text.append(delta)
                                val partial = text.toString()
                                runBlocking { withContext(Dispatchers.Main.immediate) {
                                    if (continuation.isActive) onPartial(partial)
                                } }
                            }
                            if (continuation.isActive) continuation.resume(text.toString())
                        }
                    } catch (error: IOException) {
                        if (continuation.isActive) continuation.resumeWithException(
                            if (error is CloudVoiceException) error else CloudVoiceException(VoiceError.Network)
                        )
                    } catch (error: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(error)
                    }
                }
            })
        }
    }

    internal fun encodeWav(pcm: ByteArray, sampleRate: Int = CloudVoiceService.SAMPLE_RATE): ByteArray =
        ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII)); putInt(36 + pcm.size)
            put("WAVEfmt ".toByteArray(Charsets.US_ASCII)); putInt(16); putShort(1); putShort(1)
            putInt(sampleRate); putInt(sampleRate * 2); putShort(2); putShort(16)
            put("data".toByteArray(Charsets.US_ASCII)); putInt(pcm.size); put(pcm)
        }.array()

    internal fun buildRequestJson(base64Wav: String, language: String, stream: Boolean = true): String = buildJsonObject {
        put("model", MODEL)
        put("messages", buildJsonArray {
            add(buildJsonObject {
                put("role", "user")
                put("content", buildJsonArray {
                    add(buildJsonObject {
                        put("type", "input_audio")
                        put("input_audio", buildJsonObject { put("data", "data:audio/wav;base64,$base64Wav") })
                    })
                })
            })
        })
        put("asr_options", buildJsonObject { put("language", language) })
        put("stream", stream)
    }.toString()

    internal fun parseSseDelta(line: String): String? = runCatching {
        if (!line.startsWith("data:")) return null
        val data = line.substringAfter(':').trim()
        if (data == "[DONE]") return null
        val root = Json.parseToJsonElement(data) as? JsonObject ?: return null
        val choice = (root["choices"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return null
        val content = ((choice["delta"] as? JsonObject)?.get("content")
            ?: (choice["message"] as? JsonObject)?.get("content")) as? JsonPrimitive ?: return null
        content.takeIf { it.isString }?.content
    }.getOrNull()
}
