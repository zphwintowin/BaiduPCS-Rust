package com.baidupcs.rust.data

import android.content.Context
import com.baidupcs.rust.archive.ArchiveZip

/**
 * 存档备份/恢复的「内容汇聚」（§模块 B2）：把本机的**有价值数据**汇成一份分件包 [ArchiveZip.Bundle]，
 * 供 [ArchiveZip] 打包（设了口令则加密数据分件）后上传。
 *
 * 汇聚内容 = 分享订阅表（[ShareSubscriptionStore] 导出）+ 加密映射（[MappingStore] 导出）+ 主密钥
 * （[EncryptionKeyStore] 导出，仅本机有密钥时内联）。**不含** [AppSettings] 的备份配置本身（避免自引用：存档目标/目录名/
 * WebDAV 参数由用户在新设备手动重配，密钥/订阅/映射才是需要迁移的数据）。
 *
 * 只负责各 store 与分件文本的汇聚/分发；zip 打包/解包见 [ArchiveZip]，传输见 [com.baidupcs.rust.archive.ArchiveBackend]。
 */
class ArchiveStore(context: Context) {

    private companion object {
        const val TAG = "ArchiveStore"
    }

    private val app = context.applicationContext
    private val subStore = ShareSubscriptionStore(app)
    private val mappingStore = MappingStore(app)
    private val keyStore = EncryptionKeyStore(app)
    private val syncIndexStore = ShareSyncIndexStore(app)

    /**
     * 汇聚当前有价值数据为分件包。订阅/映射/同步索引恒导出；主密钥仅在已存在时内联（无密钥则 encryption 分件为 null）。
     */
    fun buildBundle(): ArchiveZip.Bundle = ArchiveZip.Bundle(
        subscriptions = subStore.exportJsonString(),
        mapping = mappingStore.exportMappingJson(),
        encryption = keyStore.exportEncryptionJson(),
        syncIndex = syncIndexStore.exportJsonString(),
    )

    /**
     * 把分件包**合并**回各 store（非破坏，§模块 B 全量同步的落地）：
     * - 订阅：[ShareSubscriptionStore.mergeJsonString] 新者胜 + 并集（不传播删除）；
     * - 映射：[MappingStore.importMappingJson] 按加密名并集；
     * - 同步索引：[ShareSyncIndexStore.mergeJsonString] 只增不减（同 (订阅, 相对路径) 更完整的一条胜出）；
     * - 主密钥：**仅在本机尚无密钥时**采纳（[EncryptionKeyStore.importEncryptionJson]）——不覆盖已有密钥。
     * 返回各段计数供确认框展示。
     */
    fun restoreBundle(bundle: ArchiveZip.Bundle): RestoreReport {
        val merge = subStore.mergeJsonString(bundle.subscriptions)
        val mapCount = mappingStore.importMappingJson(bundle.mapping)
        val syncMerge = syncIndexStore.mergeJsonString(bundle.syncIndex)
        val hadKey = keyStore.hasKey()
        val keyRestored = if (!hadKey) {
            bundle.encryption?.let { keyStore.importEncryptionJson(it) } ?: false
        } else {
            false
        }
        return RestoreReport(
            subsAdded = merge.added, subsUpdated = merge.updated, mappings = mapCount,
            syncAdded = syncMerge.added, syncUpdated = syncMerge.updated,
            keyRestored = keyRestored, keySkipped = hadKey, keyInArchive = bundle.encryption != null,
        )
    }

    /** 一次合并/恢复的结果计数 */
    data class RestoreReport(
        /** 云端独有、新增到本机的订阅条数 */
        val subsAdded: Int,
        /** 同 id 云端更新、以云端覆盖本机的订阅条数 */
        val subsUpdated: Int,
        /** 导入（新增/更新）的映射条数 */
        val mappings: Int,
        /** 同步索引里新增的条目数 */
        val syncAdded: Int = 0,
        /** 同步索引里被更完整版本覆盖的条目数 */
        val syncUpdated: Int = 0,
        /** 是否采纳了备份里的主密钥（本机已有密钥时为 false） */
        val keyRestored: Boolean,
        /** 本机是否已有主密钥因而跳过密钥恢复 */
        val keySkipped: Boolean,
        /** 该存档包内是否含主密钥分件（供提示区分“云端就没备”与“本机已有不覆盖”） */
        val keyInArchive: Boolean = false,
        /** 解析/结构错误文案（非空表示失败） */
        val error: String? = null,
    )
}
