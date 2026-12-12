package com.ccvvv.autosubhubclient.runtime

import android.content.Context
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.UUID

/**
 * One-node sing-box session. A session owns its process and mixed inbound;
 * callers can run several sessions concurrently, one per active probe worker.
 */
class SingBoxProbeSession(
    context: Context,
    nodeName: String,
    private val listenPort: Int,
    sessionId: String = UUID.randomUUID().toString()
) : AutoCloseable {
    private val manager = SingBoxCoreManager(
        context,
        sessionId = nodeName.take(36) + "-" + sessionId
    )
    private var started = false
    private var converted: SingBoxConfigConverter.Converted? = null

    fun start(proxyMap: Map<*, *>): Proxy {
        check(!started) { "该 sing-box 节点会话已经启动" }
        val result = SingBoxConfigConverter.convert(proxyMap, listenPort)
        manager.start(result.config.toString(), listenPort)
        converted = result
        started = true
        return proxy()
    }

    fun proxy(): Proxy {
        check(started && manager.isRunning()) { "sing-box 节点会话尚未运行" }
        return Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", listenPort))
    }

    fun protocol(): String = converted?.protocol.orEmpty()

    fun isRunning(): Boolean = started && manager.isRunning()

    override fun close() {
        try {
            manager.stop()
        } finally {
            started = false
            converted = null
        }
    }
}
