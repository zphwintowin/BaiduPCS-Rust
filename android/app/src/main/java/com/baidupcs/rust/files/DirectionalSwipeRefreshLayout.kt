package com.baidupcs.rust.files

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import kotlin.math.abs

/** Decide the gesture axis before allowing pull-to-refresh to intercept a pager swipe. */
internal class DirectionalSwipeRefreshLayout(context: Context, attrs: AttributeSet? = null) :
    SwipeRefreshLayout(context, attrs) {
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var startX = 0f
    private var startY = 0f
    private var horizontal = false
    private var decided = false

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.x
                startY = event.y
                horizontal = false
                decided = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (!decided) {
                    val dx = abs(event.x - startX)
                    val dy = abs(event.y - startY)
                    if (dx > slop || dy > slop) {
                        horizontal = dx > dy
                        decided = true
                    }
                }
                if (horizontal) return false
            }
        }
        return super.onInterceptTouchEvent(event)
    }
}
