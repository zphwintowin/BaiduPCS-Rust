package com.baidupcs.rust.ui

import android.content.Context
import android.os.Build
import android.view.View
import android.view.WindowInsets
import android.widget.FrameLayout

/**
 * Stable root for edge-to-edge pages. Insets belong to this ViewGroup so a root ComposeView
 * cannot replace the insets listener while installing its own Compose window handling.
 */
internal class SystemBarInsetsHost(
    context: Context,
    content: View,
) : FrameLayout(context) {
    private var applyHorizontalInsets = true
    private val baseLeft = paddingLeft
    private val baseTop = paddingTop
    private val baseRight = paddingRight
    private val baseBottom = paddingBottom

    fun setHorizontalInsetsEnabled(enabled: Boolean) {
        if (applyHorizontalInsets == enabled) return
        applyHorizontalInsets = enabled
        requestApplyInsets()
    }

    init {
        addView(
            content,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )
        setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
                )
                view.setPadding(
                    baseLeft + if (applyHorizontalInsets) bars.left else 0,
                    baseTop + bars.top,
                    baseRight + if (applyHorizontalInsets) bars.right else 0,
                    baseBottom + bars.bottom,
                )
            } else {
                @Suppress("DEPRECATION")
                val left = insets.systemWindowInsetLeft
                @Suppress("DEPRECATION")
                val top = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                val right = insets.systemWindowInsetRight
                @Suppress("DEPRECATION")
                val bottom = insets.systemWindowInsetBottom
                view.setPadding(
                    baseLeft + if (applyHorizontalInsets) left else 0,
                    baseTop + top,
                    baseRight + if (applyHorizontalInsets) right else 0,
                    baseBottom + bottom,
                )
            }
            // Let Compose and child views observe the original insets for IME and gesture logic.
            insets
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        requestApplyInsets()
    }

}
