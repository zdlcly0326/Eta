package io.github.mangi.eta.ui.screens.mcp

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.PersistableBundle
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.mcp.server.EtaMcpServerHost
import io.github.mangi.eta.agent.mcp.server.McpServerHostSettingsRepository
import io.github.mangi.eta.agent.mcp.server.remote.ConnectHow
import io.github.mangi.eta.agent.mcp.server.remote.ConnectVia
import io.github.mangi.eta.agent.mcp.server.remote.ConnectedAi
import io.github.mangi.eta.agent.mcp.server.remote.RemoteConnectStore
import io.github.mangi.eta.agent.mcp.server.remote.RemoteMode
import io.github.mangi.eta.agent.mcp.server.remote.TailscaleNode
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.glass.GlassTextField
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 「让 AI 用 Eta」：远程连接（内嵌 Tailscale / 自建网关）、接一个新的 AI、已接入的 AI、
 * 其他连接方式（USB、Wi-Fi、自建网关、命令行）。界面与流程借鉴 Mika 的同名页。
 */
internal enum class ConnectPage { Home, Remote, Add, Other, Gateway, Cli, AiDetail }

@Composable
internal fun ConnectAiSection(
    page: ConnectPage,
    onPage: (ConnectPage) -> Unit,
    token: String?,
    port: Int,
    lanAddresses: List<String>,
    lanEnabled: Boolean,
    onLanChange: (Boolean) -> Unit,
    onEnsureEnabled: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            RemoteConnectStore.init(context)
            EtaMcpServerHost.initRemote(context)
            // 上次开着远程就自动恢复
            val remote = RemoteConnectStore.state.value
            if (remote.tailscaleOn && remote.mode == RemoteMode.TAILSCALE) {
                McpServerHostSettingsRepository.update(context) { it.copy(enabled = true) }
                EtaMcpServerHost.applySettings(context)
            }
        }
    }
    val remote by RemoteConnectStore.state.collectAsStateWithLifecycle()
    val ts by EtaMcpServerHost.tailscaleState.collectAsStateWithLifecycle()
    var selectedKey by remember { mutableStateOf<String?>(null) }

    val publicBase = when (remote.mode) {
        RemoteMode.TAILSCALE -> (ts as? TailscaleNode.State.Ready)?.url
        RemoteMode.GATEWAY -> remote.gatewayBase.trim().trimEnd('/').takeIf { it.isNotBlank() }
    }
    val remoteMcp = publicBase?.let { "$it/mcp" }
    val localMcp = lanAddresses.firstOrNull()?.let { "http://$it:$port/mcp" } ?: "http://127.0.0.1:$port/mcp"
    val configUrl = remoteMcp ?: localMcp
    val copied = stringResource(R.string.connect_copied)

    fun copy(text: String, sensitive: Boolean = false) {
        val clip = ClipData.newPlainText("Eta MCP", text)
        if (sensitive) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        Toast.makeText(context, copied, Toast.LENGTH_SHORT).show()
    }
    fun openUrl(url: String) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }
    fun issue(how: ConnectHow) {
        scope.launch(Dispatchers.IO) { RemoteConnectStore.issue(context, how) }
    }
    fun jsonConfig(url: String, tok: String): String = JSONObject()
        .put(
            "mcpServers",
            JSONObject().put(
                "eta",
                JSONObject().put("type", "http").put("url", url)
                    .put("headers", JSONObject().put("Authorization", "Bearer $tok")),
            ),
        ).toString(2)
    fun setupMessage(): String {
        val address = remoteMcp?.let { "MCP 地址：$it\n" }.orEmpty()
        return "请把我手机上的 Eta 接成 MCP 服务器，用它操作手机。\n${address}" +
            "请求头 Authorization: Bearer ${token.orEmpty()}\n" +
            "连上后先列出工具确认可用。"
    }

    Column {
        if (page != ConnectPage.Home) {
            ArrowPreference(
                title = stringResource(R.string.connect_back),
                onClick = { onPage(ConnectPage.Home) },
            )
        }
        when (page) {
            ConnectPage.Home -> {
                SmallTitle(stringResource(R.string.connect_title))
                Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
                    when {
                        remote.mode == RemoteMode.TAILSCALE && ts is TailscaleNode.State.Ready -> {
                            val ready = ts as TailscaleNode.State.Ready
                            ArrowPreference(
                                title = stringResource(R.string.connect_remote),
                                summary = stringResource(R.string.connect_ts_ready_sub, ready.user),
                                onClick = { onPage(ConnectPage.Remote) },
                            )
                            BasicComponent(
                                title = stringResource(R.string.connect_ready),
                                summary = "${ready.url}/mcp",
                                onClick = { copy("${ready.url}/mcp") },
                            )
                        }
                        remote.mode == RemoteMode.TAILSCALE && remote.tailscaleOn && ts is TailscaleNode.State.Login -> {
                            val login = ts as TailscaleNode.State.Login
                            BasicComponent(
                                title = stringResource(R.string.connect_ts_login_title),
                                summary = stringResource(R.string.connect_ts_login_sub),
                            )
                            Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                                TextButton(
                                    text = stringResource(R.string.connect_ts_open_login),
                                    onClick = { openUrl(login.url) },
                                    colors = ButtonDefaults.textButtonColorsPrimary(),
                                    modifier = Modifier.weight(1f),
                                )
                                Spacer(Modifier.padding(horizontal = 6.dp))
                                TextButton(
                                    text = stringResource(R.string.connect_cancel),
                                    onClick = { scope.launch(Dispatchers.IO) { EtaMcpServerHost.stopTailscale(context) } },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                        remote.mode == RemoteMode.TAILSCALE && remote.tailscaleOn && ts is TailscaleNode.State.Funnel -> {
                            val funnel = ts as TailscaleNode.State.Funnel
                            BasicComponent(
                                title = stringResource(R.string.connect_ts_funnel_title),
                                summary = stringResource(R.string.connect_ts_funnel_sub, funnel.user),
                            )
                            if (funnel.url.isNotBlank()) {
                                Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                                    TextButton(
                                        text = stringResource(R.string.connect_ts_open_funnel),
                                        onClick = { openUrl(funnel.url) },
                                        colors = ButtonDefaults.textButtonColorsPrimary(),
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                        remote.mode == RemoteMode.TAILSCALE && remote.tailscaleOn && ts is TailscaleNode.State.Failed -> {
                            ArrowPreference(
                                title = stringResource(R.string.connect_ts_failed),
                                summary = stringResource(R.string.connect_ts_failed_sub),
                                onClick = { onPage(ConnectPage.Remote) },
                            )
                        }
                        remote.mode == RemoteMode.TAILSCALE && remote.tailscaleOn -> {
                            BasicComponent(title = stringResource(R.string.connect_ts_starting))
                        }
                        remote.mode == RemoteMode.GATEWAY && publicBase != null -> {
                            ArrowPreference(
                                title = stringResource(R.string.connect_gateway),
                                summary = publicBase,
                                onClick = { onPage(ConnectPage.Gateway) },
                            )
                        }
                        else -> {
                            BasicComponent(
                                title = stringResource(R.string.connect_remote),
                                summary = stringResource(R.string.connect_intro),
                            )
                            Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                                TextButton(
                                    text = stringResource(R.string.connect_login_ts),
                                    onClick = {
                                        onEnsureEnabled()
                                        scope.launch(Dispatchers.IO) { EtaMcpServerHost.startTailscale(context) }
                                    },
                                    colors = ButtonDefaults.textButtonColorsPrimary(),
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
                Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
                    ArrowPreference(
                        title = stringResource(R.string.connect_add),
                        summary = stringResource(R.string.connect_add_sub),
                        onClick = { onPage(ConnectPage.Add) },
                    )
                }
                SmallTitle(stringResource(R.string.connect_ais))
                Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
                    if (remote.clients.isEmpty()) {
                        BasicComponent(title = stringResource(R.string.connect_ais_empty))
                    }
                    remote.clients.forEach { ai ->
                        ArrowPreference(
                            title = aiLabel(ai),
                            summary = viaLabel(ai.via) + (ai.lastAt?.let { " · " + agoText(it) } ?: ""),
                            onClick = { selectedKey = ai.key; onPage(ConnectPage.AiDetail) },
                        )
                    }
                }
                Text(
                    text = stringResource(R.string.connect_ais_foot),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantActions,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                )
                Spacer(Modifier.height(8.dp))
                Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
                    ArrowPreference(
                        title = stringResource(R.string.connect_other),
                        summary = stringResource(R.string.connect_other_sub),
                        onClick = { onPage(ConnectPage.Other) },
                    )
                }
            }

            ConnectPage.Remote -> {
                SmallTitle(stringResource(R.string.connect_remote))
                Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
                    when (val state = ts) {
                        is TailscaleNode.State.Ready -> {
                            BasicComponent(
                                title = stringResource(R.string.connect_ts_ready_title),
                                summary = stringResource(R.string.connect_ts_ready_sub, state.user),
                            )
                            BasicComponent(
                                title = stringResource(R.string.connect_mcp_address),
                                summary = "${state.url}/mcp",
                                onClick = { copy("${state.url}/mcp") },
                            )
                        }
                        is TailscaleNode.State.Login -> BasicComponent(
                            title = stringResource(R.string.connect_ts_login_title),
                            summary = stringResource(R.string.connect_ts_login_sub),
                            onClick = { openUrl(state.url) },
                        )
                        is TailscaleNode.State.Funnel -> BasicComponent(
                            title = stringResource(R.string.connect_ts_funnel_title),
                            summary = stringResource(R.string.connect_ts_funnel_sub, state.user),
                            onClick = { if (state.url.isNotBlank()) openUrl(state.url) },
                        )
                        is TailscaleNode.State.Failed -> BasicComponent(
                            title = stringResource(R.string.connect_ts_failed),
                            summary = state.message,
                        )
                        else -> BasicComponent(title = stringResource(R.string.connect_ts_starting))
                    }
                }
                if (remote.tailscaleOn) {
                    Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
                        BasicComponent(
                            title = stringResource(R.string.connect_ts_logout),
                            summary = stringResource(R.string.connect_ts_logout_sub),
                            onClick = {
                                scope.launch(Dispatchers.IO) { EtaMcpServerHost.logoutTailscale(context) }
                                onPage(ConnectPage.Home)
                            },
                        )
                    }
                }
            }

            ConnectPage.Add -> {
                SmallTitle(stringResource(R.string.connect_add))
                Text(
                    text = stringResource(R.string.connect_add_intro),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantActions,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                )
                // 填地址和令牌
                Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
                    BasicComponent(title = stringResource(R.string.connect_way_header))
                    ValueRow(stringResource(R.string.connect_step_url), configUrl) { copy(configUrl) }
                    ValueRow(stringResource(R.string.connect_step_header_name), "Authorization") { copy("Authorization") }
                    ValueRow(
                        stringResource(R.string.connect_step_header_value),
                        "Bearer " + masked(token),
                    ) {
                        token?.let { copy("Bearer $it", sensitive = true); issue(ConnectHow.HEADER) }
                    }
                    BasicComponent(
                        title = stringResource(R.string.connect_way_config),
                        summary = stringResource(R.string.connect_or_config),
                        onClick = {
                            token?.let { copy(jsonConfig(configUrl, it), sensitive = true); issue(ConnectHow.CONFIG) }
                        },
                    )
                }
                OrText()
                // 只填网址 + 授权码
                Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
                    BasicComponent(title = stringResource(R.string.connect_way_url))
                    if (remoteMcp != null) {
                        ValueRow(stringResource(R.string.connect_step_url), remoteMcp) { copy(remoteMcp) }
                        BasicComponent(
                            title = stringResource(R.string.connect_step_code),
                            summary = remote.code.chunked(3).joinToString(" "),
                            onClick = { scope.launch(Dispatchers.IO) { RemoteConnectStore.newCode(context) } },
                        )
                        Text(
                            text = stringResource(R.string.connect_new_code),
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantActions,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    } else {
                        ArrowPreference(
                            title = stringResource(R.string.connect_need_remote),
                            summary = stringResource(R.string.connect_go_open),
                            onClick = { onPage(ConnectPage.Home) },
                        )
                    }
                }
                OrText()
                // 发一段话
                Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
                    BasicComponent(title = stringResource(R.string.connect_way_text))
                    BasicComponent(
                        title = stringResource(R.string.connect_step_message),
                        summary = stringResource(
                            if (remoteMcp != null) R.string.connect_text_has else R.string.connect_text_only,
                        ),
                        onClick = { copy(setupMessage(), sensitive = true); issue(ConnectHow.MESSAGE) },
                    )
                }
            }

            ConnectPage.Other -> {
                SmallTitle(stringResource(R.string.connect_near))
                Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
                    SwitchPreference(
                        title = stringResource(R.string.connect_usb),
                        summary = stringResource(R.string.connect_usb_sub),
                        checked = true,
                        onCheckedChange = { onEnsureEnabled() },
                    )
                    BasicComponent(
                        title = stringResource(R.string.connect_local_address),
                        summary = "http://127.0.0.1:$port/mcp",
                        onClick = { copy("http://127.0.0.1:$port/mcp") },
                    )
                    SwitchPreference(
                        title = stringResource(R.string.connect_wifi),
                        summary = stringResource(R.string.connect_wifi_sub),
                        checked = lanEnabled,
                        onCheckedChange = onLanChange,
                    )
                    if (lanEnabled) {
                        lanAddresses.forEach { address ->
                            BasicComponent(
                                title = stringResource(R.string.connect_local_address),
                                summary = "http://$address:$port/mcp",
                                onClick = { copy("http://$address:$port/mcp") },
                            )
                        }
                    }
                }
                SmallTitle(stringResource(R.string.connect_far))
                Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
                    ArrowPreference(
                        title = stringResource(R.string.connect_gateway),
                        summary = stringResource(R.string.connect_gateway_sub) +
                            if (remote.mode == RemoteMode.GATEWAY) " · " + stringResource(R.string.connect_in_use) else "",
                        onClick = { onPage(ConnectPage.Gateway) },
                    )
                }
                Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
                    ArrowPreference(
                        title = stringResource(R.string.connect_cli),
                        summary = stringResource(R.string.connect_cli_sub),
                        onClick = { onPage(ConnectPage.Cli) },
                    )
                }
            }

            ConnectPage.Gateway -> {
                SmallTitle(stringResource(R.string.connect_gateway))
                Text(
                    text = stringResource(R.string.connect_gateway_body),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantActions,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                )
                val gatewayState = remember { TextFieldState() }
                LaunchedEffect(remote.gatewayBase) {
                    if (gatewayState.text.toString() != remote.gatewayBase) {
                        gatewayState.setTextAndPlaceCursorAtEnd(remote.gatewayBase)
                    }
                }
                Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
                    Column(Modifier.padding(16.dp)) {
                        GlassTextField(
                            state = gatewayState,
                            lineLimits = TextFieldLineLimits.SingleLine,
                            label = stringResource(R.string.connect_gateway_url),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(12.dp))
                        TextButton(
                            text = stringResource(R.string.connect_gateway_save),
                            onClick = {
                                val base = gatewayState.text.toString().trim().trimEnd('/')
                                onEnsureEnabled()
                                scope.launch(Dispatchers.IO) {
                                    RemoteConnectStore.update(context) {
                                        it.copy(mode = RemoteMode.GATEWAY, gatewayBase = base, tailscaleOn = false)
                                    }
                                    EtaMcpServerHost.stopTailscale(context)
                                    McpServerHostSettingsRepository.update(context) {
                                        it.copy(enabled = true, lanEnabled = true)
                                    }
                                    EtaMcpServerHost.applySettings(context)
                                }
                            },
                            colors = ButtonDefaults.textButtonColorsPrimary(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (remote.mode == RemoteMode.GATEWAY && publicBase != null) {
                        ValueRow(stringResource(R.string.connect_mcp_address), "$publicBase/mcp") {
                            copy("$publicBase/mcp")
                        }
                        BasicComponent(
                            title = stringResource(R.string.connect_way_config),
                            onClick = {
                                token?.let { copy(jsonConfig("$publicBase/mcp", it), sensitive = true); issue(ConnectHow.CONFIG) }
                            },
                        )
                    }
                    BasicComponent(
                        title = stringResource(R.string.connect_gateway_use_ts),
                        onClick = {
                            scope.launch(Dispatchers.IO) {
                                RemoteConnectStore.update(context) { it.copy(mode = RemoteMode.TAILSCALE) }
                            }
                            onPage(ConnectPage.Home)
                        },
                    )
                }
            }

            ConnectPage.Cli -> {
                SmallTitle(stringResource(R.string.connect_cli))
                Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
                    ValueRow(stringResource(R.string.connect_token), masked(token)) {
                        token?.let { copy(it, sensitive = true); issue(ConnectHow.CLI) }
                    }
                    BasicComponent(
                        title = stringResource(R.string.connect_copy_claude),
                        onClick = {
                            token?.let {
                                copy(
                                    "claude mcp add --transport http eta $configUrl --header \"Authorization: Bearer $it\"",
                                    sensitive = true,
                                )
                                issue(ConnectHow.CLI)
                            }
                        },
                    )
                    BasicComponent(
                        title = stringResource(R.string.connect_copy_json),
                        onClick = {
                            token?.let { copy(jsonConfig(configUrl, it), sensitive = true); issue(ConnectHow.CONFIG) }
                        },
                    )
                }
                Text(
                    text = stringResource(R.string.connect_cli_body),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantActions,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                )
            }

            ConnectPage.AiDetail -> {
                val ai = remote.clients.firstOrNull { it.key == selectedKey }
                SmallTitle(ai?.let { aiLabel(it) } ?: stringResource(R.string.connect_ais))
                if (ai != null) {
                    Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
                        BasicComponent(
                            title = stringResource(R.string.connect_ai_via),
                            summary = viaLabel(ai.via),
                        )
                        BasicComponent(
                            title = stringResource(R.string.connect_ai_how),
                            summary = howLabel(ai.how),
                        )
                        ai.host?.let {
                            BasicComponent(title = stringResource(R.string.connect_ai_from), summary = it)
                        }
                        BasicComponent(
                            title = stringResource(R.string.connect_ai_first),
                            summary = DateFormat.getDateTimeInstance().format(Date(ai.firstAt)),
                        )
                        ai.lastAt?.let {
                            BasicComponent(
                                title = stringResource(R.string.connect_ai_last),
                                summary = agoText(it),
                            )
                        }
                    }
                    Card(modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
                        BasicComponent(
                            title = stringResource(R.string.connect_ai_remove, aiLabel(ai)),
                            onClick = {
                                scope.launch(Dispatchers.IO) {
                                    if (ai.key.startsWith("oauth:")) {
                                        EtaMcpServerHost.revokeOauthClient(context, ai.key.removePrefix("oauth:"))
                                    }
                                    RemoteConnectStore.removeClient(context, ai.key)
                                }
                                onPage(ConnectPage.Home)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ValueRow(title: String, value: String, onCopy: () -> Unit) {
    BasicComponent(
        title = title,
        summary = value,
        onClick = onCopy,
    )
}

@Composable
private fun OrText() {
    Text(
        text = stringResource(R.string.connect_or),
        style = MiuixTheme.textStyles.body2,
        color = MiuixTheme.colorScheme.onSurfaceVariantActions,
        modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
    )
}

private fun masked(token: String?): String =
    token?.let { it.take(6) + "…" + it.takeLast(4) } ?: "…"

@Composable
private fun aiLabel(ai: ConnectedAi): String = when {
    ai.name.isBlank() -> stringResource(R.string.connect_unnamed)
    ai.name == "claude-code" -> "Claude Code"
    ai.name == "codex" || ai.name == "codex-mcp-client" -> "Codex"
    ai.name == "cursor" || ai.name == "cursor-vscode" -> "Cursor"
    else -> ai.name
}

@Composable
private fun viaLabel(via: ConnectVia): String = stringResource(
    when (via) {
        ConnectVia.REMOTE -> R.string.connect_tag_remote
        ConnectVia.WIFI -> R.string.connect_via_wifi
        ConnectVia.USB -> R.string.connect_via_usb
    },
)

@Composable
private fun howLabel(how: ConnectHow): String = stringResource(
    when (how) {
        ConnectHow.CODE -> R.string.connect_how_code
        ConnectHow.MESSAGE -> R.string.connect_how_message
        ConnectHow.HEADER -> R.string.connect_how_header
        ConnectHow.CONFIG -> R.string.connect_how_config
        ConnectHow.CLI -> R.string.connect_how_cli
        ConnectHow.SHARED -> R.string.connect_how_shared
    },
)

private fun agoText(at: Long): String {
    val diff = System.currentTimeMillis() - at
    return when {
        diff < 60_000 -> "刚刚"
        diff < 3600_000 -> "${diff / 60_000} 分钟前"
        diff < 24 * 3600_000 -> "${diff / 3600_000} 小时前"
        else -> DateFormat.getDateInstance().format(Date(at))
    }
}
