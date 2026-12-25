package com.zxhhyj.kap.compose

/**
 * PAGView 风格回调。[onUpdate] 只在帧真正呈现后触发，不是每个 tick；回调在播放
 * worker 线程执行。
 *
 * PAGView-style playback callbacks.
 *
 * [onUpdate] is invoked only after a frame is actually presented, not on every
 * tick. Callbacks run on the playback worker; touch Compose state at your own
 * risk (the state properties are already snapshot-backed).
 */
public interface KtxAnimationListener {
    /** 当前 Surface 的播放会话开始。 / Playback session started for the current Surface. */
    public fun onStart() {}

    /** 一帧已呈现。 / A frame was presented; [progress] is normalized to `[0, 1]`. */
    public fun onUpdate(progress: Float) {}

    /** 进入下一轮重复。 / The animation wrapped to the next repetition. */
    public fun onRepeat() {}

    /** 全部重复自然结束。 / All repetitions finished naturally. */
    public fun onEnd() {}

    /** 首帧前被取消。 / The session was cancelled before its first frame. */
    public fun onCancel() {}

    /** 解码、上传或呈现失败。 / Decode / upload / present failed. */
    public fun onError(error: Throwable) {}
}
