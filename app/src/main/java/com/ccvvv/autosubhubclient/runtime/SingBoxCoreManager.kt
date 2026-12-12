package com.ccvvv.autosubhubclient.runtime

import android.content.Context
import android.net.Network
import android.net.NetworkCapabilities
import android.net.LinkProperties
import android.net.ConnectivityManager
import android.os.Build
import io.nekohasekai.libbox.*
import java.io.File
import java.net.NetworkInterface as JNetworkInterface
import java.util.Locale
import java.util.UUID

/**
 * Minimal in-process libbox runner for isolated per-node probes.
 * It deliberately exposes only a loopback mixed inbound and never creates a VPN/TUN.
 */
class SingBoxCoreManager(context: Context, sessionId: String = UUID.randomUUID().toString()) {
    private val app = context.applicationContext
    private val safeSessionId = sessionId.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)
        .also { require(it.isNotBlank()) { "sing-box session ID 不能为空" } }
    private val baseDir = File(File(app.filesDir, "singbox-probe"), safeSessionId).apply { mkdirs() }
    private val workDir = File(baseDir, "work").apply { mkdirs() }
    private val tempDir = File(baseDir, "tmp").apply { mkdirs() }
    private var commandServer: CommandServer? = null

    @Synchronized
    fun start(configJson: String) {
        check(commandServer == null) { "sing-box 核心已经运行" }
        Libbox.setup(SetupOptions().apply {
            basePath = baseDir.absolutePath
            workingPath = workDir.absolutePath
            tempPath = tempDir.absolutePath
            logMaxLines = 500
            debug = false
            appVersion = "AutoSubHub"
            appMarketingVersion = "sing-box-probe"
        })
        val platform = ProbePlatformInterface(app)
        val handler = object : CommandServerHandler {
            override fun serviceStop() {}
            override fun serviceReload() {}
            override fun getSystemProxyStatus(): SystemProxyStatus = SystemProxyStatus()
            override fun setSystemProxyEnabled(enabled: Boolean) {}
            override fun triggerNativeCrash() { throw UnsupportedOperationException("disabled") }
            override fun writeDebugMessage(message: String?) {}
            override fun connectSSHAgent(): Int = -1
        }
        val server = CommandServer(handler, platform)
        try {
            server.start()
            server.startOrReloadService(configJson, OverrideOptions())
            commandServer = server
        } catch (error: Exception) {
            runCatching { server.closeService() }
            server.close()
            throw IllegalStateException("sing-box 启动/加载配置失败：${error.message}", error)
        }
    }

    @Synchronized
    fun stop() {
        val server = commandServer ?: return
        commandServer = null
        runCatching { server.closeService() }
        server.close()
    }

    @Synchronized
    fun isRunning(): Boolean = commandServer != null
}

/** Android platform bridge for a no-TUN, loopback-only outbound probe. */
private class ProbePlatformInterface(private val context: Context) : PlatformInterface {
    override fun localDNSTransport(): LocalDNSTransport? = null
    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true
    override fun autoDetectInterfaceControl(fd: Int) {}
    override fun openTun(options: TunOptions): Int = error("sing-box probe does not use TUN")
    override fun findConnectionOwner(ipProtocol: Int, sourceAddress: String, sourcePort: Int,
        destinationAddress: String, destinationPort: Int): ConnectionOwner =
        error("connection owner lookup is not used by probe")
    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {}
    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {}
    override fun getInterfaces(): NetworkInterfaceIterator {
        val values = mutableListOf<io.nekohasekai.libbox.NetworkInterface>()
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        for (network: Network in connectivity.allNetworks) {
            val lp: LinkProperties = connectivity.getLinkProperties(network) ?: continue
            val caps: NetworkCapabilities = connectivity.getNetworkCapabilities(network) ?: continue
            val name = lp.interfaceName ?: continue
            val systemInterface = runCatching { JNetworkInterface.getByName(name) }.getOrNull() ?: continue
            val item = io.nekohasekai.libbox.NetworkInterface().apply {
                this.name = name
                index = systemInterface.index
                mtu = runCatching { systemInterface.mtu }.getOrDefault(1500)
                addresses = ProbeStringIterator(systemInterface.interfaceAddresses.map {
                    "${it.address.hostAddress}/${it.networkPrefixLength}"
                })
                dnsServer = ProbeStringIterator(lp.dnsServers.mapNotNull { it.hostAddress })
                gateway = ProbeStringIterator(lp.routes.filter { it.destination.prefixLength == 0 }
                    .mapNotNull { it.gateway?.hostAddress })
                type = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Libbox.InterfaceTypeWIFI
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Libbox.InterfaceTypeCellular
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Libbox.InterfaceTypeEthernet
                    else -> Libbox.InterfaceTypeOther
                }
                metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                flags = 0
            }
            values.add(item)
        }
        return object : NetworkInterfaceIterator {
            private val iterator = values.iterator()
            override fun hasNext(): Boolean = iterator.hasNext()
            override fun next(): io.nekohasekai.libbox.NetworkInterface = iterator.next()
        }
    }
    override fun underNetworkExtension(): Boolean = false
    override fun includeAllNetworks(): Boolean = false
    override fun readWIFIState(): WIFIState? = null
    override fun clearDNSCache() {}
    override fun sendNotification(notification: Notification) {}
    override fun cancelNotification(identifier: String, typeID: Int) {}
    override fun startNeighborMonitor(listener: NeighborUpdateListener) {}
    override fun closeNeighborMonitor(listener: NeighborUpdateListener) {}
    override fun registerMyInterface(name: String) {}
    override fun usePlatformShell(): Boolean = false
    override fun checkPlatformShell() {}
    override fun openShellSession(user: PlatformUser?, command: String?, environ: StringIterator?,
        term: String?, rows: Int, cols: Int): ShellSession = error("shell unavailable in probe")
    override fun lookupUser(username: String?): PlatformUser = error("user lookup unavailable in probe")
    override fun lookupSFTPServer(): String = error("SFTP unavailable in probe")
    override fun readSystemSSHHostKey(): String = error("SSH unavailable in probe")
    override fun tailscaleHostname(): String = "AutoSubHub"
    override fun usePlatformBridge(): Boolean = false
    override fun createBridge(options: BridgeOptions?): BridgeSession = error("bridge unavailable in probe")
}

private class ProbeStringIterator(values: List<String>) : StringIterator {
    private val iterator = values.iterator()
    override fun len(): Int = 0
    override fun hasNext(): Boolean = iterator.hasNext()
    override fun next(): String = iterator.next()
}
