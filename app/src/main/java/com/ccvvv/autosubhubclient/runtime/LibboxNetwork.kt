package com.ccvvv.autosubhubclient.runtime

import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.CancellationSignal
import android.system.ErrnoException
import dev.efah.nextbox.libbox.ExchangeContext
import dev.efah.nextbox.libbox.InterfaceUpdateListener
import dev.efah.nextbox.libbox.LocalDNSTransport
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/** Tracks the underlying non-VPN network for libbox interface and DNS callbacks. */
internal class LibboxDefaultNetworkMonitor(
    context: android.content.Context,
    private val connectivity: ConnectivityManager,
) {
    private val app = context.applicationContext

    private val listeners = linkedSetOf<InterfaceUpdateListener>()
    // libbox may register the listener while Android is already delivering onAvailable.
    // Serialize native interface updates and the shared last/lost state across both paths.
    private val interfaceUpdateLock = Any()
    @Volatile var defaultNetwork: Network? = null
        private set
    private var registered = false
    private var last: Triple<Network, String, List<String>>? = null
    private var lost = false
    private val handlerThread = android.os.HandlerThread("libbox-network-monitor").apply { start() }
    private val handler = android.os.Handler(handlerThread.looper)
    private val request = NetworkRequest.Builder()
        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
        // Never allow the VPN transport itself (for example tun0) to be
        // selected as libbox's underlying/default network.
        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        .build()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            ProbeDiagnostics.record(app.filesDir, "network_callback_available", org.json.JSONObject().put("network", network.toString()))
            defaultNetwork = network
            LibboxDefaultNetworkMonitorHolder.network = network
            notifyListeners(network)
        }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (network == defaultNetwork) notifyListeners(network)
        }
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
            if (network == defaultNetwork) notifyListeners(network)
        }
        override fun onLost(network: Network) {
            ProbeDiagnostics.record(app.filesDir, "network_callback_lost", org.json.JSONObject().put("network", network.toString()))
            if (network == defaultNetwork) {
                defaultNetwork = null
                LibboxDefaultNetworkMonitorHolder.network = null
                notifyListeners(null)
            }
        }
    }

    @Synchronized fun addListener(listener: InterfaceUpdateListener) {
        ProbeDiagnostics.record(app.filesDir, "network_monitor_add_listener_enter", org.json.JSONObject()
            .put("registered", registered).put("listeners", listeners.size))
        listeners.add(listener)
        if (!registered) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                connectivity.registerBestMatchingNetworkCallback(request, callback, handler)
            } else {
                connectivity.requestNetwork(request, callback, handler)
            }
            registered = true
            ProbeDiagnostics.record(app.filesDir, "network_monitor_callback_registered", org.json.JSONObject())
            // Do not fall back to ConnectivityManager.activeNetwork here: while a VPN is
            // active it can be the VPN network itself (tun0), not the physical underlay.
            // Wait for onAvailable() from the NOT_VPN-constrained request instead.
            LibboxDefaultNetworkMonitorHolder.network = defaultNetwork
        }
        val initialNetwork = defaultNetwork
        if (initialNetwork != null) {
            notifyOne(listener, initialNetwork)
        } else {
            ProbeDiagnostics.record(app.filesDir, "network_monitor_waiting_for_non_vpn_network", org.json.JSONObject())
        }
        ProbeDiagnostics.record(app.filesDir, "network_monitor_add_listener_exit", org.json.JSONObject()
            .put("network_available", initialNetwork != null))
    }

    @Synchronized fun removeListener(listener: InterfaceUpdateListener) {
        listeners.remove(listener)
        if (listeners.isEmpty() && registered) {
            runCatching { connectivity.unregisterNetworkCallback(callback) }
            registered = false
            defaultNetwork = null
            LibboxDefaultNetworkMonitorHolder.network = null
            last = null
            lost = false
            // Keep this monitor's HandlerThread reusable for a later libbox
            // start/stop cycle. The callback is unregistered while idle.
        }
    }

    private fun notifyListeners(network: Network?) {
        val snapshot = synchronized(this) { listeners.toList() }
        snapshot.forEach { notifyOne(it, network) }
    }

    private fun notifyOne(listener: InterfaceUpdateListener, network: Network?) {
        synchronized(interfaceUpdateLock) {
            if (network == null) {
                if (last != null) lost = true
                last = null
                ProbeDiagnostics.record(app.filesDir, "before_native_default_interface_update",
                    org.json.JSONObject().put("network", "none").put("thread", Thread.currentThread().name))
                listener.updateDefaultInterface("", -1, false, false)
                ProbeDiagnostics.record(app.filesDir, "after_native_default_interface_update",
                    org.json.JSONObject().put("network", "none"))
                return
            }
            repeat(10) {
                val properties = connectivity.getLinkProperties(network)
                val name = properties?.interfaceName
                val index = runCatching { NetworkInterface.getByName(name)?.index }.getOrNull()
                if (name != null && index != null) {
                    val caps = connectivity.getNetworkCapabilities(network)
                    val expensive = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false
                    ProbeDiagnostics.record(app.filesDir, "before_native_default_interface_update",
                        org.json.JSONObject().put("network", network.toString())
                            .put("interface", name).put("index", index)
                            .put("thread", Thread.currentThread().name))
                    listener.updateDefaultInterface(name, index, expensive, false)
                    ProbeDiagnostics.record(app.filesDir, "after_native_default_interface_update",
                        org.json.JSONObject().put("network", network.toString())
                            .put("interface", name).put("index", index))
                    val addresses = properties.linkAddresses
                        .filter { !it.address.isLinkLocalAddress }
                        .map { it.address.hostAddress.orEmpty() }.sorted()
                    val now = Triple(network, name, addresses)
                    val previous = last
                    last = now
                    if (previous != null && (previous != now || lost)) lost = false
                    return
                }
                Thread.sleep(100)
            }
        }
    }
}

/** Android DnsResolver adapter used by sing-box's local DNS transport. */
internal object LibboxLocalDnsTransport : LocalDNSTransport {
    private const val DNS_EXCHANGE_TIMEOUT_SECONDS = 15L
    private val executor = Executors.newCachedThreadPool()
    override fun raw(): Boolean = true

    override fun exchange(ctx: ExchangeContext, message: ByteArray) {
        val network = currentNetwork() ?: error("no underlying network available")
        val done = CountDownLatch(1)
        val finished = AtomicBoolean(false)
        var failure: Throwable? = null
        val signal = CancellationSignal()
        ctx.onCancel {
            signal.cancel()
            if (finished.compareAndSet(false, true)) done.countDown()
        }
        DnsResolver.getInstance().rawQuery(network, message, DnsResolver.FLAG_NO_RETRY, executor, signal,
            object : DnsResolver.Callback<ByteArray> {
                override fun onAnswer(answer: ByteArray, rcode: Int) {
                    if (!finished.compareAndSet(false, true)) return
                    if (rcode == 0) ctx.rawSuccess(answer) else ctx.errorCode(rcode)
                    done.countDown()
                }
                override fun onError(error: DnsResolver.DnsException) {
                    if (!finished.compareAndSet(false, true)) return
                    val cause = error.cause
                    if (cause is ErrnoException) ctx.errnoCode(cause.errno) else failure = error
                    done.countDown()
                }
            })
        if (!done.await(DNS_EXCHANGE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            signal.cancel()
            finished.set(true)
            throw TimeoutException("Android raw DNS query timed out after ${DNS_EXCHANGE_TIMEOUT_SECONDS}s")
        }
        failure?.let { throw it }
    }

    override fun lookup(ctx: ExchangeContext, network: String, domain: String) {
        val net = currentNetwork() ?: error("no underlying network available")
        val done = CountDownLatch(1)
        val finished = AtomicBoolean(false)
        var failure: Throwable? = null
        val signal = CancellationSignal()
        ctx.onCancel {
            signal.cancel()
            if (finished.compareAndSet(false, true)) done.countDown()
        }
        val callback = object : DnsResolver.Callback<List<InetAddress>> {
            override fun onAnswer(answer: List<InetAddress>, rcode: Int) {
                if (!finished.compareAndSet(false, true)) return
                if (rcode == 0) ctx.success(answer.mapNotNull { it.hostAddress }.joinToString("\n"))
                else ctx.errorCode(rcode)
                done.countDown()
            }
            override fun onError(error: DnsResolver.DnsException) {
                if (!finished.compareAndSet(false, true)) return
                val cause = error.cause
                if (cause is ErrnoException) ctx.errnoCode(cause.errno) else failure = error
                done.countDown()
            }
        }
        when {
            network.endsWith("4") -> DnsResolver.getInstance().query(net, domain, DnsResolver.TYPE_A, DnsResolver.FLAG_NO_RETRY, executor, signal, callback)
            network.endsWith("6") -> DnsResolver.getInstance().query(net, domain, DnsResolver.TYPE_AAAA, DnsResolver.FLAG_NO_RETRY, executor, signal, callback)
            else -> DnsResolver.getInstance().query(net, domain, DnsResolver.FLAG_NO_RETRY, executor, signal, callback)
        }
        if (!done.await(DNS_EXCHANGE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            signal.cancel()
            finished.set(true)
            throw TimeoutException("Android DNS lookup timed out after ${DNS_EXCHANGE_TIMEOUT_SECONDS}s")
        }
        failure?.let { throw it }
    }

    private fun currentNetwork(): Network? = LibboxDefaultNetworkMonitorHolder.network
}

/** Shared access to the monitor's selected underlying network. */
private object LibboxDefaultNetworkMonitorHolder {
    @Volatile var network: Network? = null
}
