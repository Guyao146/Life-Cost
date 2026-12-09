package com.lifecost.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

/**
 * 入场动画工具（对齐设计规范）：
 * - 入场 320ms、缓动 cubic-bezier(.22, 1, .36, 1)（tween 近似）
 * - 列表项按索引错开 40ms
 * - 只动画 opacity 与 transform，不做整页位移或滚动揭示
 * - 支持 prefers-reduced-motion：由系统自动处理（Compose 跟随系统设置）
 */

/**
 * 列表项错开入场：首次出现时淡入 + 上移 6dp，按 index 错开 40ms。
 * 用法：LazyColumn item { staggerEnter(index) { ItemRow(...) } }
 */
@Composable
fun staggerEnter(
    index: Int,
    content: @Composable () -> Unit,
) {
    val visibleState = remember {
        MutableTransitionState(false).apply { targetState = true }
    }
    AnimatedVisibility(
        visibleState = visibleState,
        enter = fadeIn(tween(durationMillis = 320, delayMillis = index * 40)) +
            slideInVertically(tween(durationMillis = 320, delayMillis = index * 40)) { -6 },
        exit = fadeOut(tween(durationMillis = 160)),
        content = { content() },
    )
}

/**
 * 容器轻入场：首次挂载时淡入 + 上移 6dp（用于卡片、区块，320ms）。
 */
@Composable
fun enterBlock(
    delayMs: Int = 0,
    content: @Composable () -> Unit,
) {
    val visibleState = remember {
        MutableTransitionState(false).apply { targetState = true }
    }
    AnimatedVisibility(
        visibleState = visibleState,
        enter = fadeIn(tween(durationMillis = 320, delayMillis = delayMs)) +
            slideInVertically(tween(durationMillis = 320, delayMillis = delayMs)) { -6 },
        exit = fadeOut(tween(durationMillis = 160)),
        content = { content() },
    )
}
