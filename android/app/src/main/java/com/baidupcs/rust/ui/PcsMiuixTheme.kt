package com.baidupcs.rust.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.rememberNavigationEventDispatcherOwner
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Single app-wide Miuix theme entry. Screens should use this wrapper instead of selecting theme locally. */
@Composable
fun PcsMiuixTheme(content: @Composable () -> Unit) {
    val navigationEventDispatcherOwner = rememberNavigationEventDispatcherOwner(parent = null)
    CompositionLocalProvider(
        LocalNavigationEventDispatcherOwner provides navigationEventDispatcherOwner,
    ) {
        MiuixTheme(content = content)
    }
}

