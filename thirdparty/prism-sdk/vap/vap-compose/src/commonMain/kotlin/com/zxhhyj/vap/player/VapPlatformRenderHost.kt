package com.zxhhyj.vap.player

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale

/**
 * 平台呈现宿主：Android 使用 Surface，JVM 使用 Canvas。
 *
 * 用于实际绘制最新帧的 Composable 的平台 `expect` 定义。
 *
 * 实现：
 * - Android：present 模式为 Surface 时走 [VapSurfaceRenderHost]，否则走 [VapCanvasAnimation]。
 * - JVM：始终走 [VapCanvasAnimation]。
 *
 * Platform present host: Surface on Android, Canvas on JVM.
 *
 * Platform `expect` for the Composable that actually paints the latest frame.
 *
 * Implementations:
 * - Android: routes to [VapSurfaceRenderHost] when present mode is Surface,
 *   otherwise to [VapCanvasAnimation].
 * - JVM: always routes to [VapCanvasAnimation].
 */
@Composable
internal expect fun VapPlatformRenderHost(
    animationState: VapAnimationState,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Fit,
)
