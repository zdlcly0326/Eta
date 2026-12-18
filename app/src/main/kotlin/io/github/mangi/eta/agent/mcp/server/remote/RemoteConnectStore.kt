package io.github.mangi.eta.agent.mcp.server.remote

import android.content.Context
import android.content.SharedPreferences
import java.security.MessageDigest
import java.security.SecureRandom
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** 远程连接方式：内嵌 Tailscale（默认）或自建网关。 */
internal enum class RemoteMode { TAILSCALE, GATEWAY }

/** 已接入的 AI 经哪条路进来。 */
internal enum class ConnectVia { REMOTE, WIFI, USB }

/** 已接入的 AI 怎么接进来的。 */
internal enum class ConnectHow { CODE, MESSAGE, HEADER, CONFIG, CLI, SHARED }

internal data class ConnectedAi(
    val key: String,
    val name: String,
    val via: ConnectVia,
    val how: ConnectHow,
    val host: String?,
    val firstAt: Long,
    val lastAt: Long?,
)

/**
 * 「让 AI 用 Eta」的远程与接入状态：连接方式、Tailscale 开关、自建网关地址、
 * OAuth 授权码与已接入 AI 列表。令牌本体仍在 McpServerHostSettingsRepository。
 */
internal object RemoteConnectStore {
    private const val PREFS = "eta_remote_connect"
    private const val KEY_MODE = "mode"
    private const val KEY_TS_ON = "tailscale_on"
    private const val KEY_GATEWAY = "gateway_base"
    private const val KEY_CODE = "oauth_code"
    private const val KEY_CLIENTS = "clients"
    private const val KEY_PENDING_SOURCES = "pending_sources"

    data class State(
        val mode: RemoteMode = RemoteMode.TAILSCALE,
        val tailscaleOn: Boolean = false,
        val gatewayBase: String = "",
        val code: String = "",
        val clients: List<ConnectedAi> = emptyList(),
    )

    private val mutable = MutableStateFlow(State())
    val state: StateFlow<State> = mutable.asStateFlow()
    @Volatile private var preferences: SharedPreferences? = null

    fun init(context: Context) {
        if (preferences != null) return
        synchronized(this) {
            if (preferences != null) return
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            preferences = prefs
            mutable.value = State(
                mode = runCatching { RemoteMode.valueOf(prefs.getString(KEY_MODE, "") ?: "") }.getOrDefault(RemoteMode.TAILSCALE),
                tailscaleOn = prefs.getBoolean(KEY_TS_ON, false),
                gatewayBase = prefs.getString(KEY_GATEWAY, "").orEmpty(),
                code = prefs.getString(KEY_CODE, "").orEmpty().ifBlank { newCode() },
                clients = readClients(prefs),
            )
            persistLocked()
        }
    }

    private fun prefs(context: Context): SharedPreferences {
        init(context)
        return requireNotNull(preferences)
    }

    @Synchronized
    fun update(context: Context, transform: (State) -> State): State {
        prefs(context)
        mutable.value = transform(mutable.value)
        persistLocked()
        return mutable.value
    }

    fun newCode(context: Context): String = update(context) { it.copy(code = newCode()) }.code

    /** 复制带令牌的东西出去时记下来源，下一个新接入的 AI 就归到这种接法。 */
    @Synchronized
    fun issue(context: Context, how: ConnectHow) {
        val p = prefs(context)
        val pending = readPending(p) + how.name
        p.edit().putString(KEY_PENDING_SOURCES, JSONArray(pending.takeLast(20)).toString()).apply()
    }

    /** 有 AI 连进来时登记/刷新；[oauthKey] 非空表示经授权码接入。 */
    @Synchronized
    fun recordClient(
        context: Context,
        name: String,
        via: ConnectVia,
        oauthKey: String? = null,
        host: String? = null,
    ) {
        val p = prefs(context)
        val now = System.currentTimeMillis()
        val normalized = name.trim().lowercase().ifBlank { "" }
        val key = oauthKey ?: "token:$normalized"
        val existing = mutable.value.clients.firstOrNull { it.key == key }
        val how = when {
            oauthKey != null -> ConnectHow.CODE
            existing != null -> existing.how
            via == ConnectVia.USB -> ConnectHow.SHARED
            else -> popPending(p) ?: ConnectHow.SHARED
        }
        val entry = ConnectedAi(
            key = key,
            name = if (oauthKey != null) name else normalized,
            via = via,
            how = how,
            host = host ?: existing?.host,
            firstAt = existing?.firstAt ?: now,
            lastAt = now,
        )
        mutable.value = mutable.value.copy(
            clients = (listOf(entry) + mutable.value.clients.filter { it.key != key }).take(50),
        )
        persistLocked()
    }

    @Synchronized
    fun removeClient(context: Context, key: String) {
        prefs(context)
        mutable.value = mutable.value.copy(clients = mutable.value.clients.filter { it.key != key })
        persistLocked()
    }

    @Synchronized
    fun clearOauthClients(context: Context) {
        prefs(context)
        mutable.value = mutable.value.copy(clients = mutable.value.clients.filter { !it.key.startsWith("oauth:") })
        persistLocked()
    }

    private fun popPending(p: SharedPreferences): ConnectHow? {
        val pending = readPending(p)
        if (pending.isEmpty()) return null
        p.edit().putString(KEY_PENDING_SOURCES, JSONArray(pending.drop(1)).toString()).apply()
        return runCatching { ConnectHow.valueOf(pending.first()) }.getOrNull()
    }

    private fun readPending(p: SharedPreferences): List<String> = runCatching {
        val array = JSONArray(p.getString(KEY_PENDING_SOURCES, "[]"))
        List(array.length()) { array.optString(it) }.filter { it.isNotBlank() }
    }.getOrDefault(emptyList())

    private fun readClients(p: SharedPreferences): List<ConnectedAi> = runCatching {
        val array = JSONArray(p.getString(KEY_CLIENTS, "[]"))
        List(array.length()) { i ->
            val o = array.getJSONObject(i)
            ConnectedAi(
                key = o.optString("key"),
                name = o.optString("name"),
                via = runCatching { ConnectVia.valueOf(o.optString("via")) }.getOrDefault(ConnectVia.REMOTE),
                how = runCatching { ConnectHow.valueOf(o.optString("how")) }.getOrDefault(ConnectHow.SHARED),
                host = o.optString("host").takeIf { it.isNotBlank() },
                firstAt = o.optLong("firstAt"),
                lastAt = o.optLong("lastAt").takeIf { it > 0 },
            )
        }.filter { it.key.isNotBlank() }
    }.getOrDefault(emptyList())

    private fun persistLocked() {
        val p = preferences ?: return
        val s = mutable.value
        val clients = JSONArray()
        s.clients.forEach { c ->
            clients.put(
                JSONObject()
                    .put("key", c.key).put("name", c.name).put("via", c.via.name).put("how", c.how.name)
                    .put("host", c.host ?: "").put("firstAt", c.firstAt).put("lastAt", c.lastAt ?: 0),
            )
        }
        p.edit()
            .putString(KEY_MODE, s.mode.name)
            .putBoolean(KEY_TS_ON, s.tailscaleOn)
            .putString(KEY_GATEWAY, s.gatewayBase)
            .putString(KEY_CODE, s.code)
            .putString(KEY_CLIENTS, clients.toString())
            .apply()
    }

    private fun newCode(): String =
        (100000 + SecureRandom().nextInt(900000)).toString()

    fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
