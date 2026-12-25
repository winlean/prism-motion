package com.zxhhyj.vap.player

import androidx.compose.runtime.Composable

/**
 * [VapAnimationState] 在物理层面呈现帧的策略。
 *
 * How a [VapAnimationState] will physically present its frames.
 */
internal enum class VapPresentMode {
    /**
     * 通过 Compose `drawBehind` 在 Canvas / `drawImage` 路径上绘制。
     *
     * Draw via Compose `drawBehind` on a Canvas / `drawImage` path.
     */
    Canvas,
    /**
     * 直接呈现到平台 Surface（Android Embedded External Surface）。
     *
     * Present into a platform Surface (Android Embedded External Surface).
     */
    Surface,
}

/**
 * 按以下顺序解析 present 模式：显式 [override]（若非空）优先，否则取平台默认值。
 *
 * Resolves the present mode from an explicit [override] (if non-null) or the platform default.
 */
internal expect fun currentVapPresentMode(override: VapPresentMode? = null): VapPresentMode
