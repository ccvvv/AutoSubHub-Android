package com.ccvvv.autosubhubclient.runtime

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Process
import android.system.OsConstants
import dev.efah.nextbox.libbox.AutoRedirectHandler
import dev.efah.nextbox.libbox.AutoRedirectSession
import dev.efah.nextbox.libbox.BridgeOptions
import dev.efah.nextbox.libbox.BridgeSession
import dev.efah.nextbox.libbox.ConnectionOwner
import dev.efah.nextbox.libbox.InterfaceUpdateListener
import dev.efah.nextbox.libbox.Libbox
import dev.efah.nextbox.libbox.LocalDNSTransport
import dev.efah.nextbox.libbox.NeighborUpdateListener
import dev.efah.nextbox.libbox.NetworkInterface as BoxInterface
import dev.efah.nextbox.libbox.NetworkInterfaceIterator
import dev.efah.nextbox.libbox.Notification
import dev.efah.nextbox.libbox.PlatformInterface
import dev.efah.nextbox.libbox.PlatformUser
import dev.efah.nextbox.libbox.ShellSession
import dev.efah.nextbox.libbox.StringIterator
import dev.efah.nextbox.libbox.TunOptions
import dev.efah.nextbox.libbox.WIFIState
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.InterfaceAddress
import java.net.NetworkInterface as JavaNetworkInterface

private class LibboxStringIterator(private val values: List<String>) : StringIterator {
    private var index = 0
    override fun len(): Int = values.size
    override fun hasNext(): Boolean = index < values.size
    override fun next(): String = values[index++]
}

/**
 * Android platform bridge for NextBox libbox.
 * Stage 1 supports ordinary mixed-inbound probing without starting VPN.
 * openTun deliberately fails until the dedicated VPNService/TUN stage is implemented.
 */
internal class LibboxPlatform(context: Context) : PlatformInterface {
    private val app = context.applicationContext
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
        ?: error("ConnectivityManager unavailable")
    // One monitor per PlatformInterface instance. Keep its HandlerThread alive
    // across service stop/start cycles; the NetworkCallback itself is registered
    // only while libbox has listeners.
    private val defaultNetworkMonitor by lazy {
        LibboxDefaultNetworkMonitor(app, connectivity)
    }

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true
    override fun usePlatformAutoRedirect(): Boolean = false
    override fun createAutoRedirect(options: ByteArray?, handler: AutoRedirectHandler?): AutoRedirectSession =
        throw UnsupportedOperationException("auto redirect is not used")
    override fun autoDetectInterfaceControl(fd: Int) {
        ProbeDiagnostics.record(app.filesDir, "platform_auto_detect_interface_control", org.json.JSONObject().put("fd", fd))
    }
    override fun openTun(options: TunOptions): Int {
        ProbeDiagnostics.record(app.filesDir, "platform_open_tun_unexpected", org.json.JSONObject())
        throw IllegalStateException("TUN is not available in mixed-inbound probe mode; VPNService integration is a separate stage")
    }

    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int,
    ): ConnectionOwner = ConnectionOwner().also { it.userId = -1 }

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        ProbeDiagnostics.record(app.filesDir, "platform_start_default_monitor_enter", org.json.JSONObject())
        defaultNetworkMonitor.addListener(listener)
        ProbeDiagnostics.record(app.filesDir, "platform_start_default_monitor_exit", org.json.JSONObject()
            .put("network_available", defaultNetworkMonitor.defaultNetwork != null))
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        ProbeDiagnostics.record(app.filesDir, "platform_close_default_monitor_enter", org.json.JSONObject())
        defaultNetworkMonitor.removeListener(listener)
        ProbeDiagnostics.record(app.filesDir, "platform_close_default_monitor_exit", org.json.JSONObject())
    }

    @Suppress("DEPRECATION")
    override fun getInterfaces(): NetworkInterfaceIterator {
        ProbeDiagnostics.record(app.filesDir, "platform_get_interfaces_enter", org.json.JSONObject())
        val javaInterfaces = JavaNetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        val result = mutableListOf<BoxInterface>()
        for (network in connectivity.allNetworks) {
            val properties = connectivity.getLinkProperties(network) ?: continue
            val capabilities = connectivity.getNetworkCapabilities(network) ?: continue
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            val javaInterface = javaInterfaces.find { it.name == properties.interfaceName } ?: continue
            val item = BoxInterface()
            item.name = properties.interfaceName
            item.index = javaInterface.index
            runCatching { item.mtu = javaInterface.mtu }
            item.dnsServer = LibboxStringIterator(properties.dnsServers.mapNotNull { it.hostAddress })
            item.gateway = LibboxStringIterator(
                properties.routes.filter { it.destination.prefixLength == 0 }
                    .mapNotNull { it.gateway }.filterNot { it.isAnyLocalAddress }
                    .mapNotNull { it.hostAddress }
            )
            item.type = when {
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Libbox.InterfaceTypeWIFI
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Libbox.InterfaceTypeCellular
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Libbox.InterfaceTypeEthernet
                else -> Libbox.InterfaceTypeOther
            }
            item.addresses = LibboxStringIterator(javaInterface.interfaceAddresses.map { it.toPrefix() })
            var flags = 0
            if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                flags = OsConstants.IFF_UP or OsConstants.IFF_RUNNING
            }
            if (javaInterface.isLoopback) flags = flags or OsConstants.IFF_LOOPBACK
            if (javaInterface.isPointToPoint) flags = flags or OsConstants.IFF_POINTOPOINT
            if (javaInterface.supportsMulticast()) flags = flags or OsConstants.IFF_MULTICAST
            item.flags = flags
            item.metered = !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            result += item
        }
        ProbeDiagnostics.record(app.filesDir, "platform_get_interfaces_exit", org.json.JSONObject()
            .put("java_interfaces", javaInterfaces.size)
            .put("android_networks", connectivity.allNetworks.size)
            .put("returned_interfaces", result.size))
        val iterator = result.iterator()
        return object : NetworkInterfaceIterator {
            override fun hasNext(): Boolean = iterator.hasNext()
            override fun next(): BoxInterface = iterator.next()
        }
    }

    override fun underNetworkExtension(): Boolean = false
    override fun underAppStore(): Boolean = false
    override fun includeAllNetworks(): Boolean = false
    override fun clearDNSCache() {}
    override fun readWIFIState(): WIFIState? = null
    override fun localDNSTransport(): LocalDNSTransport {
        ProbeDiagnostics.record(app.filesDir, "platform_local_dns_transport_requested", org.json.JSONObject())
        return LibboxLocalDnsTransport
    }
    override fun sendNotification(notification: Notification) {}
    override fun cancelNotification(identifier: String, typeID: Int) {}
    override fun startNeighborMonitor(listener: NeighborUpdateListener?) {}
    override fun closeNeighborMonitor(listener: NeighborUpdateListener?) {}
    override fun registerMyInterface(name: String?) {}
    override fun usePlatformShell(): Boolean = false
    override fun checkPlatformShell() = error("platform shell is not supported")
    override fun openShellSession(user: PlatformUser?, command: String?, environ: StringIterator?, term: String?, rows: Int, cols: Int): ShellSession =
        error("platform shell is not supported")
    override fun lookupUser(username: String?): PlatformUser = error("platform users are not supported")
    override fun lookupSFTPServer(): String = error("SFTP server is not supported")
    override fun readSystemSSHHostKey(): String = error("system SSH host key is not supported")
    override fun tailscaleHostname(): String = "${Build.MANUFACTURER} ${Build.MODEL}"
    override fun usePlatformBridge(): Boolean = false
    override fun createBridge(options: BridgeOptions?): BridgeSession = error("platform bridge is not supported")

    private fun InterfaceAddress.toPrefix(): String = if (address is Inet6Address) {
        "${address.hostAddress}/$networkPrefixLength"
    } else {
        "${address.hostAddress}/$networkPrefixLength"
    }
}
