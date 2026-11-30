package com.baidupcs.rust.backup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import com.baidupcs.rust.ui.PcsConfirmDialog
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.Text

/** Miuix 相册选择弹窗。全部选择为空集，不选全部时必须至少保留一个相册。 */
@Composable
internal fun AlbumChooseDialog(
    show: Boolean,
    albums: List<MediaStoreSource.Album>,
    currentAll: Boolean,
    currentSelected: Set<Long>,
    onDismiss: () -> Unit,
    onInvalidSelection: () -> Unit,
    onConfirm: (all: Boolean, ids: Set<Long>) -> Unit,
) {
    var all by remember(show, albums) { mutableStateOf(currentAll) }
    var selected by remember(show, albums) { mutableStateOf(currentSelected) }

    PcsConfirmDialog(
        show = show,
        title = "选择要备份的相册",
        message = "勾选需要备份的相册；选择全部相册表示不限定范围。",
        confirmLabel = "确定",
        onConfirm = {
            if (!all && selected.isEmpty()) {
                onInvalidSelection()
            } else {
                onConfirm(all, if (all) emptySet() else selected)
            }
        },
        onDismiss = onDismiss,
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("全部相册（不限定）", Modifier.weight(1f).padding(vertical = 8.dp))
                    Checkbox(
                        state = if (all) ToggleableState.On else ToggleableState.Off,
                        onClick = {
                            all = !all
                            if (all) selected = emptySet()
                        },
                    )
                }
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                    items(albums, key = { it.bucketId }) { album ->
                        val checked = all || album.bucketId in selected
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("${album.name}（${album.count}）", Modifier.weight(1f).padding(vertical = 8.dp))
                            Checkbox(
                                state = if (checked) ToggleableState.On else ToggleableState.Off,
                                onClick = {
                                    if (!all) {
                                        selected = if (checked) selected - album.bucketId else selected + album.bucketId
                                    }
                                },
                            )
                        }
                    }
                }
            }
        },
    )
}
