package com.zxhhyj.prism.motion.compose

import com.zxhhyj.prism.motion.PrismMotionSurface

/** Android 输出宿主。 / Android rendering host. */
public sealed interface PrismMotionOutput {
    public data object TextureView : PrismMotionOutput

    /** 隐藏时移除输出宿主，保留资源租约及播放意图；重新显示仍需真实帧就绪。 / Hiding removes the host but keeps the lease and playback intent; showing again still waits for a real frame. */
    public data object Detached : PrismMotionOutput

    /** 独立 Surface，省 HWUI 合成；不能裁 Compose 形状，仅支持实现了 [AndroidPrismMotionRenderer] 的引擎。 */
    public data object SurfaceView : PrismMotionOutput

    /** 调用方自己持有输出面；生命周期归调用方。暂未实现。 / Caller-owned surface; not implemented yet. */
    public data class External(public val surface: PrismMotionSurface) : PrismMotionOutput
}
