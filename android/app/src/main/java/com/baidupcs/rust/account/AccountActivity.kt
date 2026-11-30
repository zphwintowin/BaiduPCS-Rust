package com.baidupcs.rust.account

import android.content.Intent
import android.os.Bundle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import com.baidupcs.rust.core.CoreBridge
import com.baidupcs.rust.data.BaiduCredentials
import com.baidupcs.rust.data.CredentialsStore
import com.baidupcs.rust.login.LoginActivity
import com.baidupcs.rust.ui.BaseActivity
import com.baidupcs.rust.ui.PcsMiuixTheme
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.window.WindowDialog

/** Multi-account manager. The page and its controls use the app-wide Miuix theme. */
class AccountActivity : BaseActivity() {

    private lateinit var store: CredentialsStore

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = CredentialsStore(this)
        setContentView(ComposeView(this).apply {
            setContent { PcsMiuixTheme { AccountPage() } }
        })
    }

    @Composable
    private fun AccountPage() {
        val scope = rememberCoroutineScope()
        var accounts by remember { mutableStateOf(store.listAccounts()) }
        var activeBduss by remember { mutableStateOf(store.activeBduss()) }
        var refreshing by remember { mutableStateOf(false) }
        var removeTarget by remember { mutableStateOf<BaiduCredentials?>(null) }

        fun refreshAll() {
            if (refreshing) return
            val snapshot = accounts
            if (snapshot.isEmpty()) return
            refreshing = true
            scope.launch {
                snapshot.forEach { account ->
                    runCatching {
                        val info = CoreBridge.verifyLoginCore(account)
                        store.save(account.copy(uid = info.uid, vipType = info.vipType, username = info.username))
                    }
                }
                accounts = store.listAccounts()
                activeBduss = store.activeBduss()
                refreshing = false
            }
        }

        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("账号管理", Modifier.padding(start = 8.dp, top = 8.dp, bottom = 4.dp))
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(if (refreshing) "共 ${accounts.size} 个账号（正在校验状态…）" else "共 ${accounts.size} 个账号")
                    Text("点「设为当前」切换活跃账号；其它页面的操作都会立即跟随当前账号。在跑/暂停的任务仍归属发起时的账号。")
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton("添加账号", {
                            startActivity(Intent(this@AccountActivity, LoginActivity::class.java).putExtra(LoginActivity.EXTRA_ADD_ACCOUNT, true))
                        })
                        TextButton(if (refreshing) "正在刷新…" else "刷新状态", { refreshAll() })
                    }
                }
            }

            if (accounts.isEmpty()) {
                Card(Modifier.fillMaxWidth()) {
                    Text("暂无已登录账号，点上方「添加账号」登录。", Modifier.padding(16.dp))
                }
            } else {
                SmallTitle("已登录账号")
                accounts.forEach { account ->
                    val isActive = account.bduss == activeBduss
                    val name = account.username?.takeIf(String::isNotEmpty) ?: "账号 ${mask(account.bduss)}"
                    val tier = when (account.vipType) { 2 -> "SVIP"; 1 -> "VIP"; else -> "普通用户" }
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(if (isActive) "$name · $tier · 当前账号" else "$name · $tier")
                            Text("BDUSS ${mask(account.bduss)} · UID ${if (account.uid != 0L) account.uid.toString() else "未获取"}")
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (!isActive) TextButton("设为当前", {
                                    if (store.setActive(account.bduss)) {
                                        activeBduss = store.activeBduss()
                                        toast("已切换为：${account.username?.takeIf(String::isNotEmpty) ?: mask(account.bduss)}")
                                    } else {
                                        accounts = store.listAccounts()
                                        toast("该账号已被移除")
                                    }
                                })
                                TextButton("移除", { removeTarget = account })
                            }
                        }
                    }
                }
            }
        }

        val target = removeTarget
        WindowDialog(
            show = target != null,
            title = "移除账号",
            summary = target?.let {
                val name = it.username?.takeIf(String::isNotEmpty) ?: "账号 ${mask(it.bduss)}"
                "确定移除「$name」？该账号的凭证将被删除；归属于它的在跑/暂停任务之后无法续传。"
            },
            onDismissRequest = { removeTarget = null },
        ) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.End) {
                TextButton("返回", { removeTarget = null })
                TextButton("移除", {
                    target?.let {
                        store.removeAccount(it.bduss)
                        accounts = store.listAccounts()
                        activeBduss = store.activeBduss()
                    }
                    removeTarget = null
                })
            }
        }
    }

    /** Credential masking: expose only a short prefix and suffix. */
    private fun mask(value: String): String =
        if (value.length <= 10) "${value.take(3)}***" else "${value.take(6)}…${value.takeLast(4)}"
}
