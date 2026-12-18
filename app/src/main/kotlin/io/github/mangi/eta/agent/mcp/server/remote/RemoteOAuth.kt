package io.github.mangi.eta.agent.mcp.server.remote

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import io.github.mangi.eta.agent.mcp.server.McpHttpRequest
import io.github.mangi.eta.agent.mcp.server.McpHttpResponse
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import org.json.JSONArray
import org.json.JSONObject

/**
 * 给填不了请求头的网页版 AI（claude.ai、Manus、豆包工作等）用的 OAuth 授权服务，
 * 跑在手机上：动态登记 + 授权码 + PKCE S256。授权页输「接一个新的 AI」里的 6 位授权码，
 * 对上一次就换新码，连错 5 次锁一分钟。访问令牌 1 小时、刷新令牌 90 天且每次续期都换，
 * 只存摘要。退出 Tailscale / 解除网关时由调用方 revokeAll。
 */
internal class RemoteOAuth(
    context: Context,
    private val issuer: () -> String?,
    private val onApproved: (clientId: String, name: String, host: String?) -> Unit,
) {
    private val appContext: Context = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private var failCount = 0
    private var lockedUntil = 0L

    fun handles(path: String): Boolean =
        path.startsWith("/.well-known/oauth-") || path.startsWith("/oauth/")

    fun handle(request: McpHttpRequest): McpHttpResponse {
        val base = issuer()?.trimEnd('/') ?: return json(503, JSONObject().put("error", "remote_not_ready"))
        return when {
            request.path.startsWith("/.well-known/oauth-protected-resource") -> json(
                200,
                JSONObject()
                    .put("resource", "$base/mcp")
                    .put("authorization_servers", JSONArray(listOf(base)))
                    .put("bearer_methods_supported", JSONArray(listOf("header"))),
            )
            request.path == "/.well-known/oauth-authorization-server" -> json(
                200,
                JSONObject()
                    .put("issuer", base)
                    .put("authorization_endpoint", "$base/oauth/authorize")
                    .put("token_endpoint", "$base/oauth/token")
                    .put("registration_endpoint", "$base/oauth/register")
                    .put("response_types_supported", JSONArray(listOf("code")))
                    .put("grant_types_supported", JSONArray(listOf("authorization_code", "refresh_token")))
                    .put("code_challenge_methods_supported", JSONArray(listOf("S256")))
                    .put("token_endpoint_auth_methods_supported", JSONArray(listOf("none"))),
            )
            request.path == "/oauth/register" && request.method == "POST" -> register(request)
            request.path == "/oauth/authorize" && request.method == "GET" -> authorizePage(request, error = null)
            request.path == "/oauth/authorize" && request.method == "POST" -> authorizeSubmit(request)
            request.path == "/oauth/token" && request.method == "POST" -> token(request)
            else -> json(404, JSONObject().put("error", "not_found"))
        }
    }

    /** MCP 入口校验 Bearer 时问这里：是不是有效的 OAuth 访问令牌。 */
    @Synchronized
    fun validateAccessToken(presented: String): Boolean {
        if (presented.isBlank()) return false
        val hash = RemoteConnectStore.sha256Hex(presented)
        val tokens = readMap(KEY_ACCESS)
        val expiry = tokens.optLongCompat(hash)
        if (expiry <= System.currentTimeMillis()) {
            if (expiry > 0) { tokens.remove(hash); writeMap(KEY_ACCESS, tokens) }
            return false
        }
        return true
    }

    @Synchronized
    fun revokeAll() {
        prefs.edit().remove(KEY_ACCESS).remove(KEY_REFRESH).remove(KEY_CODES).apply()
    }

    @Synchronized
    fun revokeClient(clientId: String) {
        listOf(KEY_ACCESS, KEY_REFRESH).forEach { key ->
            val map = readMap(key)
            val drop = map.keys().asSequence().filter { map.optJSONObject(it)?.optString("client") == clientId }.toList()
            drop.forEach { map.remove(it) }
            writeMap(key, map)
        }
    }

    private fun register(request: McpHttpRequest): McpHttpResponse {
        val body = runCatching { JSONObject(request.body.toString(Charsets.UTF_8)) }.getOrNull()
            ?: return json(400, JSONObject().put("error", "invalid_client_metadata"))
        val redirects = body.optJSONArray("redirect_uris")
        if (redirects == null || redirects.length() == 0) {
            return json(400, JSONObject().put("error", "invalid_redirect_uri"))
        }
        val clientId = "eta-" + randomToken(12)
        synchronized(this) {
            val clients = readMap(KEY_CLIENTS)
            clients.put(
                clientId,
                JSONObject()
                    .put("name", body.optString("client_name").ifBlank { "AI" })
                    .put("redirects", redirects),
            )
            writeMap(KEY_CLIENTS, clients)
        }
        return json(
            201,
            JSONObject()
                .put("client_id", clientId)
                .put("client_name", body.optString("client_name"))
                .put("redirect_uris", redirects)
                .put("grant_types", JSONArray(listOf("authorization_code", "refresh_token")))
                .put("response_types", JSONArray(listOf("code")))
                .put("token_endpoint_auth_method", "none"),
        )
    }

    private fun authorizePage(request: McpHttpRequest, error: String?): McpHttpResponse {
        val q = queryParams(request.target)
        val clientId = q["client_id"].orEmpty()
        val client = synchronized(this) { readMap(KEY_CLIENTS).optJSONObject(clientId) }
        val name = client?.optString("name")?.ifBlank { "AI" } ?: "AI"
        val hidden = listOf("client_id", "redirect_uri", "state", "code_challenge", "code_challenge_method", "response_type", "scope", "resource")
            .joinToString("") { key ->
                val value = q[key] ?: return@joinToString ""
                """<input type="hidden" name="$key" value="${escapeHtml(value)}">"""
            }
        val errorHtml = error?.let { """<p style="color:#c0392b">${escapeHtml(it)}</p>""" }.orEmpty()
        val html = """
            <!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <title>让 AI 用 Eta</title></head>
            <body style="font-family:sans-serif;max-width:420px;margin:48px auto;padding:0 20px">
            <h2>让 ${escapeHtml(name)} 用 Eta</h2>
            <p>打开手机 Eta「让 AI 用 Eta › 接一个新的 AI」，把那里的 6 位授权码填进来。</p>
            $errorHtml
            <form method="post" action="/oauth/authorize">$hidden
            <input name="code" inputmode="numeric" autocomplete="one-time-code" maxlength="6"
              style="font-size:24px;letter-spacing:6px;width:100%;padding:12px;box-sizing:border-box;text-align:center">
            <button type="submit" style="width:100%;padding:14px;margin-top:16px;font-size:17px">授权</button>
            </form></body></html>
        """.trimIndent()
        return McpHttpResponse(200, html, "text/html; charset=utf-8")
    }

    private fun authorizeSubmit(request: McpHttpRequest): McpHttpResponse {
        val form = formParams(request.body.toString(Charsets.UTF_8))
        val clientId = form["client_id"].orEmpty()
        val redirectUri = form["redirect_uri"].orEmpty()
        val challenge = form["code_challenge"].orEmpty()
        val client = synchronized(this) { readMap(KEY_CLIENTS).optJSONObject(clientId) }
            ?: return json(400, JSONObject().put("error", "invalid_client"))
        val redirects = client.optJSONArray("redirects")
        val allowed = redirects != null && (0 until redirects.length()).any { redirects.optString(it) == redirectUri }
        if (!allowed || challenge.isBlank() || form["code_challenge_method"] != "S256") {
            return json(400, JSONObject().put("error", "invalid_request"))
        }
        val now = System.currentTimeMillis()
        synchronized(this) {
            if (lockedUntil > now) {
                return authorizePage(requestWithQuery(form), "连错太多次，等一分钟再试")
            }
            val expected = RemoteConnectStore.state.value.code
            val given = form["code"].orEmpty().filter { it.isDigit() }
            if (!MessageDigest.isEqual(given.toByteArray(), expected.toByteArray())) {
                failCount++
                if (failCount >= 5) { lockedUntil = now + 60_000; failCount = 0 }
                return authorizePage(requestWithQuery(form), "授权码不对")
            }
            failCount = 0
        }
        // 对上一次就换新码
        RemoteConnectStore.newCode(appContext)
        val code = randomToken(32)
        synchronized(this) {
            val codes = readMap(KEY_CODES)
            codes.put(
                RemoteConnectStore.sha256Hex(code),
                JSONObject()
                    .put("client", clientId)
                    .put("redirect", redirectUri)
                    .put("challenge", challenge)
                    .put("expiry", now + 5 * 60_000),
            )
            writeMap(KEY_CODES, codes)
        }
        val host = runCatching { java.net.URI(redirectUri).host }.getOrNull()
        onApproved(clientId, client.optString("name").ifBlank { "AI" }, host)
        val separator = if (redirectUri.contains('?')) "&" else "?"
        val state = form["state"]?.let { "&state=" + URLEncoder.encode(it, "UTF-8") }.orEmpty()
        return McpHttpResponse(
            302, "", null,
            mapOf("Location" to "$redirectUri${separator}code=${URLEncoder.encode(code, "UTF-8")}$state"),
        )
    }

    private fun token(request: McpHttpRequest): McpHttpResponse {
        val form = formParams(request.body.toString(Charsets.UTF_8))
        val now = System.currentTimeMillis()
        return when (form["grant_type"]) {
            "authorization_code" -> {
                val codeHash = RemoteConnectStore.sha256Hex(form["code"].orEmpty())
                val entry = synchronized(this) {
                    val codes = readMap(KEY_CODES)
                    val found = codes.optJSONObject(codeHash)
                    if (found != null) { codes.remove(codeHash); writeMap(KEY_CODES, codes) }
                    found
                } ?: return json(400, JSONObject().put("error", "invalid_grant"))
                if (entry.optLong("expiry") <= now || entry.optString("redirect") != form["redirect_uri"].orEmpty()) {
                    return json(400, JSONObject().put("error", "invalid_grant"))
                }
                val verifier = form["code_verifier"].orEmpty()
                val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
                val computed = Base64.encodeToString(digest, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
                if (!MessageDigest.isEqual(computed.toByteArray(), entry.optString("challenge").toByteArray())) {
                    return json(400, JSONObject().put("error", "invalid_grant"))
                }
                issueTokens(entry.optString("client"), now)
            }
            "refresh_token" -> {
                val hash = RemoteConnectStore.sha256Hex(form["refresh_token"].orEmpty())
                val entry = synchronized(this) {
                    val map = readMap(KEY_REFRESH)
                    val found = map.optJSONObject(hash)
                    if (found != null) { map.remove(hash); writeMap(KEY_REFRESH, map) }
                    found
                } ?: return json(400, JSONObject().put("error", "invalid_grant"))
                if (entry.optLong("expiry") <= now) return json(400, JSONObject().put("error", "invalid_grant"))
                issueTokens(entry.optString("client"), now)
            }
            else -> json(400, JSONObject().put("error", "unsupported_grant_type"))
        }
    }

    private fun issueTokens(clientId: String, now: Long): McpHttpResponse {
        val access = randomToken(32)
        val refresh = randomToken(32)
        synchronized(this) {
            val accessMap = readMap(KEY_ACCESS)
            accessMap.put(
                RemoteConnectStore.sha256Hex(access),
                JSONObject().put("client", clientId).put("expiry", now + 3600_000),
            )
            writeMap(KEY_ACCESS, accessMap)
            val refreshMap = readMap(KEY_REFRESH)
            refreshMap.put(
                RemoteConnectStore.sha256Hex(refresh),
                JSONObject().put("client", clientId).put("expiry", now + 90L * 24 * 3600_000),
            )
            writeMap(KEY_REFRESH, refreshMap)
        }
        return json(
            200,
            JSONObject()
                .put("access_token", access)
                .put("token_type", "Bearer")
                .put("expires_in", 3600)
                .put("refresh_token", refresh),
        )
    }

    // validateAccessToken 读的是 expiry 数字或对象，两种都认
    private fun JSONObject.optLongCompat(key: String): Long =
        optJSONObject(key)?.optLong("expiry") ?: optLong(key, 0)

    private fun readMap(key: String): JSONObject =
        runCatching { JSONObject(prefs.getString(key, "{}")) }.getOrDefault(JSONObject())

    private fun writeMap(key: String, value: JSONObject) {
        prefs.edit().putString(key, value.toString()).apply()
    }

    private fun json(status: Int, body: JSONObject): McpHttpResponse =
        McpHttpResponse(status, body.toString(), "application/json")

    private fun randomToken(bytes: Int): String {
        val raw = ByteArray(bytes).also(SecureRandom()::nextBytes)
        return Base64.encodeToString(raw, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }

    private fun queryParams(target: String): Map<String, String> =
        formParams(target.substringAfter('?', ""))

    private fun formParams(raw: String): Map<String, String> =
        raw.split('&').filter { it.contains('=') }.associate {
            val (k, v) = it.split('=', limit = 2)
            URLDecoder.decode(k, "UTF-8") to URLDecoder.decode(v, "UTF-8")
        }

    private fun requestWithQuery(form: Map<String, String>): McpHttpRequest {
        val query = form.entries.joinToString("&") {
            URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8")
        }
        return McpHttpRequest("GET", "/oauth/authorize?$query", emptyMap(), ByteArray(0), java.net.InetAddress.getByName("127.0.0.1"))
    }

    private fun escapeHtml(value: String): String = value
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&#39;")

    companion object {
        private const val PREFS = "eta_remote_oauth"
        private const val KEY_CLIENTS = "clients"
        private const val KEY_CODES = "codes"
        private const val KEY_ACCESS = "access"
        private const val KEY_REFRESH = "refresh"
    }
}
