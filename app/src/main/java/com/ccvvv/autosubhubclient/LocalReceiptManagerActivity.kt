package com.ccvvv.autosubhubclient

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.ccvvv.autosubhubclient.backend.BackendConfig
import com.ccvvv.autosubhubclient.backend.GitHubReadOnlyTransport
import com.ccvvv.autosubhubclient.backend.SshReceiptUploader
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.util.concurrent.Executors

class LocalReceiptManagerActivity : Activity() {
    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var list: LinearLayout
    private var pendingExportDir: File? = null
    private val uploadLogs = StringBuilder()
    private val uploadDiagnosticFile get() = File(filesDir, "receipt-upload-diagnostic.log")
    private val diagnosticView by lazy {
        TextView(this).apply {
            textSize = 12f
            setPadding(0, 12, 0, 12)
        }
    }

    private fun appendPersistentDiagnostic(message: String) {
        synchronized(uploadDiagnosticLock) {
            uploadDiagnosticFile.appendText("${System.currentTimeMillis()} $message\n", Charsets.UTF_8)
        }
    }

    private fun recordUploadLog(message: String) {
        uploadLogs.append(message).append('\n')
        setResult(RESULT_OK, Intent().putExtra("receipt_upload_log", uploadLogs.toString()))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 24, 24, 24) }
        root.addView(TextView(this).apply { text = "本地回执管理"; textSize = 22f })
        root.addView(TextView(this).apply {
            text = "逐份选择操作。删除只影响本机；上传成功后仍保留，直到云端处理完成。"
            textSize = 14f
        })
        root.addView(Button(this).apply { text = "刷新列表"; setOnClickListener { render() } })
        root.addView(Button(this).apply {
            text = "查看上次上传诊断"
            setOnClickListener {
                diagnosticView.text = if (uploadDiagnosticFile.isFile) {
                    uploadDiagnosticFile.readText(Charsets.UTF_8).takeLast(20000)
                } else "暂无持久化上传诊断记录。"
            }
        })
        root.addView(diagnosticView)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            addView(list, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        render()
    }

    private fun render() {
        list.removeAllViews()
        val dirs = File(filesDir, "receipts").listFiles()
            ?.filter { it.isDirectory && File(it, "receipt.json").isFile }
            ?.sortedByDescending { it.lastModified() }.orEmpty()
        if (dirs.isEmpty()) {
            list.addView(TextView(this).apply { text = "没有本地回执。" })
            return
        }
        dirs.forEach { dir ->
            val receipt = File(dir, "receipt.json")
            val candidate = File(dir, "receipt.candidate.yaml")
            val manifest = File(dir, "receipt.manifest.json")
            val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 20, 0, 20) }
            card.addView(TextView(this).apply {
                text = "任务：${dir.name}\n回执：${receipt.length()} 字节\n快照文件：${if (candidate.isFile && manifest.isFile) "齐全" else "缺失"}"
                textSize = 14f
            })
            card.addView(Button(this).apply {
                text = "导出完整回执（ZIP）"
                setOnClickListener {
                    val required = listOf(receipt, candidate, manifest)
                    val missing = required.filterNot { it.isFile }
                    if (missing.isNotEmpty()) {
                        Toast.makeText(this@LocalReceiptManagerActivity, "导出失败：缺少 " + missing.joinToString { it.name }, Toast.LENGTH_LONG).show()
                        return@setOnClickListener
                    }
                    pendingExportDir = dir
                    val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "application/zip"
                        putExtra(Intent.EXTRA_TITLE, "autosubhub-receipt-${dir.name}.zip")
                    }
                    startActivityForResult(intent, REQUEST_EXPORT_RECEIPT)
                }
            })
            card.addView(Button(this).apply {
                text = "上传此回执（SSH）"
                setOnClickListener {
                    isEnabled = false
                    executor.execute {
                        try {
                            val config = BackendConfig(repositoryUrl = getSharedPreferences("client_settings", MODE_PRIVATE)
                                .getString("backend_url", "https://github.com/ccvvv/AutoSubHub")!!)
                            val uploadResult = SshReceiptUploader(config, filesDir) { message ->
                                appendPersistentDiagnostic(message)
                            }.upload(receipt)
                            runOnUiThread {
                                val timingSummary = uploadResult.stageTimingsMs.entries.joinToString("\n") {
                                    "${it.key}：${it.value}ms"
                                }
                                if (uploadResult.disposition == SshReceiptUploader.UploadDisposition.ALREADY_EXISTS) {
                                    recordUploadLog("回执已存在，无需重复上传：${uploadResult.receiptId}\n远端提交：${uploadResult.commit}\n本次未执行 SSH push\n检查耗时：${uploadResult.totalMs}ms（${uploadResult.totalMs / 1000.0}s）\n$timingSummary\n云端处理状态：请通过「核验 GitHub 状态」单独确认")
                                    Toast.makeText(
                                        this@LocalReceiptManagerActivity,
                                        "回执已存在，无需重复上传。未执行 SSH push。",
                                        Toast.LENGTH_LONG
                                    ).show()
                                } else {
                                    recordUploadLog("回执上传成功：${uploadResult.receiptId}\n提交：${uploadResult.commit}\n总耗时：${uploadResult.totalMs}ms（${uploadResult.totalMs / 1000.0}s）\n$timingSummary\n云端处理状态：等待处理")
                                    Toast.makeText(
                                        this@LocalReceiptManagerActivity,
                                        "上传成功；本地保留，等待云端处理。总耗时 ${uploadResult.totalMs}ms\n$timingSummary",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                                render()
                            }
                        } catch (e: Exception) {
                            runOnUiThread {
                                recordUploadLog("回执上传失败：${e.message ?: e.javaClass.simpleName}")
                                Toast.makeText(this@LocalReceiptManagerActivity, "上传失败：${e.message}", Toast.LENGTH_LONG).show()
                                isEnabled = true
                            }
                        }
                    }
                }
            })
            card.addView(Button(this).apply {
                text = "删除此回执及关联快照（仅本机）"
                setOnClickListener {
                    val removed = dir.deleteRecursively()
                    Toast.makeText(this@LocalReceiptManagerActivity, if (removed) "已删除本地任务文件" else "删除失败，文件仍保留", Toast.LENGTH_LONG).show()
                    render()
                }
            })
            card.addView(Button(this).apply {
                text = "核验 GitHub 状态"
                setOnClickListener {
                    isEnabled = false
                    executor.execute {
                        val result = runCatching {
                            val config = BackendConfig(repositoryUrl = getSharedPreferences("client_settings", MODE_PRIVATE)
                                .getString("backend_url", "https://github.com/ccvvv/AutoSubHub")!!)
                            GitHubReadOnlyTransport(config).inspectLocalReceipt(receipt)
                        }
                        runOnUiThread {
                            val status = result.getOrNull()
                            Toast.makeText(this@LocalReceiptManagerActivity,
                                status?.let { "${it.status}；verified=${it.verified}；${it.detail}" } ?: "核验失败：${result.exceptionOrNull()?.message}",
                                Toast.LENGTH_LONG).show()
                            isEnabled = true
                        }
                    }
                }
            })
            list.addView(card)
            list.addView(TextView(this).apply { text = "────────────────────" })
        }
    }

    @Deprecated("Use Activity Result APIs when modernizing this screen")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_EXPORT_RECEIPT) return
        val dir = pendingExportDir
        pendingExportDir = null
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null || dir == null) return
        executor.execute {
            val result = runCatching {
                val entries = listOf("receipt.json", "receipt.manifest.json", "receipt.candidate.yaml")
                contentResolver.openOutputStream(uri, "w")?.use { output ->
                    ZipOutputStream(output).use { zip ->
                        entries.forEach { name ->
                            val source = File(dir, name)
                            check(source.isFile) { "导出期间文件缺失：$name" }
                            zip.putNextEntry(ZipEntry(name))
                            source.inputStream().use { input -> input.copyTo(zip) }
                            zip.closeEntry()
                        }
                    }
                } ?: error("无法打开目标文件")
            }
            runOnUiThread {
                Toast.makeText(
                    this@LocalReceiptManagerActivity,
                    if (result.isSuccess) "回执 ZIP 导出成功；本地原始文件和上传状态未改变" else "导出失败：" + (result.exceptionOrNull()?.message ?: "未知错误"),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    override fun onDestroy() {
        // Do not interrupt an in-flight SSH push merely because this screen is destroyed.
        // This is not an automatic retry/resume mechanism; the current operation is allowed to finish.
        executor.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_EXPORT_RECEIPT = 4107
        private val uploadDiagnosticLock = Any()
    }
}
