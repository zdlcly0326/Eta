package io.github.mangi.eta.agent.voice.asr

import io.github.mangi.eta.R
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.model.CustomAsrConfig
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import io.github.mangi.eta.agent.voice.audio.SpeechErrorCode
import io.github.mangi.eta.agent.voice.audio.SpeechFailure
import io.github.mangi.eta.agent.voice.audio.SpeechHttp
import io.github.mangi.eta.agent.voice.audio.speechBaseUrl

internal suspend fun recognizeCustomSpeech(
    config: CustomAsrConfig,
    key: String,
    wav: ByteArray,
): String = customAsrTranscript(SpeechHttp.json(customAsrRequest(config, key, wav)))

internal fun customAsrRequest(config: CustomAsrConfig, key: String, wav: ByteArray): Request {
    if (wav.size > MAX_CUSTOM_ASR_BYTES) {
        throw SpeechFailure(
            SpeechErrorCode.AUDIO,
            AppStrings.get(R.string.voice_i18n_custom_asr_size_limit, "录音超过自定义识别接口的大小限制"),
        )
    }
    val builder = MultipartBody.Builder()
        .setType(MultipartBody.FORM)
        .addFormDataPart(
            "file",
            "speech.wav",
            wav.toRequestBody("audio/wav".toMediaType()),
        )
        .addFormDataPart("model", config.model.trim())
    config.language.trim().takeIf(String::isNotBlank)?.let { builder.addFormDataPart("language", it) }
    return Request.Builder()
        .url(speechBaseUrl(config.baseUrl) + "/audio/transcriptions")
        .header("Authorization", "Bearer ${key.trim()}")
        .post(builder.build())
        .build()
}

internal fun customAsrTranscript(response: JSONObject): String {
    if (!response.isNull("error")) {
        throw SpeechFailure(
            SpeechErrorCode.SERVER,
            AppStrings.get(R.string.voice_i18n_custom_asr_failed, "自定义语音识别失败，请检查服务权限和配置"),
        )
    }
    val text = response.opt("text") as? String
        ?: throw SpeechFailure(
            SpeechErrorCode.PROTOCOL,
            AppStrings.get(R.string.voice_i18n_custom_asr_invalid_result, "自定义语音识别未返回有效结果"),
        )
    return text.trim()
}

private const val MAX_CUSTOM_ASR_BYTES = 25 * 1024 * 1024
