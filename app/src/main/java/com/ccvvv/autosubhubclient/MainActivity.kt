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
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import android.text.InputType
import java.io.File
import org.json.JSONObject
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import com.ccvvv.autosubhubclient.UploadDiagnostics
import com.ccvvv.autosubhubclient.storage.LocalArtifactCleaner
import com.ccvvv.autosubhubclient.storage.TaskStore
import com.ccvvv.autosubhubclient.backend.BackendConfig
import com.ccvvv.autosubhubclient.backend.GitHubReadOnlyTransport
import com.ccvvv.autosubhubclient.backend.SshDeployKeyManager
import com.ccvvv.autosubhubclient.backend.SshReceiptUploader
import com.ccvvv.autosubhubclient.runtime.PhoneProbeEngine
import com.ccvvv.autosubhubclient.runtime.SingBoxCoreManager
import com.ccvvv.autosubhubclient.runtime.SingBoxConfigConverter
import com.ccvvv.autosubhubclient.runtime.ProbeRuntimeInitializer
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
        val runtimeLog = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(padding / 2, padding / 2, padding / 2, padding / 2)
            setText("运行日志：等待操作", TextView.BufferType.EDITABLE)
            isVerticalScrollBarEnabled = true
        }
        val runtimeLogScroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = true
            addView(runtimeLog, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (180 * resources.displayMetrics.density).toInt()
            )
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        // Keep the outer page ScrollView from stealing the log's vertical gesture.
                        view.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    android.view.MotionEvent.ACTION_MOVE -> Unit
                    android.view.MotionEvent.ACTION_UP,
                    android.view.MotionEvent.ACTION_CANCEL ->
                        view.parent?.requestDisallowInterceptTouchEvent(false)
                }
                false
            }
        }
        root.addView(runtimeLogScroll)
        val uploadDiagnosticSummary = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(padding / 2, padding / 2, padding / 2, padding / 2)
            text = "上传闪退诊断（持久化）\\n" + UploadDiagnostics.readRecentSummary(filesDir)
        }
        root.addView(uploadDiagnosticSummary)
        root.addView(Button(this).apply {
            text = "刷新上传诊断摘要"
            setOnClickListener {
                uploadDiagnosticSummary.text =
                    "上传闪退诊断（持久化）\\n" + UploadDiagnostics.readRecentSummary(filesDir)
            }
        })
        UploadDiagnostics.log(filesDir, "MAIN_ACTIVITY_ON_CREATE")
        var expandedLogView: TextView? = null
        var expandedLogScroll: ScrollView? = null
        var expandedLogLineCount = 0
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            addView(Button(this@MainActivity).apply {
                text = "放大日志"
                setOnClickListener {
                    val dialog = android.app.Dialog(this@MainActivity)
                    val expandedText = TextView(this@MainActivity).apply {
                        textSize = 12f
                        typeface = Typeface.MONOSPACE
                        setTextIsSelectable(true)
                        setPadding(padding, padding / 2, padding, padding)
                        setText(runtimeLog.text, TextView.BufferType.EDITABLE)
                    }
                    val expandedScroll = ScrollView(this@MainActivity).apply {
                        isFillViewport = true
                        isVerticalScrollBarEnabled = true
                        addView(expandedText, ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ))
                    }
                    val header = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        addView(TextView(this@MainActivity).apply {
                            text = "运行日志（最近 1200 行）"
                            textSize = 16f
                        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                        addView(Button(this@MainActivity).apply {
                            text = "复制"
                            setOnClickListener {
                                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                clipboard.setPrimaryClip(ClipData.newPlainText("AutoSubHub 运行日志", expandedText.text))
                                Toast.makeText(this@MainActivity, "日志已复制", Toast.LENGTH_SHORT).show()
                            }
                        })
                        addView(Button(this@MainActivity).apply {
                            text = "关闭"
                            setOnClickListener { dialog.dismiss() }
                        })
                    }
                    val content = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(padding / 2, padding / 2, padding / 2, padding / 2)
                        addView(header, LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ))
                        addView(expandedScroll, LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
                        ))
                    }
                    dialog.setContentView(content)
                    dialog.setOnDismissListener {
                        expandedLogView = null
                        expandedLogScroll = null
                        expandedLogLineCount = 0
                    }
                    dialog.show()
                    dialog.window?.setLayout(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    expandedLogView = expandedText
                    expandedLogScroll = expandedScroll
                    expandedLogLineCount = expandedText.text.lines().size
                    expandedScroll.post { expandedScroll.fullScroll(android.view.View.FOCUS_DOWN) }
                }
            })
        })
        val logHandler = android.os.Handler(android.os.Looper.getMainLooper())
        val pendingLogLines = mutableListOf<String>()
        val pendingLogLock = Any()
        val logFlushScheduled = java.util.concurrent.atomic.AtomicBoolean(false)
        var runtimeLogLineCount = 0
        var runtimeLogHasEntries = false
        val logFlush = object : Runnable {
            override fun run() {
                val batch = synchronized(pendingLogLock) {
                    val copy = pendingLogLines.toList()
                    pendingLogLines.clear()
                    copy
                }
                if (batch.isNotEmpty() && !isFinishing && !isDestroyed) {
                    val wasAtBottom = runtimeLogScroll.getChildAt(0)?.let { child ->
                        runtimeLogScroll.scrollY + runtimeLogScroll.height >= child.height - (24 * resources.displayMetrics.density).toInt()
                    } ?: true
                    val editable = runtimeLog.editableText
                    if (!runtimeLogHasEntries) {
                        editable.clear()
                        runtimeLogLineCount = 0
                        runtimeLogHasEntries = true
                    }
                    // Append in place: replacing the full TextView text on every tick
                    // resets its layout/selection and causes visible flicker while scrolling.
                    if (editable.isNotEmpty()) editable.append("\n")
                    editable.append(batch.joinToString("\n"))
                    runtimeLogLineCount += batch.size
                    if (runtimeLogLineCount > 1200) {
                        var removeLines = runtimeLogLineCount - 1200
                        var cutIndex = -1
                        for (index in 0 until editable.length) {
                            if (editable[index] == '\n') {
                                removeLines--
                                if (removeLines == 0) {
                                    cutIndex = index + 1
                                    break
                                }
                            }
                        }
                        if (cutIndex > 0) {
                            editable.delete(0, cutIndex)
                            runtimeLogLineCount = 1200
                        }
                    }
                    if (wasAtBottom) runtimeLogScroll.post {
                        runtimeLogScroll.fullScroll(android.view.View.FOCUS_DOWN)
                    }

                    // Mirror incremental updates into the optional full-screen log viewer.
                    expandedLogView?.let { expandedText ->
                        val expandedScroll = expandedLogScroll
                        val expandedWasAtBottom = expandedScroll?.let { scroll ->
                            scroll.getChildAt(0)?.let { child ->
                                scroll.scrollY + scroll.height >= child.height - (24 * resources.displayMetrics.density).toInt()
                            } ?: true
                        } ?: false
                        val expandedEditable = expandedText.editableText
                        if (expandedEditable.isNotEmpty()) expandedEditable.append("\n")
                        expandedEditable.append(batch.joinToString("\n"))
                        expandedLogLineCount += batch.size
                        if (expandedLogLineCount > 1200) {
                            var removeLines = expandedLogLineCount - 1200
                            var cutIndex = -1
                            for (index in 0 until expandedEditable.length) {
                                if (expandedEditable[index] == '\n') {
                                    removeLines--
                                    if (removeLines == 0) {
                                        cutIndex = index + 1
                                        break
                                    }
                                }
                            }
                            if (cutIndex > 0) {
                                expandedEditable.delete(0, cutIndex)
                                expandedLogLineCount = 1200
                            }
                        }
                        if (expandedWasAtBottom) expandedScroll?.post {
                            expandedScroll.fullScroll(android.view.View.FOCUS_DOWN)
                        }
                    }
                }
                logFlushScheduled.set(false)
                val hasMore = synchronized(pendingLogLock) { pendingLogLines.isNotEmpty() }
                if (hasMore && logFlushScheduled.compareAndSet(false, true)) {
                    logHandler.postDelayed(this, 1000L)
                }
            }
        }
        runtimeLogAppender = { message ->
            val timestamp = "[${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())}]"
            synchronized(pendingLogLock) {
                pendingLogLines.add("$timestamp $message")
            }
            if (logFlushScheduled.compareAndSet(false, true)) {
                logHandler.postDelayed(logFlush, 1000L)
            }
        }
        fun appendRuntimeLog(message: String) = runtimeLogAppender?.invoke(message)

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
                        val poolDisplay = manifest.optJSONObject("pool_display")
                        val delta = manifest.optJSONObject("snapshot_delta")
                        val countMessage = when {
                            poolDisplay != null -> {
                                val passedCount = poolDisplay.optInt("passed_count", -1)
                                val addedCount = poolDisplay.optInt("added_count", -1)
                                val displayTotal = poolDisplay.optInt("display_total", -1)
                                require(passedCount >= 0 && addedCount >= 0 &&
                                    displayTotal == passedCount + addedCount &&
                                    displayTotal <= candidate.candidateCount) {
                                    "云端待测池显示统计不一致，拒绝显示错误数据"
                                }
                                "\n待测池节点：${passedCount} + ${addedCount} = ${displayTotal}"
                            }
                            delta == null -> "\n待测池节点：${candidate.candidateCount}（旧版清单未提供统计信息）"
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
        val singBoxStatus = TextView(this).apply {
            textSize = 13f
            setPadding(0, padding / 3, 0, padding / 3)
            text = "sing-box 核心尚未验证"
        }
        root.addView(singBoxStatus)

        root.addView(Button(this).apply {
            text = "校验候选订阅的 sing-box 转换"
            setOnClickListener {
                isEnabled = false
                singBoxStatus.text = "正在逐节点检查 sing-box 协议转换…"
                appendRuntimeLog("开始候选订阅 sing-box 转换校验")
                ioExecutor.execute {
                    try {
                        val workspace = File(filesDir, "candidate-subscriptions")
                        val candidateFile = workspace.listFiles()
                            ?.filter { it.isDirectory && it.name.startsWith("candidate-") }
                            ?.sortedByDescending { it.lastModified() }
                            ?.firstOrNull()
                            ?.let { File(it, "subscription.yaml") }
                            ?: throw IllegalStateException("请先点击“下载待测池快照”")
                        val options = LoaderOptions().apply {
                            maxAliasesForCollections = 50
                            codePointLimit = 64 * 1024 * 1024
                            setAllowDuplicateKeys(false)
                        }
                        val yamlRoot = Yaml(SafeConstructor(options)).load<Any?>(candidateFile.readText()) as? Map<*, *>
                            ?: error("候选 YAML 根节点不是映射")
                        val proxies = yamlRoot["proxies"] as? List<*> ?: error("候选 YAML 缺少 proxies 列表")
                        var supported = 0
                        val failures = mutableListOf<String>()
                        proxies.forEach { item ->
                            val proxy = item as? Map<*, *> ?: return@forEach
                            val name = proxy["name"]?.toString().orEmpty()
                            try {
                                SingBoxConfigConverter.convert(proxy, 19090)
                                supported++
                            } catch (error: Exception) {
                                failures += "$name：${error.message.orEmpty().take(180)}"
                            }
                        }
                        val message = "sing-box 可转换：$supported / ${proxies.size}" +
                            if (failures.isEmpty()) "\n全部节点配置均可转换。"
                            else "\n不支持或配置异常：${failures.size}\n" + failures.take(12).joinToString("\n")
                        appendRuntimeLog(message)
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                singBoxStatus.text = message
                                isEnabled = true
                            }
                        }
                    } catch (error: Exception) {
                        val detail = android.util.Log.getStackTraceString(error)
                        appendRuntimeLog("sing-box 配置校验失败：$detail")
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) singBoxStatus.text = "转换校验失败：${error.message}"
                        }
                    } finally {
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) isEnabled = true
                        }
                    }
                }
            }
        })

        root.addView(Button(this).apply {
            text = "安装并验证 sing-box 核心"
            setOnClickListener {
                isEnabled = false
                singBoxStatus.text = "正在验证 sing-box ARM64 核心…"
                appendRuntimeLog("开始 sing-box 核心文件/版本验证")
                ioExecutor.execute {
                    try {
                        val result = SingBoxCoreManager(applicationContext, "ui-version").version()
                        appendRuntimeLog("sing-box 版本检查输出：$result")
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                singBoxStatus.text = "sing-box 核心验证成功：$result"
                                isEnabled = true
                            }
                        }
                    } catch (error: Exception) {
                        val detail = android.util.Log.getStackTraceString(error)
                        appendRuntimeLog("sing-box 核心验证失败：$detail")
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                singBoxStatus.text = "核心验证失败：${error.message ?: error.javaClass.simpleName}"
                                isEnabled = true
                            }
                        }
                    }
                }
            }
        })

        root.addView(Button(this).apply {
            text = "测试 sing-box 加载配置并启动/停止"
            setOnClickListener {
                isEnabled = false
                singBoxStatus.text = "正在执行 sing-box 节点启动测试…"
                ioExecutor.execute {
                    val manager = SingBoxCoreManager(applicationContext, "ui-smoke-test")
                    try {
                        val workspace = File(filesDir, "candidate-subscriptions")
                        val candidateFile = workspace.listFiles()
                            ?.filter { it.isDirectory && it.name.startsWith("candidate-") }
                            ?.sortedByDescending { it.lastModified() }
                            ?.firstOrNull()
                            ?.let { File(it, "subscription.yaml") }
                            ?: throw IllegalStateException("请先下载待测池快照")
                        val yamlRoot = Yaml(SafeConstructor(LoaderOptions().apply {
                            maxAliasesForCollections = 50
                            codePointLimit = 64 * 1024 * 1024
                            setAllowDuplicateKeys(false)
                        })).load<Any?>(candidateFile.readText()) as? Map<*, *>
                            ?: error("候选 YAML 根节点不是映射")
                        val proxies = yamlRoot["proxies"] as? List<*> ?: error("候选 YAML 缺少 proxies")
                        var started = false
                        var lastError: Exception? = null
                        for (item in proxies) {
                            val proxy = item as? Map<*, *> ?: continue
                            try {
                                val port = java.net.ServerSocket(0).use { it.localPort }
                                val converted = SingBoxConfigConverter.convert(proxy, port)
                                manager.start(converted.config.toString(), port)
                                started = true
                                break
                            } catch (error: Exception) {
                                lastError = error
                                runCatching { manager.stop() }
                            }
                        }
                        check(started) { "没有可启动的测试节点：${lastError?.message.orEmpty()}" }
                        manager.stop()
                        appendRuntimeLog("sing-box 配置校验、核心启动、mixed 入站监听和停止测试通过")
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) singBoxStatus.text = "sing-box 节点启动/停止测试通过"
                        }
                    } catch (error: Exception) {
                        runCatching { manager.stop() }
                        appendRuntimeLog("sing-box 启动测试失败：${android.util.Log.getStackTraceString(error)}")
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) singBoxStatus.text = "启动测试失败：${error.message}"
                        }
                    } finally {
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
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
                clipboard.setPrimaryClip(ClipData.newPlainText("AutoSubHub 运行日志", runtimeLog.text))
                Toast.makeText(this@MainActivity, "日志已复制", Toast.LENGTH_SHORT).show()
            }
        })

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
            text = "正式测速：尚未开始。严格分阶段执行：① TCP 预检测；② Sing-box 实际代理验证；③ 应用站点（9 个，至少 3 个通过）；④ 流媒体（6 项，至少 1 项通过）；⑤ 官方 sing-box Network Quality 检测（最后执行，测量延迟、下载/上传容量及响应能力）。每阶段只测试上一阶段通过的节点。应用站点、流媒体、Network Quality 为三个独立阶段。"
        }
        root.addView(probeStatus)

        val probeNodeLabel = TextView(this).apply {
            text = "当前节点：—"
            textSize = 13f
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            includeFontPadding = false
            setPadding(0, padding / 4, 0, padding / 4)
        }
        root.addView(probeNodeLabel, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, (28 * resources.displayMetrics.density).toInt()
        ))

        val probeStageLabel = TextView(this).apply {
            text = "等待测速任务"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, padding / 3, 0, padding / 4)
        }
        val probeBatchLabel = TextView(this).apply {
            text = "当前批次：—"
            textSize = 12f
        }
        val probeBatchProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progress = 0
            isIndeterminate = false
        }
        val probeTotalLabel = TextView(this).apply {
            text = "阶段累计：等待开始"
            textSize = 12f
            setPadding(0, padding / 4, 0, padding / 4)
        }
        val probeTotalProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progress = 0
            isIndeterminate = false
        }
        root.addView(probeStageLabel)
        root.addView(probeBatchLabel)
        root.addView(probeBatchProgress, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, (10 * resources.displayMetrics.density).toInt()
        ))
        root.addView(probeTotalLabel)
        root.addView(probeTotalProgress, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, (12 * resources.displayMetrics.density).toInt()
        ))

        var currentProgressStage: String? = null
        var currentProgressBatch: String? = null
        fun updateProbeProgress(message: String) {
            val progressLines = message.lines()
            val currentLine = progressLines.firstOrNull().orEmpty()
            val isProgressEvent = currentLine.startsWith("正在测速:")
            if (isProgressEvent) {
                val currentNode = currentLine.substringAfter("正在测速:")
                    .substringAfter(" / ", currentLine.substringAfter("正在测速:"))
                    .substringBefore("（").trim()
                probeNodeLabel.text = if (currentNode.isBlank()) "当前节点：—" else "当前节点：$currentNode"
                probeStatus.text = progressLines.drop(1).filter { !it.startsWith("＊－－") }.joinToString("\n")
                    .ifBlank { "测速正在进行…" }
            } else if (currentLine.startsWith("阶段开始：") || currentLine.startsWith("阶段完成：")) {
                // Raw Network Quality diagnostics belong in the log window only.
                // Do not replace the status TextView for every native output line.
                probeStatus.text = progressLines.filter { !it.startsWith("＊－－") }.joinToString("\n")
            }
            val rawStage = Regex("""正在测速[:：]([^/\n]+)""").find(message)?.groupValues?.get(1)?.trim()
                ?: Regex("""阶段开始：([^；]+)""").find(message)?.groupValues?.get(1)?.trim()
                ?: Regex("""(TCP|Sing-box实际代理|应用站点|流媒体|Network Quality)\s*阶段""").find(message)?.groupValues?.get(1)
            val stageTitle = when (rawStage) {
                "singbox_proxy" -> "实际代理测试"
                "application" -> "应用站点验证（9 选 3）"
                "streaming" -> "流媒体验证（6 选 1）"
                "network_quality" -> "Network Quality"
                "TCP" -> "TCP 预检测"
                else -> rawStage
            }
            if (!stageTitle.isNullOrBlank()) {
                if (stageTitle != currentProgressStage) {
                    currentProgressStage = stageTitle
                    currentProgressBatch = null
                    probeBatchProgress.progress = 0
                    probeTotalProgress.progress = 0
                    probeBatchLabel.text = "当前批次：准备开始"
                    probeTotalLabel.text = "阶段累计：等待节点完成"
                }
                probeStageLabel.text = stageTitle
            }

            val batchMeta = Regex("""第\s*(\d+)\s*/\s*(\d+)\s*批""").find(message)
            val batchCounts = Regex("""批次进度\s*(\d+)\s*/\s*(\d+)""").find(message)
            if (batchMeta != null) {
                val current = batchMeta.groupValues[1].toIntOrNull() ?: 0
                val total = batchMeta.groupValues[2].toIntOrNull() ?: 0
                val batchKey = "$current/$total"
                if (batchKey != currentProgressBatch) {
                    currentProgressBatch = batchKey
                    probeBatchProgress.progress = 0
                }
                if (batchCounts != null) {
                    val done = batchCounts.groupValues[1].toIntOrNull() ?: 0
                    val all = batchCounts.groupValues[2].toIntOrNull() ?: 0
                    val displayedDone = if (all > 0) maxOf(done, probeBatchProgress.progress * all / 1000) else done
                    probeBatchLabel.text = "第 $current/$total 批 · $displayedDone/$all"
                    val target = if (all > 0) displayedDone * 1000 / all else 0
                    if (android.os.Build.VERSION.SDK_INT >= 24) probeBatchProgress.setProgress(target.coerceIn(0, 1000), true)
                    else probeBatchProgress.progress = target.coerceIn(0, 1000)
                } else {
                    probeBatchLabel.text = "第 $current/$total 批"
                }
            } else if (batchCounts != null) {
                val done = batchCounts.groupValues[1].toIntOrNull() ?: 0
                val all = batchCounts.groupValues[2].toIntOrNull() ?: 0
                val displayedDone = if (all > 0) maxOf(done, probeBatchProgress.progress * all / 1000) else done
                probeBatchLabel.text = "当前批次：$displayedDone/$all"
                val target = if (all > 0) displayedDone * 1000 / all else 0
                if (android.os.Build.VERSION.SDK_INT >= 24) probeBatchProgress.setProgress(target.coerceIn(0, 1000), true)
                else probeBatchProgress.progress = target.coerceIn(0, 1000)
            }

            val stageCounts = Regex("""阶段累计\s*(\d+)\s*/\s*(\d+)""").find(message)
            if (stageCounts != null) {
                val done = stageCounts.groupValues[1].toIntOrNull() ?: 0
                val all = stageCounts.groupValues[2].toIntOrNull() ?: 0
                val displayedDone = if (all > 0) maxOf(done, probeTotalProgress.progress * all / 1000) else done
                val percent = if (all > 0) displayedDone * 100 / all else 100
                probeTotalLabel.text = "阶段累计：$displayedDone/$all · $percent%"
                val target = percent * 10
                if (android.os.Build.VERSION.SDK_INT >= 24) probeTotalProgress.setProgress(target, true)
                else probeTotalProgress.progress = target
            } else if (batchCounts != null) {
                val done = batchCounts.groupValues[1].toIntOrNull() ?: 0
                val all = batchCounts.groupValues[2].toIntOrNull() ?: 0
                val displayedDone = if (all > 0) maxOf(done, probeTotalProgress.progress * all / 1000) else done
                val percent = if (all > 0) displayedDone * 100 / all else 100
                if (android.os.Build.VERSION.SDK_INT >= 24) probeTotalProgress.setProgress(percent * 10, true)
                else probeTotalProgress.progress = percent * 10
                probeTotalLabel.text = "阶段累计：$displayedDone/$all · $percent%"
            } else if (isProgressEvent) {
                val percent = Regex("""(\d{1,3})%""").find(message)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(0, 100)
                if (percent != null) {
                    if (android.os.Build.VERSION.SDK_INT >= 24) probeTotalProgress.setProgress(percent * 10, true)
                    else probeTotalProgress.progress = percent * 10
                    probeTotalLabel.text = "阶段进度：$percent%"
                }
            }
        }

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
                        "将检查并终止上次异常中断遗留的 sing-box 测速进程，确认进程退出后释放其代理端口，再清理旧的 probe 配置、日志、未完成的分批测速断点，以及回执写入中断留下的 .tmp 暂存碎片。\n\n" +
                            "不会删除 sing-box 核心、待测池快照、任何完整回执（包括待上传回执）、SSH 凭据或 GitHub 记录。"
                    )
                    .setNegativeButton("取消", null)
                    .setPositiveButton("确认重置") { _, _ ->
                        isEnabled = false
                        initializationRunning = true
                        probeStatus.text = "正在初始化测速环境：检查残留 sing-box 进程…"
                        appendRuntimeLog("手动初始化开始：先核验并清理异常残留 sing-box 进程，再清理临时文件")
                        ioExecutor.execute {
                            try {
                                val result = ProbeRuntimeInitializer(filesDir).initialize()
                                runOnUiThread {
                                    if (!isFinishing && !isDestroyed) {
                                        probeStatus.text =
                                            "测速环境初始化完成：已终止 ${result.terminatedProcesses} 个残留 sing-box 进程；删除 ${result.deletedFiles} 个临时文件，释放 ${formatBytes(result.deletedBytes)}。\n" +
                                                "进程已确认退出，临时端口已释放；回执和候选快照均已保留。下一次正式测速将创建新任务，从第 1 个节点开始。"
                                        appendRuntimeLog("初始化完成：终止残留进程 ${result.terminatedProcesses} 个；删除 probe 临时文件 ${result.deletedFiles} 个，释放 ${formatBytes(result.deletedBytes)}；本地回执、待上传回执和候选快照保留")
                                        initializationRunning = false
                                        isEnabled = true
                                    }
                                }
                            } catch (error: Exception) {
                                runOnUiThread {
                                    if (!isFinishing && !isDestroyed) {
                                        probeStatus.text = "测速环境初始化失败：${error.message ?: error.javaClass.simpleName}。未确认清理完成，不应开始测速。"
                                        appendRuntimeLog("初始化失败：${android.util.Log.getStackTraceString(error)}")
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
                appendRuntimeLog("开始全新测速任务：严格顺序 TCP → Sing-box 实际代理 → 应用站点（9选3）→ 流媒体（6选1）→ 官方 sing-box Network Quality 检测（最后阶段）；各阶段独立执行，上一阶段通过后才进入下一阶段；从清单第 1 个节点启动；常规并发 $workers；TCP 并发 $tcpWorkers")
                ioExecutor.execute {
                    try {
                        val transport = GitHubReadOnlyTransport(config)
                        val candidate = transport.loadLatestLocalCandidateSnapshot(File(filesDir, "candidate-subscriptions"))
                        appendRuntimeLog("待测池快照已核验：${candidate.candidateCount} 个节点，提交 ${candidate.candidateCommit}")
                        appendRuntimeLog("测速输入已锁定：候选提交 ${candidate.candidateCommit}；节点数 ${candidate.candidateCount}；本地文件 subscription.yaml + manifest.json")
                        val outcome = PhoneProbeEngine(applicationContext, filesDir).run(candidate, workers, tcpWorkers) { progress ->
                            // Persist the two start-of-run markers in the same runtime log window.
                            // Per-node progress remains throttled to avoid flooding the UI.
                            if (progress.startsWith("新测速任务已创建：") ||
                                progress.startsWith("首个实际领取节点已确认：") ||
                                progress.startsWith("阶段开始：") ||
                                progress.startsWith("阶段完成：") ||
                                progress.startsWith("正在测速:Network Quality") ||
                                progress.startsWith("【Network Quality")) {
                                appendRuntimeLog(progress)
                            }
                            // Keep the on-screen status synchronized with each completed node.
                            // The progress line is the live status for the probe screen.
                            // Refresh it for every completed node so concurrent completion
                            // order is visible immediately instead of appearing to jump by 10.
                            val shouldDisplay = true
                            if (shouldDisplay) {
                                runOnUiThread {
                                    if (!isFinishing && !isDestroyed) updateProbeProgress(progress)
                                }
                            }
                        }
                        val message = "正式测速完成：${outcome.tested}/${outcome.total}\n" +
                            "通过：${outcome.passed}，失败：${outcome.tested - outcome.passed}\n" +
                            "回执状态：${outcome.status}\n任务：${outcome.taskId}\n本地回执：${outcome.receiptFile.absolutePath}\n" +
                            "回执已保存；尚未上传。"
                        appendRuntimeLog(message)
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
                        appendRuntimeLog("正式测速失败：$detail")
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
                                appendRuntimeLog("GitHub 回执状态刷新：\n$message")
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
                startActivityForResult(Intent(this@MainActivity, LocalReceiptManagerActivity::class.java), 4108)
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
        if (isFinishing) UploadDiagnostics.logCallsite(filesDir, "FINISH_ACTIVITY")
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

    @Deprecated("Legacy activity result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 4108 && resultCode == RESULT_OK) {
            UploadDiagnostics.logCallsite(filesDir, "CALLBACK_TO_MAIN")
            data?.getStringExtra("receipt_upload_log")?.takeIf { it.isNotBlank() }?.let {
                runtimeLogAppender?.invoke(it.trimEnd())
            }
        }
    }
}
