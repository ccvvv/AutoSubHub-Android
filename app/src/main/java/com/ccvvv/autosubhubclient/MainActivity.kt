package com.ccvvv.autosubhubclient

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.widget.ScrollView
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.text.InputType
import java.io.File
import org.json.JSONObject
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import com.ccvvv.autosubhubclient.storage.LocalArtifactCleaner
import com.ccvvv.autosubhubclient.storage.TaskStore
import com.ccvvv.autosubhubclient.backend.BackendConfig
import com.ccvvv.autosubhubclient.backend.GitHubReadOnlyTransport
import com.ccvvv.autosubhubclient.backend.SshDeployKeyManager
import com.ccvvv.autosubhubclient.backend.SshReceiptUploader
import com.ccvvv.autosubhubclient.runtime.MihomoCoreManager
import com.ccvvv.autosubhubclient.runtime.PhoneProbeEngine
import com.ccvvv.autosubhubclient.runtime.ProbeRuntimeInitializer
import com.ccvvv.autosubhubclient.runtime.SingBoxBatchExperiment
import com.ccvvv.autosubhubclient.runtime.SingBoxCoreManager
import com.ccvvv.autosubhubclient.runtime.SingBoxSingleNodeProbe
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

class MainActivity : Activity() {
    private var runtimeLogAppender: ((String) -> Unit)? = null
    @Volatile private var probeRunning: Boolean = false
    @Volatile private var initializationRunning: Boolean = false
    private val ioExecutor: ExecutorService = Executors.newFixedThreadPool(2)
    private val taskStore by lazy { TaskStore(applicationContext) }
    private val preferences by lazy {
        getSharedPreferences("client_settings", MODE_PRIVATE)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val padding = (20 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP
            setPadding(padding, padding * 2, padding, padding)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val title = TextView(this).apply {
            text = "AutoSubHub Android"
            textSize = 25f
        }
        root.addView(title)

        val subtitle = TextView(this).apply {
            text = "独立客户端 · 首版工程骨架"
            textSize = 14f
            setPadding(0, padding / 3, 0, padding)
        }
        root.addView(subtitle)

        root.addView(Button(this).apply {
            text = "查询历史节点"
            setOnClickListener {
                startActivity(Intent(this@MainActivity, NodeHistoryActivity::class.java))
            }
        })

        val backendLabel = TextView(this).apply {
            text = "后端仓库地址"
            textSize = 16f
        }
        root.addView(backendLabel)

        val backendInput = EditText(this).apply {
            hint = "https://github.com/owner/repository"
            setSingleLine(true)
            setText(preferences.getString(KEY_BACKEND_URL, "https://github.com/ccvvv/AutoSubHub"))
        }
        root.addView(backendInput)

        val backendStatus = TextView(this).apply {
            textSize = 13f
            setPadding(0, padding / 3, 0, padding / 3)
            text = "尚未检查后端连接"
        }
        val saveButton = Button(this).apply {
            text = "保存后端配置"
            setOnClickListener {
                try {
                    val config = BackendConfig(
                        repositoryUrl = backendInput.text.toString().trim(),
                    )
                    config.validate()
                    preferences.edit()
                        .putString(KEY_BACKEND_URL, config.repositoryUrl.trimEnd('/'))
                        .apply()
                    backendStatus.text = "配置已保存；尚未连接"
                    Toast.makeText(this@MainActivity, "后端配置已保存在本机", Toast.LENGTH_SHORT).show()
                } catch (error: Exception) {
                    Toast.makeText(this@MainActivity, error.message ?: "后端配置无效", Toast.LENGTH_LONG).show()
                }
            }
        }
        root.addView(saveButton)
        root.addView(backendStatus)
        val connectButton = Button(this).apply {
            text = "检查 GitHub 后端连接"
            val button = this
            setOnClickListener {
                val config = try {
                    BackendConfig(
                        repositoryUrl = backendInput.text.toString().trim(),
                    ).also { it.validate() }
                } catch (error: Exception) {
                    backendStatus.text = "配置错误：${error.message}"
                    return@setOnClickListener
                }
                preferences.edit()
                    .putString(KEY_BACKEND_URL, config.repositoryUrl.trimEnd('/'))
                    .apply()
                button.isEnabled = false
                backendStatus.text = "正在读取 GitHub 回执（后台执行）…"
                ioExecutor.execute {
                    try {
                        val latest = GitHubReadOnlyTransport(config).readLatestReceipt()
                        val message = if (latest.receiptId == null) {
                            "仓库连接成功；当前数据分支尚无最新回执"
                        } else {
                            "仓库连接成功\n最新回执状态：${latest.status ?: "未知"}\n候选版本：${latest.candidateCommit ?: "未知"}\n回执标识：${latest.receiptId.take(12)}\n远端提交号：已跳过 REST 查询（避免 API 限流）"
                        }
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                backendStatus.text = message
                                button.isEnabled = true
                            }
                        }
                    } catch (error: Exception) {
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                backendStatus.text = "连接失败：${error.message ?: error.javaClass.simpleName}"
                                button.isEnabled = true
                            }
                        }
                    }
                }
            }
        }
        root.addView(connectButton)
        val mihomoLog = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(padding / 2, padding / 2, padding / 2, padding / 2)
            text = "运行日志：等待操作"
        }
        val mihomoLogScroll = ScrollView(this).apply {
            isFillViewport = true
            addView(mihomoLog)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (180 * resources.displayMetrics.density).toInt()
            )
        }
        root.addView(mihomoLogScroll)
        runtimeLogAppender = { message ->
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    val existing = mihomoLog.text.toString()
                    mihomoLog.text = (if (existing == "运行日志：等待操作") "" else "$existing\n") +
                        "[${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())}] $message"
                    mihomoLogScroll.post { mihomoLogScroll.fullScroll(ViewGroup.FOCUS_DOWN) }
                }
            }
        }
        fun appendMihomoLog(message: String) = runtimeLogAppender?.invoke(message)

        val downloadQueueButton = Button(this).apply {
            text = "下载待测池快照"
            val button = this
            setOnClickListener {
                val config = try {
                    BackendConfig(
                        repositoryUrl = backendInput.text.toString().trim(),
                    ).also { it.validate() }
                } catch (error: Exception) {
                    backendStatus.text = "配置错误：${error.message}"
                    return@setOnClickListener
                }
                preferences.edit()
                    .putString(KEY_BACKEND_URL, config.repositoryUrl.trimEnd('/'))
                    .apply()
                button.isEnabled = false
                backendStatus.text = "正在下载并校验待测池快照…"
                ioExecutor.execute {
                    try {
                        val candidate = GitHubReadOnlyTransport(config).fetchCandidateSubscription(
                            File(filesDir, "candidate-subscriptions")
                        )
                        val manifest = JSONObject(candidate.manifestFile.readText())
                        val delta = manifest.optJSONObject("snapshot_delta")
                        val countMessage = when {
                            delta == null -> "\n待测池节点：${candidate.candidateCount}（旧版清单未提供新增数）"
                            !delta.optBoolean("baseline_available", false) ->
                                "\n待测池节点：${candidate.candidateCount}（首次快照，新增数未知）"
                            else -> {
                                val previousCount = delta.optInt("previous_count", -1)
                                val addedCount = delta.optInt("added_count", -1)
                                val removedCount = delta.optInt("removed_count", -1)
                                val netChange = delta.optInt("net_change", Int.MIN_VALUE)
                                require(previousCount >= 0 && addedCount >= 0 && removedCount >= 0 &&
                                    netChange != Int.MIN_VALUE && candidate.candidateCount - previousCount == netChange &&
                                    addedCount - removedCount == netChange) {
                                    "云端待测池增量统计不一致，拒绝显示错误数据"
                                }
                                "\n待测池节点：${candidate.candidateCount} ➕${addedCount}"
                            }
                        }
                        val sizeMb = String.format(
                            java.util.Locale.US,
                            "%.2f MB",
                            candidate.byteCount / (1024.0 * 1024.0)
                        )
                        val message = "待测池快照下载并校验成功" +
                            countMessage +
                            "\n文件大小：$sizeMb" +
                            "\n候选提交：${candidate.candidateCommit}" +
                            "\nSHA256：${candidate.candidateSha256}" +
                            "\n本地文件：${candidate.candidateFile.name} + manifest.json"
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                backendStatus.text = message
                                button.isEnabled = true
                            }
                        }
                    } catch (error: Exception) {
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                val detail = android.util.Log.getStackTraceString(error)
                                val packageInfo = packageManager.getPackageInfo(packageName, 0)
                                val buildMarker = "package=$packageName versionName=${packageInfo.versionName} versionCode=${packageInfo.longVersionCode}"
                                runtimeLogAppender?.invoke("CANDIDATE_DIAGNOSTIC $buildMarker\n下载待测池快照失败，完整异常堆栈：\n$detail")
                                backendStatus.text = "下载待测池快照失败：${error.message ?: error.javaClass.simpleName}\n版本：${packageInfo.versionName}（${packageInfo.longVersionCode}）\n完整堆栈已写入运行日志。"
                                button.isEnabled = true
                            }
                        }
                    }
                }
            }
        }
        root.addView(downloadQueueButton)
        val mihomoStatus = TextView(this).apply {
            textSize = 13f
            setPadding(0, padding / 3, 0, padding / 3)
            text = "Mihomo 核心尚未验证"
        }
        root.addView(mihomoStatus)



        root.addView(Button(this).apply {
            text = "校验候选订阅的 Mihomo 配置"
            setOnClickListener {
                isEnabled = false
                mihomoStatus.text = "正在校验待测池快照配置…"
                appendMihomoLog("开始待测池快照配置校验")
                ioExecutor.execute {
                    try {
                        val workspace = File(filesDir, "candidate-subscriptions")
                        val candidateFile = workspace.listFiles()
                            ?.filter { it.isDirectory && it.name.startsWith("candidate-") }
                            ?.sortedByDescending { it.lastModified() }
                            ?.firstOrNull()
                            ?.let { File(it, "subscription.yaml") }
                            ?: throw IllegalStateException("请先点击“下载待测池快照”")
                        appendMihomoLog("使用本地候选文件：${candidateFile.name}")
                        val result = MihomoCoreManager(applicationContext)
                            .validateCandidateSubscription(candidateFile)
                        appendMihomoLog("候选配置校验结果：$result")
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                mihomoStatus.text = result
                                isEnabled = true
                            }
                        }
                    } catch (error: Exception) {
                        val detail = android.util.Log.getStackTraceString(error)
                        appendMihomoLog("候选配置校验失败：$detail")
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                mihomoStatus.text = "候选配置校验失败：${error.message ?: error.javaClass.simpleName}"
                                isEnabled = true
                            }
                        }
                    }
                }
            }
        })

        root.addView(Button(this).apply {
            text = "复制运行日志"
            setOnClickListener {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Mihomo 运行日志", mihomoLog.text))
                Toast.makeText(this@MainActivity, "日志已复制", Toast.LENGTH_SHORT).show()
            }
        })

        val mihomoTestButton = Button(this).apply {
            text = "下载并验证 Mihomo 核心"
            setOnClickListener {
                isEnabled = false
                mihomoStatus.text = "正在验证 Mihomo 核心…"
                appendMihomoLog("开始核心安装/版本验证")
                ioExecutor.execute {
                    try {
                        appendMihomoLog("检查核心文件；必要时下载官方 ARM64 核心并校验 SHA-256")
                        val result = MihomoCoreManager(applicationContext).startVersionCheck()
                        appendMihomoLog("版本检查输出：$result")
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                mihomoStatus.text = "核心验证成功：$result"
                                isEnabled = true
                            }
                        }
                    } catch (error: Exception) {
                        val detail = android.util.Log.getStackTraceString(error)
                        appendMihomoLog("核心验证失败：$detail")
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                mihomoStatus.text = "核心验证失败：${error.message ?: error.javaClass.simpleName}"
                                isEnabled = true
                            }
                        }
                    }
                }
            }
        }
        root.addView(mihomoTestButton)
        val mihomoSmokeButton = Button(this).apply {
            text = "测试核心加载配置并启动/停止"
            setOnClickListener {
                isEnabled = false
                mihomoStatus.text = "正在校验最小配置并测试启动…"
                appendMihomoLog("开始最小配置校验与核心启动测试")
                ioExecutor.execute {
                    try {
                        appendMihomoLog("生成本地 smoke-test.yaml，校验配置")
                        val result = MihomoCoreManager(applicationContext).testMinimalConfig()
                        appendMihomoLog("测试结果：$result")
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                mihomoStatus.text = "核心启动测试通过：$result"
                                isEnabled = true
                            }
                        }
                    } catch (error: Exception) {
                        val detail = android.util.Log.getStackTraceString(error)
                        appendMihomoLog("核心启动测试失败：$detail")
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                mihomoStatus.text = "核心启动测试失败：${error.message ?: error.javaClass.simpleName}"
                                isEnabled = true
                            }
                        }
                    }
                }
            }
        }
        root.addView(mihomoSmokeButton)
        val sshHeading = TextView(this).apply {
            text = "GitHub SSH 部署密钥"
            textSize = 16f
            setPadding(0, padding, 0, padding / 3)
        }
        root.addView(sshHeading)
        val sshStatus = TextView(this).apply {
            textSize = 13f
            text = "尚未读取密钥。生成后将私钥保存在 App 私有目录，只展示可添加到 GitHub 的公钥。"
        }
        root.addView(sshStatus)
        val sshPublicKey = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(padding / 2, padding / 2, padding / 2, padding / 2)
            text = "公钥尚未生成"
        }
        root.addView(sshPublicKey)
        var currentSshPublicKey = ""
        root.addView(Button(this).apply {
            text = "生成 / 读取 SSH 密钥"
            setOnClickListener {
                isEnabled = false
                sshStatus.text = "正在安全生成或读取 RSA 3072 SSH 密钥…"
                ioExecutor.execute {
                    try {
                        val info = SshDeployKeyManager(filesDir).getOrCreate()
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                currentSshPublicKey = info.publicKey
                                sshPublicKey.text = info.publicKey
                                sshStatus.text = "密钥已就绪。指纹：${info.fingerprint}\n私钥保存在 App 私有目录，不会显示或上传。"
                                isEnabled = true
                            }
                        }
                    } catch (error: Exception) {
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                sshStatus.text = "SSH 密钥生成失败：${error.message ?: error.javaClass.simpleName}"
                                isEnabled = true
                            }
                        }
                    }
                }
            }
        })
        root.addView(Button(this).apply {
            text = "复制 SSH 公钥"
            setOnClickListener {
                if (currentSshPublicKey.isBlank()) {
                    Toast.makeText(this@MainActivity, "请先生成或读取 SSH 密钥", Toast.LENGTH_SHORT).show()
                } else {
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("AutoSubHub GitHub deploy key", currentSshPublicKey))
                    Toast.makeText(this@MainActivity, "公钥已复制；请添加到 AutoSubHub 仓库 Deploy keys", Toast.LENGTH_LONG).show()
                }
            }
        })
        addSection(root, "GitHub 添加位置",
            "打开 ccvvv/AutoSubHub 仓库 → Settings → Deploy keys → Add deploy key。粘贴上面的公钥；如需 App 推送测速回执，必须勾选 Allow write access。不要上传或分享私钥。")
        addSection(root, "任务状态", "空闲 · 后续接入持久化后台任务")
        val concurrencyLabel = TextView(this).apply {
            text = "TCP 预检测并发（1～300）"
            textSize = 16f
            setPadding(0, padding, 0, padding / 3)
        }
        root.addView(concurrencyLabel)
        val concurrencyInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine(true)
            hint = "默认 300，仅影响 TCP 预检测"
            setText(preferences.getInt(KEY_TCP_PROBE_CONCURRENCY, DEFAULT_TCP_PROBE_CONCURRENCY).coerceIn(MIN_TCP_PROBE_CONCURRENCY, MAX_TCP_PROBE_CONCURRENCY).toString())
        }
        root.addView(concurrencyInput)
        val concurrencyStatus = TextView(this).apply {
            textSize = 12f
            text = "当前设置：" + preferences.getInt(KEY_TCP_PROBE_CONCURRENCY, DEFAULT_TCP_PROBE_CONCURRENCY).coerceIn(MIN_TCP_PROBE_CONCURRENCY, MAX_TCP_PROBE_CONCURRENCY)
        }
        root.addView(concurrencyStatus)
        root.addView(Button(this).apply {
            text = "保存并发设置"
            setOnClickListener {
                val value = concurrencyInput.text.toString().toIntOrNull()
                if (value == null || value !in MIN_TCP_PROBE_CONCURRENCY..MAX_TCP_PROBE_CONCURRENCY) {
                    concurrencyStatus.text = "请输入 1～300 之间的整数"
                    return@setOnClickListener
                }
                preferences.edit().putInt(KEY_TCP_PROBE_CONCURRENCY, value).apply()
                concurrencyStatus.text = "已保存：TCP 并发 " + value + "（仅用于 TCP 预检测）"
                Toast.makeText(this@MainActivity, "并发设置已保存", Toast.LENGTH_SHORT).show()
            }
        })

        val probeStatus = TextView(this).apply {
            textSize = 13f
            setPadding(0, padding / 2, 0, padding / 3)
            text = "正式测速：尚未开始。将执行 9 个应用站点（至少 3 个通过）、六项流媒体（至少 1 项通过）和 5 MiB 下载测速（至少 500 KB/s）。"
        }
        root.addView(probeStatus)
        val resetProbeButton = Button(this).apply {
            text = "初始化测速环境"
            setOnClickListener {
                if (probeRunning || initializationRunning) {
                    Toast.makeText(this@MainActivity, "测速或初始化正在运行，暂时不能重复操作", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                android.app.AlertDialog.Builder(this@MainActivity)
                    .setTitle("初始化测速环境？")
                    .setMessage(
                        "将检查并终止上次异常中断遗留的 Mihomo 测速进程，确认进程退出后释放其代理端口，再清理旧的 probe 配置、日志、未完成的分批测速断点，以及回执写入中断留下的 .tmp 暂存碎片。\n\n" +
                            "不会删除 Mihomo 核心、待测池快照、任何完整回执（包括待上传回执）、SSH 凭据或 GitHub 记录。"
                    )
                    .setNegativeButton("取消", null)
                    .setPositiveButton("确认重置") { _, _ ->
                        isEnabled = false
                        initializationRunning = true
                        probeStatus.text = "正在初始化测速环境：检查残留 Mihomo 进程…"
                        appendMihomoLog("手动初始化开始：先核验并清理异常残留 Mihomo 进程，再清理临时文件")
                        ioExecutor.execute {
                            try {
                                val result = ProbeRuntimeInitializer(filesDir).initialize()
                                runOnUiThread {
                                    if (!isFinishing && !isDestroyed) {
                                        probeStatus.text =
                                            "测速环境初始化完成：已终止 ${result.terminatedProcesses} 个残留 Mihomo 进程；删除 ${result.deletedFiles} 个临时文件，释放 ${formatBytes(result.deletedBytes)}。\n" +
                                                "进程已确认退出，临时端口已释放；回执和候选快照均已保留。下一次正式测速将创建新任务，从第 1 个节点开始。"
                                        appendMihomoLog("初始化完成：终止残留进程 ${result.terminatedProcesses} 个；删除 probe 临时文件 ${result.deletedFiles} 个，释放 ${formatBytes(result.deletedBytes)}；本地回执、待上传回执和候选快照保留")
                                        initializationRunning = false
                                        isEnabled = true
                                    }
                                }
                            } catch (error: Exception) {
                                runOnUiThread {
                                    if (!isFinishing && !isDestroyed) {
                                        probeStatus.text = "测速环境初始化失败：${error.message ?: error.javaClass.simpleName}。未确认清理完成，不应开始测速。"
                                        appendMihomoLog("初始化失败：${android.util.Log.getStackTraceString(error)}")
                                        initializationRunning = false
                                        isEnabled = true
                                    }
                                }
                            }
                        }
                    }
                    .show()
            }
        }
        val formalProbeButton = Button(this).apply {
            text = "使用本地快照正式测速（生成本地回执）"
            setOnClickListener {
                if (initializationRunning || probeRunning) {
                    probeStatus.text = "测速或初始化正在运行，请等待完成。"
                    return@setOnClickListener
                }
                val config = try {
                    BackendConfig(repositoryUrl = backendInput.text.toString().trim()).also { it.validate() }
                } catch (error: Exception) {
                    probeStatus.text = "后端配置错误：${error.message}"
                    return@setOnClickListener
                }
                val workers = DEFAULT_PROBE_CONCURRENCY
                val tcpWorkers = preferences.getInt(KEY_TCP_PROBE_CONCURRENCY, DEFAULT_TCP_PROBE_CONCURRENCY)
                    .coerceIn(MIN_TCP_PROBE_CONCURRENCY, MAX_TCP_PROBE_CONCURRENCY)
                isEnabled = false
                probeRunning = true
                resetProbeButton.isEnabled = false
                probeStatus.text = "正在准备全新测速任务：新任务将从清单第 1 个节点开始；TCP 并发 $tcpWorkers；其他阶段并发 $workers"
                appendMihomoLog("开始全新测速任务：明确从清单第 1 个节点启动；常规并发 $workers；TCP 并发 $tcpWorkers；应用站点成功 3 个即停止；流媒体成功 1 项即停止；5 MiB 下载（至少 500 KB/s）")
                ioExecutor.execute {
                    try {
                        val transport = GitHubReadOnlyTransport(config)
                        val candidate = transport.loadLatestLocalCandidateSnapshot(File(filesDir, "candidate-subscriptions"))
                        appendMihomoLog("待测池快照已核验：${candidate.candidateCount} 个节点，提交 ${candidate.candidateCommit}")
                        appendMihomoLog("测速输入已锁定：候选提交 ${candidate.candidateCommit}；节点数 ${candidate.candidateCount}；本地文件 subscription.yaml + manifest.json")
                        val outcome = PhoneProbeEngine(MihomoCoreManager(applicationContext), filesDir).run(candidate, workers, tcpWorkers) { progress ->
                            // Persist the two start-of-run markers in the same runtime log window.
                            // Per-node progress remains throttled to avoid flooding the UI.
                            if (progress.startsWith("新测速任务已创建：") ||
                                progress.startsWith("首个实际领取节点已确认：")) {
                                appendMihomoLog(progress)
                            }
                            // Keep the on-screen status synchronized with each completed node.
                            // The progress line is the live status for the probe screen.
                            // Refresh it for every completed node so concurrent completion
                            // order is visible immediately instead of appearing to jump by 10.
                            val shouldDisplay = true
                            if (shouldDisplay) {
                                runOnUiThread {
                                    if (!isFinishing && !isDestroyed) probeStatus.text = progress
                                }
                            }
                        }
                        val message = "正式测速完成：${outcome.tested}/${outcome.total}\n" +
                            "通过：${outcome.passed}，失败：${outcome.tested - outcome.passed}\n" +
                            "回执状态：${outcome.status}\n任务：${outcome.taskId}\n本地回执：${outcome.receiptFile.absolutePath}\n" +
                            "回执已保存；尚未上传。"
                        appendMihomoLog(message)
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                probeStatus.text = message
                                probeRunning = false
                                resetProbeButton.isEnabled = true
                                isEnabled = true
                            }
                        }
                    } catch (error: Exception) {
                        val detail = android.util.Log.getStackTraceString(error)
                        appendMihomoLog("正式测速失败：$detail")
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                probeStatus.text = "正式测速失败：${error.message ?: error.javaClass.simpleName}"
                                probeRunning = false
                                resetProbeButton.isEnabled = true
                                isEnabled = true
                            }
                        }
                    }
                }
            }
        }
        root.addView(formalProbeButton)

        val singBoxExperimentButton = Button(this).apply {
            text = "sing-box 独立 A/B 实验（最多 100 个节点）"
            setOnClickListener {
                if (probeRunning || initializationRunning) {
                    probeStatus.text = "正式测速或初始化正在运行，不能启动 sing-box 实验。"
                    return@setOnClickListener
                }
                isEnabled = false
                probeRunning = true
                probeStatus.text = "正在准备 sing-box 独立实验…"
                appendMihomoLog("开始 sing-box 独立实验：最多前 100 个节点；不修改 Mihomo 正式流程和正式回执")
                ioExecutor.execute {
                    try {
                        val config = BackendConfig(repositoryUrl = backendInput.text.toString().trim()).also { it.validate() }
                        val transport = GitHubReadOnlyTransport(config)
                        val candidate = transport.loadLatestLocalCandidateSnapshot(File(filesDir, "candidate-subscriptions"))
                        val manifest = JSONObject(candidate.manifestFile.readText())
                        val idsByName = com.ccvvv.autosubhubclient.backend.NodeIdentity.validateManifest(manifest)
                        val options = LoaderOptions().apply {
                            maxAliasesForCollections = 50
                            codePointLimit = 64 * 1024 * 1024
                            setAllowDuplicateKeys(false)
                        }
                        val yamlRoot = Yaml(SafeConstructor(options)).load<Any?>(candidate.candidateFile.readText(Charsets.UTF_8)) as? Map<*, *>
                            ?: error("候选 YAML 根节点不是映射")
                        val proxies = yamlRoot["proxies"] as? List<*> ?: error("候选 YAML 缺少 proxies 列表")
                        val proxyByName = LinkedHashMap<String, Map<*, *>>()
                        proxies.forEachIndexed { index, item ->
                            val proxy = item as? Map<*, *> ?: error("proxies[$index] 不是映射")
                            val name = proxy["name"]?.toString()?.trim().orEmpty()
                            require(name.isNotBlank() && proxyByName.put(name, proxy) == null) {
                                "候选 YAML 节点名称为空或重复：$name"
                            }
                        }
                        val nodesArray = manifest.getJSONArray("nodes")
                        require(nodesArray.length() == candidate.candidateCount) { "manifest 节点数与候选快照不一致" }
                        val inputs = (0 until nodesArray.length()).map { index ->
                            val node = nodesArray.getJSONObject(index)
                            val name = node.getString("name").trim()
                            val nodeId = idsByName[name] ?: error("manifest 缺少原始 node_id：$name")
                            val proxy = proxyByName[name] ?: error("候选 YAML 找不到 manifest 节点：$name")
                            SingBoxBatchExperiment.NodeInput(nodeId, proxy)
                        }
                        val core = SingBoxCoreManager(applicationContext)
                        val outcome = SingBoxBatchExperiment(SingBoxSingleNodeProbe(core)).run(inputs) { progress ->
                            appendMihomoLog(progress)
                            runOnUiThread {
                                if (!isFinishing && !isDestroyed) probeStatus.text = progress
                            }
                        }
                        core.stop()
                        outcome.receipt.put("candidate_commit", candidate.candidateCommit)
                            .put("candidate_sha256", candidate.candidateSha256)
                            .put("candidate_count", candidate.candidateCount)
                        val outputDir = File(filesDir, "singbox-ab").apply { mkdirs() }
                        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
                        val receiptFile = File(outputDir, "singbox-ab-$stamp.json")
                        receiptFile.writeText(outcome.receipt.toString(2), Charsets.UTF_8)
                        val message = "sing-box 独立实验完成：${outcome.tested}/${outcome.requested}\n" +
                            "通过：${outcome.passed}，失败：${outcome.tested - outcome.passed}\n" +
                            "范围：最多前 100 个节点；未运行的其余节点不计入结果\n" +
                            "独立回执：${receiptFile.absolutePath}\n" +
                            "正式 Mihomo 回执未修改。"
                        appendMihomoLog(message)
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                probeStatus.text = message
                                probeRunning = false
                                isEnabled = true
                            }
                        }
                    } catch (error: Exception) {
                        val detail = android.util.Log.getStackTraceString(error)
                        appendMihomoLog("sing-box 独立实验失败：$detail")
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                probeStatus.text = "sing-box 实验失败：${error.message ?: error.javaClass.simpleName}"
                                probeRunning = false
                                isEnabled = true
                            }
                        }
                    }
                }
            }
        }
        root.addView(singBoxExperimentButton)
        root.addView(resetProbeButton)
        root.addView(Button(this).apply {
            text = "查看本地测速回执数量"
            setOnClickListener {
                val receipts = File(filesDir, "receipts").listFiles()
                    ?.filter { it.isDirectory && File(it, "receipt.json").isFile }.orEmpty()
                probeStatus.text = "本地已保存 ${receipts.size} 份测速回执。上传功能独立接入中；此按钮不会重新测速或删除回执。"
            }
        })

        root.addView(Button(this).apply {
            text = "刷新 GitHub 回执处理状态"
            setOnClickListener {
                val config = try {
                    BackendConfig(repositoryUrl = backendInput.text.toString().trim()).also { it.validate() }
                } catch (error: Exception) {
                    probeStatus.text = "后端配置错误：${error.message}"
                    return@setOnClickListener
                }
                val localReceipts = File(filesDir, "receipts").listFiles()
                    ?.filter { it.isDirectory && File(it, "receipt.json").isFile }
                    ?.sortedBy { it.lastModified() }.orEmpty()
                if (localReceipts.isEmpty()) {
                    probeStatus.text = "没有保留在本机的回执；当前没有可按 SHA 核验的本地回执。"
                    return@setOnClickListener
                }
                isEnabled = false
                probeStatus.text = "正在逐份核对 GitHub 最新回执和不可变 processed SHA 记录…"
                ioExecutor.execute {
                    val lines = mutableListOf<String>()
                    try {
                        val transport = GitHubReadOnlyTransport(config)
                        for (directory in localReceipts) {
                            val localReceipt = File(directory, "receipt.json")
                            try {
                                val status = transport.inspectLocalReceipt(localReceipt)
                                val label = when {
                                    status.status == "processed" && status.verified -> "GitHub 已确认处理完成"
                                    status.status == "uploaded_pending" && status.verified -> "GitHub 已确认上传，等待云端处理"
                                    else -> "远端状态待验证（不推进本地队列）"
                                }
                                lines += "${directory.name}: $label\nSHA256: ${status.receiptSha256}\n${status.detail}"
                            } catch (error: Exception) {
                                lines += "${directory.name}: 远端核验失败，保留本地回执\n${error.message ?: error.javaClass.simpleName}"
                            }
                        }
                        val message = lines.joinToString("\n\n")
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                probeStatus.text = message
                                appendMihomoLog("GitHub 回执状态刷新：\n$message")
                                isEnabled = true
                            }
                        }
                    } catch (error: Exception) {
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                probeStatus.text = "远端状态刷新失败：${error.message ?: error.javaClass.simpleName}；本地回执未修改。"
                                isEnabled = true
                            }
                        }
                    }
                }
            }
        })

        root.addView(Button(this).apply {
            text = "本地回执管理（选择上传 / 清理）"
            setOnClickListener {
                startActivity(Intent(this@MainActivity, LocalReceiptManagerActivity::class.java))
            }
        })

        val storageSummary = taskStore.getStorageSummary()
        val storageStatus = TextView(this).apply {
            textSize = 13f
            setPadding(0, padding / 2, 0, padding / 3)
            text = buildStorageText(storageSummary)
        }
        root.addView(TextView(this).apply {
            text = "本地文件管理"
            textSize = 16f
            setPadding(0, padding, 0, 0)
        })
        root.addView(storageStatus)

        val cleanupButton = Button(this).apply {
            text = if (storageSummary.cleanupEligibleCount > 0) {
                "清理已确认上传的文件"
            } else {
                "暂无可安全清理的文件"
            }
            isEnabled = storageSummary.cleanupEligibleCount > 0
            setOnClickListener {
                isEnabled = false
                ioExecutor.execute {
                    val result = LocalArtifactCleaner(this@MainActivity, taskStore)
                        .cleanConfirmedArtifacts()
                    val updated = taskStore.getStorageSummary()
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        storageStatus.text = buildStorageText(updated)
                        text = if (updated.cleanupEligibleCount > 0) {
                            "清理剩余已确认文件"
                        } else {
                            "暂无可安全清理的文件"
                        }
                        isEnabled = updated.cleanupEligibleCount > 0
                        val message = "已清理 ${result.deletedCount} 个文件，释放 ${formatBytes(result.deletedBytes)}；保留 ${result.preservedCount} 个"
                        Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        root.addView(cleanupButton)

        val footer = TextView(this).apply {
            text = "安全提示：私钥和访问令牌不会写入仓库。"
            textSize = 12f
            setPadding(0, padding, 0, 0)
        }
        root.addView(footer)

        val pageScroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            addView(root, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        setContentView(pageScroll)
    }

    override fun onDestroy() {
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun buildStorageText(summary: com.ccvvv.autosubhubclient.storage.StorageSummary): String =
        "已登记 ${summary.registeredArtifactCount} 个文件（${formatBytes(summary.registeredBytes)}）\n" +
            "远端确认后可清理：${summary.cleanupEligibleCount} 个（${formatBytes(summary.cleanupEligibleBytes)}）\n" +
            "保留本地副本：${summary.keepLocalCount} 个"

    private fun formatBytes(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        else -> "${bytes / (1024 * 1024)} MB"
    }

    private fun addSection(root: LinearLayout, heading: String, detail: String) {
        val padding = (resources.displayMetrics.density * 12).toInt()
        val title = TextView(this).apply {
            text = heading
            textSize = 16f
            setPadding(0, padding, 0, 0)
        }
        val description = TextView(this).apply {
            text = detail
            textSize = 13f
        }
        root.addView(title)
        root.addView(description)
    }

    companion object {
        private const val KEY_BACKEND_URL = "backend_url"
        private const val KEY_TCP_PROBE_CONCURRENCY = "tcp_probe_concurrency"
        private const val DEFAULT_TCP_PROBE_CONCURRENCY = 300
        private const val MIN_TCP_PROBE_CONCURRENCY = 1
        private const val MAX_TCP_PROBE_CONCURRENCY = 300
        private const val DEFAULT_PROBE_CONCURRENCY = 20
    }
}
