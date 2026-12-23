package com.ccvvv.autosubhubclient.runtime

import android.content.Context
import android.util.Log
import dev.efah.nextbox.libbox.CommandClient
import dev.efah.nextbox.libbox.CommandClientHandler
import dev.efah.nextbox.libbox.CommandClientOptions
import dev.efah.nextbox.libbox.CommandServer
import dev.efah.nextbox.libbox.CommandServerHandler
import dev.efah.nextbox.libbox.ConnectionEvents
import dev.efah.nextbox.libbox.Libbox
import dev.efah.nextbox.libbox.LogIterator
import dev.efah.nextbox.libbox.OutboundGroupItemIterator
import dev.efah.nextbox.libbox.OutboundGroupIterator
import dev.efah.nextbox.libbox.OverrideOptions
import dev.efah.nextbox.libbox.NetworkQualityTestHandler
import dev.efah.nextbox.libbox.NetworkQualityTestProgress
import dev.efah.nextbox.libbox.NetworkQualityResult
import dev.efah.nextbox.libbox.NetworkQualityTestSession
import dev.efah.nextbox.libbox.PlatformInterface
import dev.efah.nextbox.libbox.SetupOptions
import com.ccvvv.autosubhubclient.BuildConfig
import dev.efah.nextbox.libbox.StatusMessage
import dev.efah.nextbox.libbox.SystemProxyStatus
import java.io.File

/**
 * Owns one libbox command server for a complete probe batch.
 *
 * libbox setup is process-global: initialize it once, then load one batch
 * configuration containing isolated worker selectors and mixed inbounds.
 * The Android platform adapter is injected so VPN/TUN support can be added
 * later without changing probe orchestration.
 */
internal class LibboxCoreManager(
    context: Context,
    private val platform: PlatformInterface = LibboxPlatform(context),
) {
    private val app = context.applicationContext
    private var server: CommandServer? = null
    // One persistent command connection per worker selector. A worker owns its
    // client for the whole batch, avoiding per-node JNI/Go wrapper churn.
    private val workerClients = LinkedHashMap<String, CommandClient>()

    @Synchronized
    fun start(configJson: String) {
        check(!shutdownDeferred) { "上次 libbox worker 未能退出；为避免 native use-after-free，请重启应用后再测速" }
        check(server == null) { "libbox 核心已经运行" }
        ProbeDiagnostics.record(app.filesDir, "libbox_manager_start_enter", org.json.JSONObject()
            .put("config_chars", configJson.length)
            .put("config_bytes", configJson.toByteArray(Charsets.UTF_8).size))
        ProbeDiagnostics.record(app.filesDir, "before_libbox_setup", org.json.JSONObject())
        setupOnce(app)
        ProbeDiagnostics.record(app.filesDir, "after_libbox_setup", org.json.JSONObject())

        ProbeDiagnostics.record(app.filesDir, "before_new_command_server", org.json.JSONObject())
        val commandServer = Libbox.newCommandServer(ProbeCommandServerHandler(app.filesDir), platform)
        ProbeDiagnostics.record(app.filesDir, "after_new_command_server", org.json.JSONObject())

        try {
            ProbeDiagnostics.record(app.filesDir, "before_command_server_start", org.json.JSONObject())
            commandServer.start()
            ProbeDiagnostics.record(app.filesDir, "after_command_server_start", org.json.JSONObject())

            ProbeDiagnostics.record(app.filesDir, "before_start_or_reload_service", org.json.JSONObject())
            commandServer.startOrReloadService(configJson, OverrideOptions())
            ProbeDiagnostics.record(app.filesDir, "after_start_or_reload_service", org.json.JSONObject())
            server = commandServer
            ProbeDiagnostics.record(app.filesDir, "libbox_manager_start_complete", org.json.JSONObject())
        } catch (error: Exception) {
            ProbeDiagnostics.record(app.filesDir, "libbox_manager_start_exception", org.json.JSONObject()
                .put("type", error.javaClass.name)
                .put("message", error.message.orEmpty().take(1000)))
            runCatching { commandServer.closeService() }
            runCatching { commandServer.close() }
            throw IllegalStateException("libbox 批次核心启动失败：${error.message}", error)
        }
    }

    /**
     * Establish one long-lived command connection for each isolated worker
     * selector. Called once after the service starts and before probe workers.
     */
    @Synchronized
    fun prepareWorkerClients(selectors: List<String>) {
        check(server != null) { "libbox 核心尚未启动" }
        check(workerClients.isEmpty()) { "libbox worker clients 已初始化" }
        var connecting: CommandClient? = null
        try {
            selectors.distinct().forEach { selector ->
                val client = Libbox.newCommandClient(QuietCommandClientHandler(), CommandClientOptions())
                connecting = client
                client.connect()
                workerClients[selector] = client
                connecting = null
            }
            ProbeDiagnostics.record(app.filesDir, "libbox_worker_clients_ready", org.json.JSONObject()
                .put("count", workerClients.size)
                .put("selectors", org.json.JSONArray(workerClients.keys)))
        } catch (failure: Exception) {
            connecting?.let { runCatching { it.disconnect() } }
            workerClients.values.forEach { client -> runCatching { client.disconnect() } }
            workerClients.clear()
            throw IllegalStateException("libbox worker command client 初始化失败：${failure.message}", failure)
        }
    }

    /**
     * Each selector is owned by exactly one probe worker. Do not put a
     * manager-wide monitor around this native call: independent workers must
     * be able to switch their own selectors concurrently.
     */
    fun selectOutbound(group: String, outbound: String) {
        val client = synchronized(this) {
            check(server != null) { "libbox 核心尚未启动" }
            workerClients[group] ?: error("找不到 selector 对应的持久 CommandClient：$group")
        }
        client.selectOutbound(group, outbound)
    }

    /**
     * Starts sing-box's native RFC-style network-quality test through one
     * selected outbound. This is an opt-in experiment; it does not alter the
     * existing node acceptance pipeline or start another VPN/TUN service.
     */
    fun startNetworkQualityTest(
        workerSelector: String,
        outboundTag: String,
        configUrl: String,
        serial: Boolean = true,
        maxRuntimeSeconds: Int = 30,
        http3: Boolean = false,
        handler: NetworkQualityTestHandler,
    ): NetworkQualityTestSession {
        require(configUrl.isNotBlank()) { "Network Quality config URL 不能为空" }
        require(maxRuntimeSeconds in 1..300) { "Network Quality 测试时长必须为 1..300 秒" }
        val client = synchronized(this) {
            check(server != null) { "libbox 核心尚未启动" }
            workerClients[workerSelector] ?: error("找不到 selector 对应的持久 CommandClient：$workerSelector")
        }
        return client.startNetworkQualityTest(
            configUrl, outboundTag, serial, maxRuntimeSeconds.toInt(), http3, handler
        )
    }

    @Synchronized
    fun stop() {
        val clients = workerClients.values.toList()
        workerClients.clear()
        clients.forEach { client -> runCatching { client.disconnect() } }
        val current = server ?: return
        server = null
        runCatching { current.closeService() }
        runCatching { current.close() }
    }

    @Synchronized
    fun isRunning(): Boolean = server != null

    private class ProbeCommandServerHandler(private val diagnosticsDir: File) : CommandServerHandler {
        override fun serviceStop() {}
        override fun serviceReload() {}
        override fun getSystemProxyStatus(): SystemProxyStatus = SystemProxyStatus()
        override fun setSystemProxyEnabled(enabled: Boolean) {}
        override fun triggerNativeCrash() {}
        override fun writeDebugMessage(message: String?) {
            val value = message.orEmpty()
            Log.d("libbox", value)
            // Preserve native startup diagnostics even when libbox aborts before
            // startOrReloadService returns and the Java exception handler cannot run.
            ProbeDiagnostics.record(
                diagnosticsDir,
                "libbox_debug_message",
                org.json.JSONObject().put("message", value.take(1500))
            )
        }
        override fun connectSSHAgent(): Int = -1
    }

    private class QuietCommandClientHandler : CommandClientHandler {
        override fun connected() {}
        override fun disconnected(message: String?) {}
        override fun setDefaultLogLevel(level: Int) {}
        override fun clearLogs() {}
        override fun writeLogs(messageList: LogIterator?) {}
        override fun writeStatus(message: StatusMessage) {}
        override fun writeGroups(message: OutboundGroupIterator?) {}
        override fun writeOutbounds(message: OutboundGroupItemIterator?) {}
        override fun initializeClashMode(modeList: dev.efah.nextbox.libbox.StringIterator?, currentMode: String?) {}
        override fun updateClashMode(newMode: String?) {}
        override fun writeConnectionEvents(events: ConnectionEvents?) {}
    }

    companion object {
        @Volatile private var initialized = false
        @Volatile private var shutdownDeferred = false

        @Synchronized
        fun markShutdownDeferred() {
            shutdownDeferred = true
        }

        @Synchronized
        private fun setupOnce(context: Context) {
            if (initialized) return
            ProbeDiagnostics.record(context.filesDir, "libbox_setup_once_enter", org.json.JSONObject()
                .put("already_initialized", initialized))
            val work = File(context.filesDir, "libbox-work").apply { mkdirs() }
            ProbeDiagnostics.record(context.filesDir, "before_libbox_setup_native", org.json.JSONObject()
                .put("base_path_ready", context.filesDir.exists())
                .put("work_path_ready", work.exists())
                .put("cache_path_ready", context.cacheDir.exists()))
            Libbox.setup(SetupOptions().also {
                it.basePath = context.filesDir.path
                it.workingPath = work.path
                it.tempPath = context.cacheDir.path
                it.fixAndroidStack = BuildConfig.DEBUG
                it.logMaxLines = 1000
                it.debug = false
                it.crashReportSource = "AutoSubHub"
                it.appVersion = BuildConfig.VERSION_CODE.toString()
                it.appMarketingVersion = BuildConfig.VERSION_NAME
            })
            ProbeDiagnostics.record(context.filesDir, "after_libbox_setup_native", org.json.JSONObject())
            runCatching { Libbox.setLocale("zh-CN") }
            initialized = true
            ProbeDiagnostics.record(context.filesDir, "libbox_setup_once_complete", org.json.JSONObject())
        }
    }
}
