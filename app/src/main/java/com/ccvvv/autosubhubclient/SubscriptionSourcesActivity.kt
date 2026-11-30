package com.ccvvv.autosubhubclient

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.ccvvv.autosubhubclient.backend.BackendConfig
import com.ccvvv.autosubhubclient.backend.GitHubSourceRegistryTransport
import com.ccvvv.autosubhubclient.backend.SubscriptionSource
import com.ccvvv.autosubhubclient.backend.SubscriptionSourceRegistry
import com.ccvvv.autosubhubclient.backend.SubscriptionSourceRegistryCodec
import com.ccvvv.autosubhubclient.backend.SubscriptionSourceSnapshot
import com.ccvvv.autosubhubclient.backend.SshSourceRegistryWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class SubscriptionSourcesActivity : Activity() {
    private val io: ExecutorService = Executors.newSingleThreadExecutor()
    private lateinit var content: LinearLayout
    private lateinit var status: TextView
    private lateinit var refreshButton: Button
    private lateinit var addButton: Button
    private var snapshot: SubscriptionSourceSnapshot? = null
    private var busy = false

    private val config: BackendConfig
        get() {
            val prefs = getSharedPreferences("client_settings", MODE_PRIVATE)
            return BackendConfig(
                repositoryUrl = prefs.getString(
                    "backend_url",
                    "https://github.com/ccvvv/AutoSubHub"
                ) ?: "https://github.com/ccvvv/AutoSubHub"
            ).also { it.validate() }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (18 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        root.addView(TextView(this).apply {
            text = "订阅源管理"
            textSize = 24f
        })
        root.addView(TextView(this).apply {
            text = "管理 AutoSubHub 正式采集订阅源。添加和删除会直接提交到 GitHub 的 subscription-sources 分支。"
            textSize = 14f
            setPadding(0, pad / 2, 0, pad / 2)
        })
        root.addView(TextView(this).apply {
            text = "公开仓库安全提醒：此分支及其中的 URL 对所有人可见。这里只能添加公开订阅地址；禁止添加个人/付费订阅、密码、Token 或带访问凭据的 URL。保存前会再次确认。"
            textSize = 13f
            setPadding(pad / 2, pad / 2, pad / 2, pad / 2)
            setBackgroundColor(0xFFFFF1D6.toInt())
        })
        status = TextView(this).apply {
            textSize = 13f
            text = "尚未读取订阅源配置"
            setPadding(0, pad / 2, 0, pad / 2)
        }
        root.addView(status)
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        refreshButton = Button(this).apply {
            text = "刷新"
            setOnClickListener { refresh() }
        }
        addButton = Button(this).apply {
            text = "添加订阅源"
            setOnClickListener { showAddDialog() }
        }
        actions.addView(refreshButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        actions.addView(addButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(actions)

        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            addView(content)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        root.addView(scroll)
        setContentView(root)
        refresh()
    }

    private fun setBusy(value: Boolean, message: String) {
        busy = value
        status.text = message
        refreshButton.isEnabled = !value
        addButton.isEnabled = !value
    }

    private fun refresh() {
        if (busy) return
        setBusy(true, "正在读取远端订阅源配置…")
        io.execute {
            try {
                val latest = GitHubSourceRegistryTransport(config).read()
                snapshot = latest
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        setBusy(false, "读取成功：${latest.registry.sources.size} 个订阅源 · SHA256 ${latest.sha256.take(12)}")
                        renderSources(latest.registry)
                    }
                }
            } catch (error: Exception) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        setBusy(false, "读取失败：${error.message ?: error.javaClass.simpleName}。未修改远端数据。")
                    }
                }
            }
        }
    }

    private fun renderSources(registry: SubscriptionSourceRegistry) {
        content.removeAllViews()
        if (registry.sources.isEmpty()) {
            content.addView(TextView(this).apply { text = "暂无正式订阅源"; textSize = 15f })
            return
        }
        registry.sources.forEach { source ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(12, 12, 12, 12)
                setBackgroundColor(0xFFF2F4F7.toInt())
            }
            card.addView(TextView(this).apply {
                text = "${source.name}  ·  ${if (source.enabled) "启用" else "停用"}"
                textSize = 16f
            })
            card.addView(TextView(this).apply {
                text = source.url
                textSize = 12f
                setTextIsSelectable(true)
                setPadding(0, 6, 0, 6)
            })
            card.addView(Button(this).apply {
                text = "删除"
                setOnClickListener { confirmDelete(source) }
            })
            val params = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 10 }
            content.addView(card, params)
        }
    }

    private fun showAddDialog() {
        if (busy) return
        val pad = (16 * resources.displayMetrics.density).toInt()
        val fields = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val name = EditText(this).apply {
            hint = "订阅源名称"
            setSingleLine(true)
        }
        val url = EditText(this).apply {
            hint = "https://example.com/subscription.yaml"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
        }
        fields.addView(name)
        fields.addView(url)
        AlertDialog.Builder(this)
            .setTitle("添加正式订阅源")
            .setMessage("仅添加公开、无需个人凭据的 HTTPS 订阅地址。")
            .setView(fields)
            .setNegativeButton("取消", null)
            .setPositiveButton("下一步") { _, _ ->
                val current = snapshot
                if (current == null) {
                    toast("请先刷新并成功读取远端配置")
                    return@setPositiveButton
                }
                val sourceName = name.text.toString().trim()
                val sourceUrl = url.text.toString().trim()
                val newSource = SubscriptionSource(
                    id = SubscriptionSourceRegistryCodec.nextId(current.registry.sources, current.registry.nextId),
                    name = sourceName,
                    url = sourceUrl
                )
                try {
                    SubscriptionSourceRegistryCodec.validateSource(newSource)
                    require(current.registry.sources.none { it.url == newSource.url }) {
                        "这个订阅地址已经存在"
                    }
                } catch (error: Exception) {
                    toast(error.message ?: "订阅源信息无效")
                    return@setPositiveButton
                }
                AlertDialog.Builder(this)
                    .setTitle("确认公开添加")
                    .setMessage("以下订阅源 URL 将写入公开 GitHub 仓库，任何人都能看到：\n\n${newSource.name}\n${newSource.url}\n\n确认它不包含个人订阅凭据、密码或 Token？")
                    .setNegativeButton("返回修改", null)
                    .setPositiveButton("确认并提交") { _, _ ->
                        saveRegistry(current, current.registry.sources + newSource)
                    }
                    .show()
            }
            .show()
    }

    private fun confirmDelete(source: SubscriptionSource) {
        val current = snapshot ?: return
        AlertDialog.Builder(this)
            .setTitle("删除订阅源？")
            .setMessage("将从正式订阅源配置中删除：${source.name}\n\n这不会删除已经采集的节点、测速回执或历史数据。")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                saveRegistry(current, current.registry.sources.filterNot { it.id == source.id })
            }
            .show()
    }

    private fun saveRegistry(
        base: SubscriptionSourceSnapshot,
        updatedSources: List<SubscriptionSource>
    ) {
        if (busy) return
        val timestamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())
        val bytes = try {
            SubscriptionSourceRegistryCodec.serialize(
                SubscriptionSourceRegistry(updatedSources, timestamp)
            )
        } catch (error: Exception) {
            toast(error.message ?: "订阅源配置无效")
            return
        }
        setBusy(true, "正在通过 SSH 保存并核验远端配置…")
        io.execute {
            try {
                val result = SshSourceRegistryWriter(config, filesDir)
                    .write(base.sha256, bytes)
                val verified = GitHubSourceRegistryTransport(config).read()
                require(verified.sha256.equals(result.registrySha256, true)) {
                    "写入后重新读取的 SHA256 不一致；远端状态需要人工复核"
                }
                snapshot = verified
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        setBusy(false, "保存成功并已远端核验：${result.sourceCount} 个订阅源 · 提交 ${result.commitSha.take(12)}")
                        renderSources(verified.registry)
                        toast("订阅源已同步到 GitHub")
                    }
                }
            } catch (error: Exception) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        setBusy(false, "保存未获确认：${error.message ?: error.javaClass.simpleName}。没有在本地假定成功，请刷新核对。")
                    }
                }
            }
        }
    }

    private fun toast(message: String) =
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    override fun onDestroy() {
        io.shutdownNow()
        super.onDestroy()
    }
}
