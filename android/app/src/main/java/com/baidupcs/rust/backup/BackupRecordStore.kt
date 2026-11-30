package com.baidupcs.rust.backup

import android.content.Context

/**
 * **已备份台账**——远端目录的本地**快路缓存**（不是真相）。
 *
 * 存 `SharedPreferences` 的 StringSet，键 = [BackupItem.stableKey]（约定含源 kind 前缀，如
 * `"media:123:1730000000:20480"`），跨源天然隔离。[BackupEngine] 用它统计已确认备份的媒体，并在全量镜像同步时
 * 清除过期 key。它不是跳过云端检查的唯一依据：本轮涉及的云端目录会先做清单核对；同名同大小的文件视为云端已存在，
 * 同名异大小按镜像规则覆盖。台账丢失（清数据、换机、手动改配置）不会导致盲目重传，仍会核对云端目录。
 *
 * 媒体变更、云端缺失或全量扫描确认源已删除时会清理对应键；映射与台账只保留仍有效的源云关系。
 */

class BackupRecordStore(context: Context) {

    private companion object {
        const val PREFS = "backup_records"
        const val KEY_SET = "backed_up_keys"
    }

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun keys(): Set<String> = prefs.getStringSet(KEY_SET, emptySet()) ?: emptySet()

    /** 该待备份项是否已备份过（增量去重判定）。 */
    fun contains(stableKey: String): Boolean = keys().contains(stableKey)

    /** 记一笔已备份（提交成功后调）。 */
    fun add(stableKey: String) {
        val set = keys().toMutableSet()
        if (set.add(stableKey)) {
            prefs.edit().putStringSet(KEY_SET, set).apply()
        }
    }

    /** 从本地源扫描确认该媒体已删除后移除缓存键；远端镜像删除由引擎先完成。 */
    fun remove(stableKey: String) {
        val set = keys().toMutableSet()
        if (set.remove(stableKey)) prefs.edit().putStringSet(KEY_SET, set).apply()
    }

    /** 已备份总数。 */
    fun count(): Int = keys().size

    /** 某源类型（按 kind 前缀，如 `"media:"`）已备份数，供状态区分类展示。 */
    fun countByKindPrefix(prefix: String): Int = keys().count { it.startsWith(prefix) }

    /** 台账快照，仅供全量镜像删除识别本应用曾备份的远端文件。 */
    fun keysByKindPrefix(prefix: String): Set<String> = keys().filterTo(HashSet()) { it.startsWith(prefix) }

    /** Full source scan makes keys outside the current source set stale and safe to remove. */
    fun retainKindKeys(prefix: String, keep: Set<String>) {
        val set = keys().toMutableSet()
        if (set.removeAll { it.startsWith(prefix) && it !in keep }) {
            prefs.edit().putStringSet(KEY_SET, set).apply()
        }
    }
}
