package com.zxhhyj.vap.player

/**
 * [VapAnimationState] 的播放阶段，对标 Coil 的 `AsyncImagePainter.State`。
 *
 * 请始终挂着 [VapAnimation]。等到 [Ready] 才换上播放器会拆掉 Surface，把第 0 帧 eager
 * present 抵消掉。可选 slot 只叠加在 [Idle] / [Failed] 上。
 *
 * Playback phase for [VapAnimationState], analogous to Coil's `AsyncImagePainter.State`.
 *
 * Keep [VapAnimation] mounted across these values. Replacing the player until [Ready]
 * tears down the Surface and undoes eager frame 0. Use [Idle]/[Failed] only for optional
 * overlay slots.
 */
public sealed interface VapPlayerStatus {
    /** 还没有 composition。 / No composition yet. */
    public data object Idle : VapPlayerStatus

    /** 已有 composition，首帧还没上屏。 / Composition loaded; first frame not on the host. */
    public data object Preparing : VapPlayerStatus

    /** 第 0 帧或解码帧已在宿主上。 / Opening frame or a decoded frame is on the host. */
    public data object Ready : VapPlayerStatus

    /** 解码或呈现失败。 / Decode/present failed. */
    public data class Failed(val error: Throwable) : VapPlayerStatus
}
