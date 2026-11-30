package com.baidupcs.rust.settings

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import com.baidupcs.rust.core.CoreBridge
import com.baidupcs.rust.core.CoreCallException
import com.baidupcs.rust.data.AppSettings
import com.baidupcs.rust.data.EncryptionKeyStore
import com.baidupcs.rust.data.MappingStore
import com.baidupcs.rust.data.SettingsStore
import com.baidupcs.rust.ui.BaseActivity
import com.baidupcs.rust.ui.PcsConfirmDialog
import com.baidupcs.rust.ui.PcsMiuixTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.baidupcs.rust.log.Logger
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton

private const val TAG = "EncryptionActivity"

/**
 * 加密管理页：客户端侧加密的**密钥**与**文件名映射**的落盘入口（从系统设置「加密」区进入）。
 *
 * 边界（与 [com.baidupcs.rust.data.EncryptionKeyStore] / [com.baidupcs.rust.data.MappingStore] 的注释一致）：
 * - 这套加密是 BaiduPCS-Rust **自创的客户端侧** AES-256-GCM，与百度网盘官方无关（当前加密文件后缀见
 *   [com.baidupcs.rust.data.EncryptionNaming.ENCRYPTED_EXT]，历史上用过 `.dat`，已改到 `.bin`，两者不互通）；
 * - 密钥（32B Base64）是解密一切加密件的根，走 Android Keystore 加密存储；映射只存文件名/大小，明文 JSON；
 * - 「与原版兼容」体现在**导入/导出**：导出的 `encryption.json` / `mapping.json` 布局逐字段对齐后端
 *   `DecryptBundleExporter` 产物，故手机能采纳后端那台机器导出的密钥+映射，反过来后端/decrypt-cli 也能采纳手机的。
 *
 * Miuix Compose 页面；密钥生成经 [CoreBridge.generateKeyCore]（复用后端同源实现），
 * 是异步调用，用 [pageScope] 切 IO 并防重入。
 */
class EncryptionActivity : BaseActivity() {

    private companion object {
        const val REQ_IMPORT_KEY = 2001
        const val REQ_IMPORT_MAPPING = 2002
        const val REQ_EXPORT_KEY = 2003
        const val REQ_EXPORT_MAPPING = 2004

        val TIME_FMT = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
    }

    private lateinit var keyStore: EncryptionKeyStore
    private lateinit var mappingStore: MappingStore

    private var keyStatus by mutableStateOf("")
    private var keyBackupStatus by mutableStateOf("")
    private var mappingStatus by mutableStateOf("")
    private var busy by mutableStateOf(false)
    private var confirmGenerate by mutableStateOf(false)
    private var confirmClear by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        keyStore = EncryptionKeyStore(this)
        mappingStore = MappingStore(this)
        setContentView(ComposeView(this).apply { setContent { PcsMiuixTheme { Page() } } })
        refreshStatus()
    }

    @Composable
    private fun Page() {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("这里的加密是本 App 自创的客户端侧加密（非百度网盘自带），默认关闭、只给需要的人用。密钥一旦丢失，已加密文件无法恢复。")
            SmallTitle("主密钥")
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(keyStatus)
                    if (keyBackupStatus.isNotBlank()) Text(keyBackupStatus)
                    TextButton(if (busy) "正在生成…" else "生成新密钥", { onGenerateKey() }, enabled = !busy)
                    TextButton("导入 encryption.json（采纳后端导出的密钥）", { pickDocument(REQ_IMPORT_KEY, "*/*") })
                    TextButton("导出 encryption.json（给后端/decrypt-cli 用）", { createDocument(REQ_EXPORT_KEY, "encryption.json") })
                    TextButton("清除密钥", { onClearKey() })
                }
            }
            SmallTitle("文件名映射")
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(mappingStatus)
                    TextButton("导入 mapping.json（后端导出的原名映射）", { pickDocument(REQ_IMPORT_MAPPING, "*/*") })
                    TextButton("导出 mapping.json", { createDocument(REQ_EXPORT_MAPPING, "mapping.json") })
                }
            }
        }
        PcsConfirmDialog(confirmGenerate, "覆盖现有密钥？", "生成新密钥会替换当前密钥。用旧密钥加密的文件若不先导出旧 encryption.json，将无法再解密。确定继续？", "生成", { confirmGenerate = false; generateKey() }, { confirmGenerate = false })
        PcsConfirmDialog(confirmClear, "清除密钥？", "清除后本设备将无法解密任何加密文件（除非重新导入同一把）。映射表不受影响。确定清除？", "清除", { confirmClear = false; clearKey() }, { confirmClear = false })
    }

    // ---------------------------------------------------------------- 状态

    @SuppressLint("SetTextI18n")
    private fun refreshStatus() {
        keyStatus = if (keyStore.hasKey()) {
            val created = keyStore.createdAt()
            "已存在密钥（版本 ${keyStore.keyVersion()}" +
                (if (created > 0) "，创建于 ${TIME_FMT.format(Date(created))}" else "") + "）"
        } else {
            "尚未生成/导入密钥——无法加密上传，也解不开后端加密过的文件"
        }
        keyBackupStatus = renderKeyBackupStatus()
        mappingStatus = "本地已有 ${mappingStore.all().size} 条映射"
    }

    /**
     * 主密钥的**云端备份状态标识**（用户明确要求：私有密钥（即主密钥）也备份到远端，走同样的 zip 存档通道，
     * 且需在加密管理页明确标识）：
     * · 本机无密钥 → 空（无需提醒）；
     * · 备份未开启 → 提示风险（仅本地、换设备会丢）；
     * · 已开启 → 目标 + 上次同步时间，确认主密钥已随存档一同上传。
     */
    @SuppressLint("SetTextI18n")
    private fun renderKeyBackupStatus(): String {
        if (!keyStore.hasKey()) return ""
        val settings = SettingsStore(this).load()
        return when (settings.archiveTarget) {
            AppSettings.ARCHIVE_NONE ->
                "⚠ 云端备份未开启：主密钥仅在本机。换设备/重装前请到「设置 → 备份与恢复」开启备份，或先导出 encryption.json 到安全处。"
            else -> {
                val target = when (settings.archiveTarget) {
                    AppSettings.ARCHIVE_BAIDU -> "百度网盘"
                    AppSettings.ARCHIVE_WEBDAV -> "WebDAV"
                    else -> "远端"
                }
                val lastLine = if (settings.lastArchiveBackupAt > 0) {
                    "上次同步：${TIME_FMT.format(Date(settings.lastArchiveBackupAt))}"
                } else {
                    "尚未同步（请到「设置 → 备份与恢复」点「立即同步」才能把主密钥上传）"
                }
                "☁ 主密钥已列入备份包（与订阅/映射同走一份 zip），目标：$target。$lastLine"
            }
        }
    }

    // ---------------------------------------------------------------- 密钥操作

    /** 生成新密钥：已有则二次确认（覆盖后旧密文将不可解）。成功后落 Keystore。 */
    private fun onGenerateKey() {
        if (busy) return
        if (keyStore.hasKey()) confirmGenerate = true else generateKey()
    }

    private fun generateKey() {
        if (busy) return
        busy = true
        pageScope.launch {
            try {
                val key = CoreBridge.generateKeyCore()
                if (keyStore.saveKey(key, version = 1)) toast("已生成并保存新密钥")
                else toastLong("密钥保存失败（长度校验未通过）")
            } catch (e: Exception) {
                Logger.e(TAG, "主密钥生成失败", e)
                toastLong("生成失败：${readable(e)}")
            } finally {
                busy = false
                refreshStatus()
            }
        }
    }

    private fun onClearKey() {
        if (!keyStore.hasKey()) {
            toast("当前没有密钥")
            return
        }
        confirmClear = true
    }

    private fun clearKey() {
        keyStore.clear()
        refreshStatus()
        toast("已清除密钥")
    }

    // ---------------------------------------------------------------- 导入 / 导出

    private fun pickDocument(requestCode: Int, mime: String) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mime
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, requestCode)
        } catch (e: Exception) {
            Logger.w(TAG, "无法打开文件选择器", e)
            toastLong("无法打开文件选择器：${e.javaClass.simpleName}")
        }
    }

    private fun createDocument(requestCode: Int, suggestedName: String) {
        // 导出前先拦一道：无密钥不必进系统保存页
        if (requestCode == REQ_EXPORT_KEY && !keyStore.hasKey()) {
            toast("还没有密钥，无需导出")
            return
        }
        if (requestCode == REQ_EXPORT_MAPPING && mappingStore.all().isEmpty()) {
            toast("映射表为空，无需导出")
            return
        }
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(Intent.EXTRA_TITLE, suggestedName)
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, requestCode)
        } catch (e: Exception) {
            Logger.w(TAG, "无法打开保存对话框", e)
            toastLong("无法打开保存对话框：${e.javaClass.simpleName}")
        }
    }

    @Deprecated("工程未引入 androidx.activity，暂用经典 onActivityResult 回调")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQ_IMPORT_KEY -> runCatching { readText(uri) }
                .onSuccess {
                    if (keyStore.importEncryptionJson(it)) {
                        toast("已导入密钥（版本 ${keyStore.keyVersion()}）")
                    } else {
                        toastLong("导入失败：文件不是有效的 encryption.json 或密钥长度非法")
                    }
                    refreshStatus()
                }
                .onFailure { Logger.w(TAG, "导入：读取加密文件失败", it); toastLong("读取失败：${it.message}") }

            REQ_IMPORT_MAPPING -> runCatching { readText(uri) }
                .onSuccess {
                    val n = mappingStore.importMappingJson(it)
                    toast(if (n > 0) "已导入 $n 条映射" else "未从文件解析出映射记录")
                    refreshStatus()
                }
                .onFailure { Logger.w(TAG, "导入：读取加密文件失败", it); toastLong("读取失败：${it.message}") }

            REQ_EXPORT_KEY -> {
                val json = keyStore.exportEncryptionJson()
                if (json == null) {
                    toast("还没有密钥")
                    return
                }
                writeText(uri, json).onFailure { Logger.w(TAG, "导出失败", it); toastLong("导出失败：${it.message}") }
                    .onSuccess { toast("已导出 encryption.json") }
            }

            REQ_EXPORT_MAPPING ->
                writeText(uri, mappingStore.exportMappingJson())
                    .onFailure { Logger.w(TAG, "导出失败", it); toastLong("导出失败：${it.message}") }
                    .onSuccess { toast("已导出 mapping.json") }
        }
    }

    /** 读 SAF 文档全文（UTF-8）。导入体量小（JSON），直接读串。 */
    private fun readText(uri: Uri): String =
        contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
            ?: error("无法打开读取流")

    /** 写 SAF 文档全文（UTF-8）。返回 Result 供调用方提示。 */
    private fun writeText(uri: Uri, text: String): Result<Unit> = runCatching {
        contentResolver.openOutputStream(uri)?.use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
        } ?: error("无法打开写入流")
    }

    private fun readable(e: Exception): String =
        (e as? CoreCallException)?.message ?: e.message ?: e.javaClass.simpleName

    // ---------------------------------------------------------------- 小工具

}
