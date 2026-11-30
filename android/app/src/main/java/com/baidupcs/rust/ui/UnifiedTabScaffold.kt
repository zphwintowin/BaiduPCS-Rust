package com.baidupcs.rust.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.rememberNestedScrollInteropConnection
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.TextButton

/** Shared tab header and transition container, used to keep screen switching consistent. */
@Composable
fun <T> UnifiedTabScaffold(
    tabs: List<T>,
    selectedTab: T,
    onTabSelected: (T) -> Unit,
    tabTitle: (T) -> String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.(T) -> Unit,
) {
    var displayedTab by remember { mutableStateOf(selectedTab) }
    val fadeTransition = rememberPageFadeTransition()
    LaunchedEffect(selectedTab) {
        if (displayedTab != selectedTab) {
            fadeTransition.swap { displayedTab = selectedTab }
        }
    }

    Column(
        modifier
            .nestedScroll(rememberNestedScrollInteropConnection()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(Modifier.fillMaxWidth()) {
            tabs.forEach { tab ->
                TextButton(
                    if (tab == selectedTab) "• ${tabTitle(tab)}" else tabTitle(tab),
                    { onTabSelected(tab) },
                    modifier = Modifier.weight(1f),
                )
            }
        }

        PageFadeContainer(fadeTransition, Modifier.weight(1f)) {
            Column(
                Modifier.fillMaxSize().padding(bottom = 2.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                content(displayedTab)
            }
        }
    }
}
