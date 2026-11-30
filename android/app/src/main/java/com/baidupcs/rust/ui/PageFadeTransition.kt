package com.baidupcs.rust.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Shared timing for page changes, including tabs, directory contents, and Activity fades. */
object PageTransitionSpec {
    const val DURATION_MS = 200
    const val HALF_DURATION_MS = DURATION_MS / 2
}

/** Reusable fade-out → content swap → fade-in transition for stateful pages. */
class PageFadeTransition internal constructor(
    private val frameClock: MonotonicFrameClock,
) {
    internal val alpha = Animatable(1f)

    suspend fun swap(contentChange: () -> Unit) {
        withContext(frameClock) {
            try {
                alpha.animateTo(0f, tween(PageTransitionSpec.HALF_DURATION_MS, easing = LinearEasing))
                contentChange()
                alpha.animateTo(1f, tween(PageTransitionSpec.HALF_DURATION_MS, easing = LinearEasing))
            } finally {
                withContext(NonCancellable) { alpha.snapTo(1f) }
            }
        }
    }
}

@Composable
fun rememberPageFadeTransition(): PageFadeTransition {
    val frameClock = rememberCoroutineScope().coroutineContext[MonotonicFrameClock]
        ?: error("Compose MonotonicFrameClock is unavailable")
    return remember(frameClock) { PageFadeTransition(frameClock) }
}

@Composable
fun PageFadeContainer(
    transition: PageFadeTransition,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        modifier.graphicsLayer { alpha = transition.alpha.value },
        content = content,
    )
}
