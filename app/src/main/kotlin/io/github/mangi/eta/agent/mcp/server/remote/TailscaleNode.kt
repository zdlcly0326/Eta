package io.github.mangi.eta.agent.mcp.server.remote

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.File
import java.io.Writer
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * 内嵌 Tailscale 远程连接：以子进程运行随包的 tsnet 程序（companions/tailscale 编出的
 * libetats.so），用用户自己的 Tailscale 账号经 Funnel 拿到公网 HTTPS 地址，把请求转发到
 * Eta 本地 MCP 入口。不占安卓 VPN 通道，可与梯子同开。
 * 实现思路借鉴 Mika（Apache-2.0，github.com/wangzan101/Mika）的同名功能。
 */
internal class TailscaleNode(
    private val context: Context,
    private val secret: String,
) {
    sealed interface State {
        data object Off : State
        data object Starting : State
        data class Login(val url: String) : State
        data class Funnel(val url: String, val user: String) : State
        data class Ready(val url: String, val user: String) : State
        data class Failed(val message: String) : State
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutable = MutableStateFlow<State>(State.Off)
    val state: StateFlow<State> = mutable.asStateFlow()

    private var job: Job? = null
    private var upstreamPort: Int = -1
    private var process: Process? = null
    private var stdin: Writer? = null
    @Volatile private var networkJson: String = "{}"
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val stateDir: File get() = File(context.noBackupFilesDir, "tailscale")

    @Synchronized
    fun start(upstreamPort: Int) {
        networkJson = currentNetworkJson()
        registerNetworkCallback()
        if (job?.isActive == true && this.upstreamPort == upstreamPort) return
        if (job?.isActive == true) stop()
        this.upstreamPort = upstreamPort
        mutable.value = State.Starting
        job = scope.launch {
            var backoff = 2_000L
            while (true) {
                val started = System.currentTimeMillis()
                val code = try {
                    runOnce(upstreamPort)
                } catch (e: Exception) {
                    AndroidAgentLogger.warn("tailscale node failed: ${e.javaClass.simpleName}")
                    mutable.value = State.Failed(e.message ?: e.javaClass.simpleName)
                    -1
                }
                if (code == null) return@launch
                if (mutable.value !is State.Failed) mutable.value = State.Failed("exit $code")
                if (System.currentTimeMillis() - started > 60_000) backoff = 2_000L
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(60_000)
            }
        }
    }

    private fun runOnce(upstreamPort: Int): Int? {
        stateDir.mkdirs()
        val binary = File(context.applicationInfo.nativeLibraryDir, BINARY)
        check(binary.exists()) { "libetats.so missing" }
        val p = synchronized(this) {
            if (job == null) return null
            ProcessBuilder(binary.absolutePath).apply {
                environment().putAll(
                    mapOf(
                        "ETA_TS_DIR" to stateDir.absolutePath,
                        "ETA_TS_UPSTREAM" to "127.0.0.1:$upstreamPort",
                        "ETA_TS_SECRET" to secret,
                        "ETA_TS_HOSTNAME" to "eta",
                        "HOME" to stateDir.absolutePath,
                    ),
                )
                redirectError(ProcessBuilder.Redirect.to(File(stateDir.parentFile, "tailscale.log")))
            }.start().also { proc ->
                process = proc
                stdin = proc.outputStream.bufferedWriter()
                send("{\"net\":$networkJson}")
            }
        }
        var loggedOut = false
        try {
            p.inputStream.bufferedReader().forEachLine { line ->
                val e = runCatching { JSONObject(line) }.getOrNull() ?: return@forEachLine
                mutable.value = when (e.optString("state")) {
                    "login" -> State.Login(e.optString("url"))
                    "funnel" -> State.Funnel(e.optString("url"), e.optString("user"))
                    "ready" -> State.Ready(e.optString("url").removeSuffix("/"), e.optString("user"))
                    "loggedOut" -> { loggedOut = true; State.Off }
                    else -> State.Failed(e.optString("message"))
                }
            }
        } catch (e: Exception) {
            AndroidAgentLogger.warn("tailscale node read failed: ${e.javaClass.simpleName}")
        }
        val code = runCatching { p.waitFor() }.getOrDefault(-1)
        synchronized(this) {
            val stopped = job == null || process !== p
            if (process === p) { process = null; stdin = null }
            return if (stopped || loggedOut) null else code
        }
    }

    fun stop() {
        val p = synchronized(this) {
            job?.cancel(); job = null
            unregisterNetworkCallback()
            process.also { process = null; stdin = null }
        }
        p?.let(::kill)
        mutable.value = State.Off
    }

    /** 退出 Tailscale：让子进程注销这台设备，再删本机登录状态。阻塞调用，须在 IO 线程。 */
    fun logout() {
        val p = synchronized(this) {
            val current = process
            if (current != null) { job?.cancel(); job = null; send("{\"logout\":true}") }
            current
        }
        if (p != null && !p.waitFor(20, TimeUnit.SECONDS)) kill(p)
        stop()
        stateDir.deleteRecursively()
    }

    private fun send(line: String) {
        val out = stdin ?: return
        runCatching { out.write(line); out.write("\n"); out.flush() }
            .onFailure { runCatching { out.close() } }
    }

    private fun kill(p: Process) {
        runCatching { p.outputStream.close() }
        if (!p.waitFor(3, TimeUnit.SECONDS)) p.destroyForcibly()
    }

    // 安卓 11 起子进程读不了网卡与 DNS，由 App 从默认网络读出交给它，换网时再交一次。
    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) = report(describe(lp))
            override fun onLost(network: Network) = report(describe(null))
        }
        runCatching { connectivity.registerDefaultNetworkCallback(callback); networkCallback = callback }
    }

    private fun unregisterNetworkCallback() {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        networkCallback?.let { runCatching { connectivity?.unregisterNetworkCallback(it) } }
        networkCallback = null
    }

    @Synchronized
    private fun report(json: String) {
        if (json == networkJson) return
        networkJson = json
        send("{\"net\":$json}")
    }

    private fun currentNetworkJson(): String {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        return describe(connectivity?.activeNetwork?.let { connectivity.getLinkProperties(it) })
    }

    companion object {
        const val BINARY = "libetats.so"
        const val HEADER_SECRET = "x-eta-tailscale"
        const val HEADER_CALLER = "x-eta-caller"

        fun describe(lp: LinkProperties?): String {
            val name = lp?.interfaceName
            val addrs = lp?.linkAddresses.orEmpty().mapNotNull { a ->
                a.address.hostAddress?.substringBefore('%')?.let { "$it/${a.prefixLength}" }
            }
            val ifaces = JSONArray()
            if (name != null) {
                ifaces.put(JSONObject().put("name", name).put("addrs", JSONArray(addrs)))
            }
            return JSONObject()
                .put("ifaces", ifaces)
                .put("default", name.orEmpty())
                .put("dns", JSONArray(lp?.dnsServers.orEmpty().mapNotNull { it.hostAddress }))
                .toString()
        }
    }
}
