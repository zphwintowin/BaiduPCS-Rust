package com.baidupcs.rust.backup

import com.baidupcs.rust.data.BaiduCredentials
import com.baidupcs.rust.data.CredentialsStore
import com.baidupcs.rust.ui.BaseActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 旧版「对齐网盘 App 备份目录」交互的辅助器：让调用方把本 App 与百度网盘 App 的相册备份
 * **共用一个目录 + 一套子目录结构**。当前备份设置页采用只读机型目录展示，不再调用本辅助器。
 *
 * 为什么两件事必须一起做（详见 [BaiduAlbumDir] 的核对记录）：只把目录对齐而结构不同，等于把照片
 * 写到对方看不见的另一套子目录里，两个客户端会互相重复上传；只对齐结构而目录不同同理。
 *
 * 流程：读网盘根目录 → 按本机型号认领 `来自：<型号>` → 读该目录已有子目录形态反推分组档位 →
 * 回调 [onAligned] 交给页面回填并立即落盘（对齐不逼用户再点「保存」）。
 * 认不到型号目录时问一句「直接用约定路径 / 从根目录手挑 / 取消」——不给用户静默改配置。
 */
class BaiduDirAligner(
    private val activity: BaseActivity,
    private val onAligned: (path: String, groupBy: String) -> Unit,
) {

    /** 入口：点按钮后调用。未登录 / 读不到根目录 / 认不到型号目录，各有明确出路。 */
    fun align() {
        val cred = CredentialsStore(activity).load()
        if (cred == null) {
            activity.toastLong("未登录：请先回首页完成登录")
            return
        }
        activity.pageScope.launch {
            val dirs = withContext(Dispatchers.IO) { BaiduAlbumDir.listRootDirs(cred) }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            if (dirs.isEmpty()) {
                activity.toastLong("读不到网盘根目录（网络或登录态异常），请稍后重试或手动填写路径")
                return@launch
            }
            val model = BaiduAlbumDir.localModelName()
            val hit = BaiduAlbumDir.matchDeviceDir(dirs, model)
            if (hit != null) {
                apply("/${hit.trim()}", cred)
            } else {
                offerDefaultDirOrPick(cred, dirs, model)
            }
        }
    }

    /** 探测该路径已有的子目录形态并回填；探测失败不阻断（默认用「还原本机目录」） */
    private fun apply(path: String, cred: BaiduCredentials, forceMirror: Boolean = false) {
        activity.pageScope.launch {
            val detected = withContext(Dispatchers.IO) { BaiduAlbumDir.detectGroupBy(cred, path) }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            val groupBy = if (forceMirror && detected == BackupConfig.GROUP_NONE) {
                BackupConfig.GROUP_MIRROR
            } else {
                detected
            }
            onAligned(path, groupBy)
        }
    }

    /**
     * 根目录里没有认领到目录时的两条路：用约定路径 `/来自：<型号>`（首次上传自动建），或从已有根目录里手挑。
     * 型号未知（极少数 ROM）时只剩"手挑"。
     */
    private fun offerDefaultDirOrPick(cred: BaiduCredentials, dirs: List<String>, model: String) {
        val defaultDir = BaiduAlbumDir.defaultTargetDir()
        if (defaultDir.isEmpty()) {
            showRootDirPicker(cred, dirs, model)
            return
        }
        activity.showMiuixPrompt(
            title = "没找到网盘里的备份目录",
            message =
                "百度网盘 App 的相册备份写在「${BaiduAlbumDir.DEVICE_DIR_PREFIX}$model」下，" +
                    "但根目录里没有它（可能对方还没上传过）。\n\n" +
                    "直接用 $defaultDir 即可：首次上传会自动把目录建出来。",
            actions = listOf(
                "用 $defaultDir" to {
                // 目录不存在 → detectGroupBy 必然返回 NONE，此时强制 mirror（对方的结构约定）
                apply(defaultDir, cred, forceMirror = true)
                },
                "从列表选" to {
                showRootDirPicker(cred, dirs, model)
                },
                "取消" to {},
            ),
        )
    }

    /** 型号对不上时的手动兜底：列出根目录下的目录名让用户指认（选中后再探测其子目录结构）。 */
    private fun showRootDirPicker(cred: BaiduCredentials, dirs: List<String>, model: String) {
        val hint = if (model.isEmpty()) {
            "本机型号未知：请在根目录里找百度网盘 App 的相册备份目录（一般形如「来自：机型」）。"
        } else {
            "根目录里没有名为「${BaiduAlbumDir.DEVICE_DIR_PREFIX}$model」的目录。" +
                "百度网盘 App 的相册备份目录一般以「${BaiduAlbumDir.DEVICE_DIR_PREFIX}机型」命名，请手动指认。"
        }
        activity.showMiuixPrompt(
            title = "选择网盘的备份目录",
            message = hint,
            actions = dirs.map { dir -> dir to { apply("/$dir", cred) } } + ("取消" to {}),
        )
    }
}
