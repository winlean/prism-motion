package com.zxhhyj.kap.compose

/** 一个 Surface 生命周期及其输出的某次几何，不是动画时间轴上的位置。 / A Surface lifetime and one geometry of its output, not an animation timeline position. */
internal data class KtxSurfaceOutput(
    val epoch: Long,
    val revision: Long,
    val initialTimestamp: Long,
    val proof: KtxOutputProof = KtxOutputProof.TextureView,
)

internal enum class KtxOutputProof {
    TextureView,
    FreshSurfaceView,
}

/** 纯状态，由持有者串行化调用；仅一次队列提交算不上显示内容。 / Pure state; its owner serializes calls. A queue submission alone is not display content. */
internal class KtxDisplayContentGate {
    var output: KtxSurfaceOutput? = null
        private set
    private var submitted = false
    private var consumed = false

    val hasDisplayContent: Boolean get() = output != null && submitted && consumed
    val needsConsumption: Boolean get() = output?.proof == KtxOutputProof.TextureView && !consumed
    val needsReadableBuffer: Boolean get() = output?.proof == KtxOutputProof.FreshSurfaceView && submitted && !consumed

    fun reset(output: KtxSurfaceOutput) {
        this.output = output
        submitted = false
        consumed = false
    }

    fun invalidate() {
        output = null
        submitted = false
        consumed = false
    }

    fun onSubmitted(output: KtxSurfaceOutput) {
        if (this.output == output) submitted = true
    }

    /** 仅在 TextureView 的一次更新通过硬件 UI 帧提交之后调用。 / Called only after a TextureView update has passed a hardware UI frame commit. */
    fun onConsumed(output: KtxSurfaceOutput, timestamp: Long) {
        if (this.output == output && output.proof == KtxOutputProof.TextureView &&
            timestamp != output.initialTimestamp
        ) consumed = true
    }

    /** 只有在这一代新建的 Surface 上，PixelCopy 才能证明排队的缓冲可读。 / PixelCopy may prove a queued buffer only on a fresh Surface of this exact generation. */
    fun onReadableBuffer(output: KtxSurfaceOutput) {
        if (this.output == output && needsReadableBuffer) consumed = true
    }
}
