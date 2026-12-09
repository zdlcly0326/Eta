package io.github.mangi.eta.agent.voice.tts

import io.github.mangi.eta.R
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.model.CustomTtsConfig
import io.github.mangi.eta.data.model.DoubaoTtsVersion
import io.github.mangi.eta.data.model.SpeechCredentials
import io.github.mangi.eta.data.model.SpeechSettings
import io.github.mangi.eta.data.model.TtsProvider
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import io.github.mangi.eta.agent.voice.audio.SpeechErrorCode
import io.github.mangi.eta.agent.voice.audio.SpeechFailure
import io.github.mangi.eta.agent.voice.audio.SpeechHttp
import io.github.mangi.eta.agent.voice.audio.SpeechSegmentAudio
import io.github.mangi.eta.agent.voice.audio.SpeechSseDecoder
import io.github.mangi.eta.agent.voice.audio.doubaoHeaders
import io.github.mangi.eta.agent.voice.audio.speechBaseUrl

internal suspend fun synthesizeSpeech(settings: SpeechSettings, credentials: SpeechCredentials,
    text: String, onAudio: (ByteArray) -> Unit) = withTimeout(90_000) {
    when (settings.tts) {
        TtsProvider.GEMINI -> return@withTimeout synthesizeGemini(settings.geminiTts, credentials.geminiTts, text, onAudio)
        TtsProvider.MINIMAX -> return@withTimeout synthesizeMiniMax(settings.minimaxTts, credentials.minimaxTts, text, onAudio)
        TtsProvider.MIMO -> return@withTimeout synthesizeMimo(settings.mimoTts, credentials.mimoTts, text, onAudio)
        TtsProvider.DEEPSEEK -> return@withTimeout synthesizeDeepSeek(settings.deepseekTts, credentials.deepseekTts, text, onAudio)
        TtsProvider.CUSTOM -> return@withTimeout synthesizeCustom(settings.customTts, credentials.customTts, text, onAudio)
        TtsProvider.NONE -> throw SpeechFailure(
            SpeechErrorCode.CONFIGURATION,
            AppStrings.get(R.string.voice_i18n_tts_provider_not_selected, "请先选择语音播报服务"),
        )
        TtsProvider.QWEN, TtsProvider.DOUBAO -> Unit
    }
    val qwen = settings.tts == TtsProvider.QWEN
    if (!qwen && settings.doubaoTts.version == DoubaoTtsVersion.V3) {
        return@withTimeout synthesizeDoubaoV3(settings, credentials, text, onAudio)
    }
    val request = if (qwen) {
        SpeechHttp.jsonRequest(speechBaseUrl(settings.qwenTts.endpoint()) + "/api/v1/services/aigc/multimodal-generation/generation",
            credentials.qwenTts, JSONObject().put("model", "qwen3-tts-flash")
                .put("input", JSONObject().put("text", text).put("voice", settings.qwenVoice).put("language_type", "Auto")))
            .header("X-DashScope-SSE", "enable").build()
    } else {
        Request.Builder().url(speechBaseUrl(settings.doubaoTts.baseUrl) + "/api/v3/tts/unidirectional")
            .doubaoHeaders(settings.doubaoTts, credentials.doubaoTts, "seed-tts-2.0")
            .post(JSONObject().put("req_params", JSONObject().put("text", text).put("speaker", settings.doubaoVoice)
                .put("audio_params", JSONObject().put("format", "pcm").put("sample_rate", 24000)))
                .toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
    }
    SpeechHttp.read(request) { response ->
        val decoder = SpeechAudioStreamDecoder(qwen, onAudio)
        val source = response.body.source()
        while (!source.exhausted() && !decoder.finished) {
            val line = try { source.readUtf8LineStrict(SpeechHttp.MAX_JSON_BYTES) } catch (error: java.io.EOFException) {
                if (source.buffer.size > SpeechHttp.MAX_JSON_BYTES) {
                    throw SpeechFailure(
                        SpeechErrorCode.PROTOCOL,
                        AppStrings.get(R.string.voice_i18n_audio_chunk_too_large, "语音音频块过大"),
                    )
                }
                source.readUtf8()
            }
            decoder.line(line)
        }
        decoder.end()
    }
}

/**
 * 豆包语音合成 3.0：一次性提交文本，服务端以 JSONL 事件流返回音频。
 * 用 X-Api-Key 鉴权，音色 ID 作为路径参数；请求 pcm 输出以复用本机 PCM 播放链路。
 */
private suspend fun synthesizeDoubaoV3(
    settings: SpeechSettings,
    credentials: SpeechCredentials,
    text: String,
    onAudio: (ByteArray) -> Unit,
) {
    val config = settings.doubaoTts
    val voice = settings.doubaoVoiceV3.trim()
    val request = Request.Builder()
        .url(
            speechBaseUrl(config.v3BaseUrl) +
                "/api/v3/text-to-speech/" + URLEncoder.encode(voice, StandardCharsets.UTF_8.name()) + "/streaming",
        )
        .header("X-Api-Key", credentials.doubaoTts.trim())
        .header("X-Request-Id", UUID.randomUUID().toString())
        .post(
            JSONObject()
                .put("text", text)
                .put("model_id", "doubao-seed-tts-3.0")
                .put("language_code", "auto")
                .put("output_format", JSONObject().put("format", "pcm").put("sample_rate", 24000))
                .put("enable_subtitle", false)
                .toString().toRequestBody("application/json; charset=utf-8".toMediaType()),
        )
        .build()
    SpeechHttp.read(request) { response ->
        val source = response.body.source()
        val audio = SpeechSegmentAudio(onAudio)
        var finished = false
        while (!source.exhausted() && !finished) {
            val line = try {
                source.readUtf8LineStrict(SpeechHttp.MAX_JSON_BYTES)
            } catch (error: java.io.EOFException) {
                if (source.buffer.size > SpeechHttp.MAX_JSON_BYTES) {
                    throw SpeechFailure(
                        SpeechErrorCode.PROTOCOL,
                        AppStrings.get(R.string.voice_i18n_audio_chunk_too_large, "语音音频块过大"),
                    )
                }
                source.readUtf8()
            }
            if (line.isBlank()) continue
            val message = JSONObject(line)
            when (message.optString("event")) {
                "audio" -> message.optString("audio").takeIf { it.isNotEmpty() }?.let {
                    audio.write(Base64.getDecoder().decode(it))
                }
                "final" -> finished = message.optBoolean("is_final", true)
                "error" -> throw SpeechFailure(
                    SpeechErrorCode.SERVER,
                    AppStrings.get(R.string.voice_i18n_doubao_tts_stream_failed, "豆包语音合成失败，请检查音色和服务配置"),
                )
            }
        }
        audio.end(finished)
    }
}

/** 自定义 TTS：OpenAI 兼容的 /audio/speech，一次请求返回完整音频文件。 */
private suspend fun synthesizeCustom(config: CustomTtsConfig, key: String, text: String, onAudio: (ByteArray) -> Unit) {
    val body = JSONObject()
        .put("model", config.model.trim())
        .put("input", text)
        .put("voice", config.voice.trim())
        .put("response_format", config.format.trim().ifBlank { "wav" })
    val request = SpeechHttp.jsonRequest(speechBaseUrl(config.baseUrl) + "/audio/speech", key, body).build()
    SpeechHttp.read(request) { response ->
        val source = response.body.source()
        if (response.body.contentLength() > MAX_CUSTOM_TTS_AUDIO_BYTES || source.request(MAX_CUSTOM_TTS_AUDIO_BYTES + 1)) {
            throw SpeechFailure(
                SpeechErrorCode.PROTOCOL,
                AppStrings.get(R.string.voice_i18n_custom_tts_audio_too_large, "自定义语音合成返回的音频过大"),
            )
        }
        val bytes = source.readByteArray()
        if (bytes.isEmpty()) {
            throw SpeechFailure(
                SpeechErrorCode.PROTOCOL,
                AppStrings.get(R.string.voice_i18n_audio_incomplete, "语音音频不完整，请重试"),
            )
        }
        val audio = SpeechSegmentAudio(onAudio)
        audio.write(bytes)
        audio.end(true)
    }
}

private const val MAX_CUSTOM_TTS_AUDIO_BYTES = 24_000L * 2 * 180 + 128 * 1024

/** SSE 事件边界与 HTTP chunk 边界无关；豆包则每行一个 JSON 对象。 */
internal class SpeechAudioStreamDecoder(private val qwen: Boolean, onAudio: (ByteArray) -> Unit) {
    private val sse = SpeechSseDecoder { _, value -> payload(value) }
    private val audio = SpeechSegmentAudio(onAudio)
    var finished = false
        private set

    fun line(line: String) {
        if (finished) return
        if (!qwen) {
            if (line.isNotBlank()) payload(line)
        } else {
            sse.line(line)
        }
    }

    private fun payload(value: String) {
        val message = JSONObject(value)
        val encoded: String
        if (qwen) {
            if (message.optString("code").isNotBlank() || message.optInt("status_code", 200) != 200) {
                throw SpeechFailure(
                    SpeechErrorCode.SERVER,
                    AppStrings.get(R.string.voice_i18n_qwen_tts_failed, "千问语音合成失败，请检查配置"),
                )
            }
            val output = message.getJSONObject("output")
            encoded = output.optJSONObject("audio")?.optString("data").orEmpty()
            finished = output.optString("finish_reason") == "stop"
        } else {
            when (message.getInt("code")) {
                0 -> Unit
                20000000 -> finished = true
                else -> throw SpeechFailure(
                    SpeechErrorCode.SERVER,
                    AppStrings.get(
                        R.string.voice_i18n_doubao_tts_failed_code,
                        "豆包语音合成失败（%1\$d）",
                        message.getInt("code"),
                    ),
                )
            }
            encoded = message.optString("data")
        }
        if (encoded.isNotEmpty()) {
            audio.write(Base64.getDecoder().decode(encoded))
        }
    }

    fun end() {
        if (qwen && !finished) sse.end()
        audio.end(finished)
    }
}
