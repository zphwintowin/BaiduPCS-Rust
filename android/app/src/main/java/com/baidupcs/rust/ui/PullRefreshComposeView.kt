package com.baidupcs.rust.ui

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.ComposeView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout

/** Shared Android pull-to-refresh host for Compose screens. */
class PullRefreshComposeView(context: Context) : SwipeRefreshLayout(context) {
    private val composeView = ComposeView(context)

    var onRefresh: (() -> Unit)? = null

    init {
        setOnRefreshListener {
            val action = onRefresh
            if (action == null) isRefreshing = false else action()
        }
        addView(
            composeView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )
    }

    fun setComposeContent(content: @Composable () -> Unit) {
        composeView.setContent(content)
    }
}
