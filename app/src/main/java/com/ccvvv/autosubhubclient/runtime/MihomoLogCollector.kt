package com.ccvvv.autosubhubclient.runtime

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.Closeable
import java.net.URLEncoder
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Bounded subscriber for Mihomo's structured /logs WebSocket stream.
 *
 * Mihomo's log stream is process-wide, not intrinsically tied to one worker.
 * Snapshot() therefore prefers entries that explicitly mention the node name;
 * otherwise it returns only the node's time window and marks attribution ambiguous.
 */
internal class MihomoLogCollector(
    private val api: String,
    secret: String
) : Closeable {
    private data class Entry(
        val receivedAtMs: Long,
        val time: String,
        val level: String,
        val message: String,
        val fields: String
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val events = ArrayDeque<Entry>()
    private val opened = CountDownLatch(1)
    @Volatile private var socket: WebSocket? = null
    @Volatile private var connected = false
    @Volatile private var failure: String? = null

    init {
        val wsBase = api.replaceFirst(Regex("^http://"), "ws://")
            .replaceFirst(Regex("^https://"), "wss://")
        val token = URLEncoder.encode(secret, "UTF-8")
        val request = Request.Builder()
            .url("$wsBase/logs?level=warning&format=structured&token=$token")
            .build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                connected = true
                opened.countDown()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                accept(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                failure = t.javaClass.simpleName
                connected = false
                opened.countDown()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                connected = false
            }
        })
    }

    /** Wait briefly for the local controller stream; probing can continue if it is unavailable. */
    fun start(): Boolean = opened.await(2500, TimeUnit.MILLISECONDS) && connected

    private fun accept(raw: String) {
        try {
            val json = JSONObject(raw)
            val entry = Entry(
                receivedAtMs = System.currentTimeMillis(),
                time = json.optString("time"),
                level = json.optString("level", "error"),
                message = scrub(json.optString("message", json.optString("payload"))).take(600),
                fields = scrub(json.optJSONArray("fields")?.toString().orEmpty()).take(600)
            )
            synchronized(events) {
                if (events.size >= MAX_EVENTS) events.removeFirst()
                events.addLast(entry)
            }
        } catch (_: Exception) {
            // Ignore malformed or non-JSON frames; never let logging break node probes.
        }
    }

    fun snapshot(startMs: Long, endMs: Long, nodeName: String): JSONObject {
        val window = synchronized(events) {
            events.filter { it.receivedAtMs in startMs..endMs }
        }
        val correlated = window.filter {
            it.message.contains(nodeName, ignoreCase = true) ||
                it.fields.contains(nodeName, ignoreCase = true)
        }
        val selected = (if (correlated.isNotEmpty()) correlated else window).takeLast(MAX_SNAPSHOT)
        val lines = selected.map { event ->
            JSONObject()
                .put("time", event.time)
                .put("level", event.level)
                .put("message", event.message)
                .put("fields", event.fields)
        }
        return JSONObject()
            .put("status", when {
                window.isNotEmpty() -> "captured"
                connected -> "connected_no_events"
                else -> "stream_disconnected"
            })
            .put("source", "mihomo_controller_websocket")
            .put("scope", when {
                correlated.isNotEmpty() -> "node_name_correlated"
                window.isNotEmpty() -> "time_window_only"
                else -> "no_events"
            })
            .put("attribution", when {
                correlated.isNotEmpty() -> "node_name_seen_in_log"
                window.isNotEmpty() -> "concurrent_workers_may_interleave"
                else -> "no_log_events"
            })
            .put("node_name_hint", nodeName)
            .put("node_name_seen", correlated.isNotEmpty())
            .put("stream_connected", connected)
            .put("stream_failure", failure ?: JSONObject.NULL)
            .put("window_start_epoch_ms", startMs)
            .put("window_end_epoch_ms", endMs)
            .put("window_event_count", window.size)
            .put("returned_event_count", selected.size)
            .put("events", org.json.JSONArray(lines))
    }

    private fun scrub(value: String): String {
        if (value.isEmpty()) return value
        return value
            .replace(
                Regex("(?i)(password|passwd|secret|token|key)\\s*[:=]\\s*(\"[^\"]*\"|'[^']*'|[^\\s,;]+)"),
                "$1=[REDACTED]"
            )
            .replace(Regex("(?i)(https?://)[^/@\\s:]+:[^/@\\s]+@"), "$1[REDACTED]@")
            .replace(Regex("(?i)([?&](?:token|key|password)=)[^&\\s]+"), "$1[REDACTED]")
    }

    override fun close() {
        socket?.close(1000, "probe completed")
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    companion object {
        private const val MAX_EVENTS = 512
        private const val MAX_SNAPSHOT = 40
    }
}
