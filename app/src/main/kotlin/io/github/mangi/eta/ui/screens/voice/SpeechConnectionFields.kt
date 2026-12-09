package io.github.mangi.eta.ui.screens.voice

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.stringResource
import io.github.mangi.eta.R
import io.github.mangi.eta.data.model.AsrProvider
import io.github.mangi.eta.data.model.DoubaoSpeechConfig
import io.github.mangi.eta.data.model.DoubaoTtsVersion
import io.github.mangi.eta.data.model.QwenSpeechConfig
import io.github.mangi.eta.data.model.SpeechCredentialField
import io.github.mangi.eta.data.model.SpeechRegion
import io.github.mangi.eta.data.model.TtsProvider
import io.github.mangi.eta.ui.components.SettingsTextField
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

@Composable
internal fun SpeechConnectionSection(store: SpeechSettingsStore, synthesis: Boolean) {
    if (!synthesis) {
        when (store.settings.asr) {
            AsrProvider.MIMO -> MimoAsrConnectionSection(store)
            AsrProvider.DEEPSEEK -> DeepSeekAsrConnectionSection(store)
            AsrProvider.CUSTOM -> CustomAsrConnectionSection(store)
            AsrProvider.QWEN_REALTIME, AsrProvider.QWEN_FLASH, AsrProvider.QWEN_FILE, AsrProvider.DOUBAO ->
                QwenDoubaoConnectionSection(store, synthesis = false)
        }
        return
    }
    when (store.settings.tts) {
        TtsProvider.NONE -> Unit
        TtsProvider.QWEN, TtsProvider.DOUBAO -> QwenDoubaoConnectionSection(store, synthesis = true)
        TtsProvider.GEMINI -> GeminiConnectionSection(store)
        TtsProvider.MINIMAX -> MiniMaxConnectionSection(store)
        TtsProvider.MIMO -> MimoTtsConnectionSection(store)
        TtsProvider.DEEPSEEK -> DeepSeekTtsConnectionSection(store)
        TtsProvider.CUSTOM -> CustomTtsConnectionSection(store)
    }
}

@Composable
internal fun SpeechApiKeyConnectionSection(
    baseUrl: String,
    apiKey: String,
    onBaseUrl: (String) -> Unit,
    onApiKey: (String) -> Unit,
    note: String,
    options: @Composable () -> Unit = {},
) {
    Column {
        SpeechGroupCard(title = stringResource(R.string.speech_group_connection)) {
            options()
            SpeechFieldColumn {
                SettingsTextField("API Key", apiKey, secret = true, onChange = { onApiKey(it.trim()) })
                SettingsTextField(stringResource(R.string.speech_base_url), baseUrl, onChange = { onBaseUrl(it.trim()) })
            }
        }
        SpeechNote(note)
    }
}

@Composable
private fun QwenDoubaoConnectionSection(store: SpeechSettingsStore, synthesis: Boolean) {
    val settings = store.settings
    val qwen = if (synthesis) settings.tts == TtsProvider.QWEN else settings.asr != AsrProvider.DOUBAO
    val keyField = when {
        qwen && synthesis -> SpeechCredentialField.QWEN_TTS
        qwen -> SpeechCredentialField.QWEN_ASR
        synthesis -> SpeechCredentialField.DOUBAO_TTS
        else -> SpeechCredentialField.DOUBAO_ASR
    }
    val secret = when (keyField) {
        SpeechCredentialField.QWEN_TTS -> store.credentials.qwenTts
        SpeechCredentialField.QWEN_ASR -> store.credentials.qwenAsr
        SpeechCredentialField.DOUBAO_TTS -> store.credentials.doubaoTts
        SpeechCredentialField.DOUBAO_ASR -> store.credentials.doubaoAsr
        else -> error("Not a provider credential")
    }
    var advanced by rememberSaveable(keyField) { mutableStateOf(false) }

    Column {
        SpeechGroupCard(title = stringResource(R.string.speech_group_connection)) {
            if (qwen) {
                val config = if (synthesis) settings.qwenTts else settings.qwenAsr
                val change: (QwenSpeechConfig) -> Unit = {
                    store.edit(if (synthesis) settings.copy(qwenTts = it) else settings.copy(qwenAsr = it))
                }
                val regionItems = listOf(
                    stringResource(R.string.speech_region_beijing),
                    stringResource(R.string.speech_region_singapore),
                )
                GlassDropdownPreference(
                    title = stringResource(R.string.speech_region),
                    items = regionItems,
                    selectedIndex = config.region.ordinal,
                    backdrop = currentGlassOverlayBackdrop(),
                    onSelectedIndexChange = { index ->
                        SpeechRegion.entries.getOrNull(index)?.let { change(config.copy(region = it)) }
                    },
                )
                SpeechFieldColumn {
                    SettingsTextField(
                        label = "API Key",
                        value = secret,
                        secret = true,
                        onChange = { store.credential(keyField, it.trim()) },
                    )
                }
            } else {
                val config = if (synthesis) settings.doubaoTts else settings.doubaoAsr
                val change: (DoubaoSpeechConfig) -> Unit = {
                    store.edit(if (synthesis) settings.copy(doubaoTts = it) else settings.copy(doubaoAsr = it))
                }
                val v3 = synthesis && config.version == DoubaoTtsVersion.V3
                if (synthesis) {
                    val versionItems = listOf(
                        stringResource(R.string.speech_doubao_tts_v2),
                        stringResource(R.string.speech_doubao_tts_v3),
                    )
                    GlassDropdownPreference(
                        title = stringResource(R.string.speech_doubao_version),
                        items = versionItems,
                        selectedIndex = config.version.ordinal,
                        backdrop = currentGlassOverlayBackdrop(),
                        onSelectedIndexChange = { index ->
                            DoubaoTtsVersion.entries.getOrNull(index)?.let { change(config.copy(version = it)) }
                        },
                    )
                }
                SpeechFieldColumn {
                    SettingsTextField(
                        label = stringResource(
                            if (v3 || !config.legacyAuth) R.string.speech_api_key else R.string.speech_access_token,
                        ),
                        value = secret,
                        secret = true,
                        onChange = { store.credential(keyField, it.trim()) },
                    )
                    if (!v3 && config.legacyAuth) {
                        SettingsTextField(
                            label = stringResource(R.string.speech_app_id),
                            value = config.appId,
                            onChange = { change(config.copy(appId = it.trim())) },
                        )
                    }
                }
            }

            val chevronRotation by animateFloatAsState(if (advanced) 180f else 0f)
            BasicComponent(
                title = stringResource(R.string.speech_advanced),
                endActions = {
                    Icon(
                        imageVector = Icons.Rounded.ExpandMore,
                        contentDescription = stringResource(
                            if (advanced) R.string.speech_collapse else R.string.speech_expand,
                        ),
                        tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                        modifier = Modifier.rotate(chevronRotation),
                    )
                },
                onClick = { advanced = !advanced },
            )
            AnimatedVisibility(visible = advanced) {
                Column {
                    if (qwen) {
                        val config = if (synthesis) settings.qwenTts else settings.qwenAsr
                        SpeechFieldColumn {
                            SettingsTextField(
                                label = stringResource(R.string.speech_qwen_base_url_hint),
                                value = config.baseUrl,
                                onChange = { value ->
                                    store.edit(
                                        if (synthesis) settings.copy(qwenTts = config.copy(baseUrl = value.trim()))
                                        else settings.copy(qwenAsr = config.copy(baseUrl = value.trim())),
                                    )
                                },
                            )
                        }
                    } else {
                        val config = if (synthesis) settings.doubaoTts else settings.doubaoAsr
                        val v3 = synthesis && config.version == DoubaoTtsVersion.V3
                        if (v3) {
                            SpeechFieldColumn {
                                SettingsTextField(
                                    label = stringResource(R.string.speech_base_url),
                                    value = config.v3BaseUrl,
                                    onChange = { value ->
                                        store.edit(
                                            if (synthesis) settings.copy(doubaoTts = config.copy(v3BaseUrl = value.trim()))
                                            else settings.copy(doubaoAsr = config.copy(v3BaseUrl = value.trim())),
                                        )
                                    },
                                )
                            }
                        } else {
                            val onLegacyChange: (Boolean) -> Unit = { enabled ->
                                store.edit(
                                    if (synthesis) settings.copy(doubaoTts = config.copy(legacyAuth = enabled))
                                    else settings.copy(doubaoAsr = config.copy(legacyAuth = enabled)),
                                )
                            }
                            SwitchPreference(
                                title = stringResource(R.string.speech_legacy_auth),
                                checked = config.legacyAuth,
                                onCheckedChange = onLegacyChange,
                            )
                            SpeechFieldColumn {
                                SettingsTextField(
                                    label = stringResource(R.string.speech_base_url),
                                    value = config.baseUrl,
                                    onChange = { value ->
                                        store.edit(
                                            if (synthesis) settings.copy(doubaoTts = config.copy(baseUrl = value.trim()))
                                            else settings.copy(doubaoAsr = config.copy(baseUrl = value.trim())),
                                        )
                                    },
                                )
                                SettingsTextField(
                                    label = stringResource(R.string.speech_resource_id_hint),
                                    value = config.resourceId,
                                    onChange = { value ->
                                        store.edit(
                                            if (synthesis) settings.copy(doubaoTts = config.copy(resourceId = value.trim()))
                                            else settings.copy(doubaoAsr = config.copy(resourceId = value.trim())),
                                        )
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
        if (advanced) {
            SpeechNote(
                stringResource(
                    when {
                        qwen -> R.string.speech_qwen_base_url_note
                        synthesis && settings.doubaoTts.version == DoubaoTtsVersion.V3 -> R.string.speech_doubao_tts_v3_note
                        synthesis -> R.string.speech_doubao_tts_note
                        else -> R.string.speech_doubao_asr_note
                    },
                ),
            )
        }
    }
}

@Composable
internal fun CustomAsrConnectionSection(store: SpeechSettingsStore) {
    val config = store.settings.customAsr
    SpeechApiKeyConnectionSection(
        baseUrl = config.baseUrl,
        apiKey = store.credentials.customAsr,
        onBaseUrl = { store.edit(store.settings.copy(customAsr = config.copy(baseUrl = it))) },
        onApiKey = { store.credential(SpeechCredentialField.CUSTOM_ASR, it) },
        note = stringResource(R.string.speech_custom_asr_note),
    ) {
        SpeechFieldColumn {
            SettingsTextField(
                label = stringResource(R.string.speech_model),
                value = config.model,
                onChange = { store.edit(store.settings.copy(customAsr = config.copy(model = it.trim()))) },
            )
            SettingsTextField(
                label = stringResource(R.string.speech_language),
                value = config.language,
                onChange = { store.edit(store.settings.copy(customAsr = config.copy(language = it.trim()))) },
            )
        }
    }
}

@Composable
internal fun CustomTtsConnectionSection(store: SpeechSettingsStore) {
    val config = store.settings.customTts
    SpeechApiKeyConnectionSection(
        baseUrl = config.baseUrl,
        apiKey = store.credentials.customTts,
        onBaseUrl = { store.edit(store.settings.copy(customTts = config.copy(baseUrl = it))) },
        onApiKey = { store.credential(SpeechCredentialField.CUSTOM_TTS, it) },
        note = stringResource(R.string.speech_custom_tts_note),
    ) {
        SpeechFieldColumn {
            SettingsTextField(
                label = stringResource(R.string.speech_model),
                value = config.model,
                onChange = { store.edit(store.settings.copy(customTts = config.copy(model = it.trim()))) },
            )
            SettingsTextField(
                label = stringResource(R.string.speech_format),
                value = config.format,
                onChange = { store.edit(store.settings.copy(customTts = config.copy(format = it.trim()))) },
            )
        }
    }
}
