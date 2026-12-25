package com.zxhhyj.prism.motion

import com.zxhhyj.prism.motion.format.PrismSha256

/** 缓存读写策略，同时约束解析数据与闲置播放器。 / Cache policy for both prepared data and idle players. */
public enum class PrismMotionCachePolicy(
    public val readEnabled: Boolean,
    public val writeEnabled: Boolean,
) {
    ENABLED(true, true),
    READ_ONLY(true, false),
    WRITE_ONLY(false, true),
    DISABLED(false, false),
}

/** 预加载实际完成的层级；不是首帧已消费或物理上屏。 / Actual preparation level, never consumer readiness or scanout. */
public enum class PrismMotionPreparation {
    METADATA,
    DATA,
    GPU_RESIDENT,
    DECODED_FRAMES,
}

/** 可共享的准备结果；每次创建独立播放实例，不共享输出或播放进度。 / Shared preparation creates independently owned playback instances. */
public interface PrismMotionPreparedAsset {
    public val engineId: PrismEngineId
    public val width: Int
    public val height: Int
    public val durationMs: Long

    /** 保守资产保留成本；未单独报告闲置实例内存的引擎还应计入一个热实例。 / Retained asset cost, including one warm instance when it does not report its own retained bytes. */
    public val memorySizeBytes: Long
    public val preparation: PrismMotionPreparation

    public suspend fun createResource(): PrismMotionResource

    /** 加载器保证缓存与所有租约释放后只调用一次。 / Called once after cache ownership and all leases end. */
    public fun release(): Unit = Unit
}

/** 支持 Coil 风格数据缓存和预加载的引擎能力。 / Optional engine capability for reusable preparation and preloading. */
public interface PrismMotionPreparingEngine : PrismMotionEngine {
    public suspend fun prepare(source: PrismMotionSource): PrismMotionPreparedAsset

    /** 文件默认不缓存：调用方必须给请求指定版本或显式键。 / Mutable files default to uncached unless the request provides a version or key. */
    public suspend fun cacheKey(source: PrismMotionSource): String? =
        when (source) {
            is PrismMotionSource.Asset -> "asset:${source.path}"
            is PrismMotionSource.File -> null
            is PrismMotionSource.Bytes ->
                "bytes:" +
                    PrismSha256.digest(source.bytes).joinToString("") {
                        (it.toInt() and 0xff).toString(16).padStart(2, '0')
                    }
        }
}

/** 热实例只有在完全解绑并重置后才能独占复用；不能把旧输出当新输出。 / Warm instances are exclusively reusable only after detach/reset, never by acknowledging old output. */
public interface PrismMotionWarmResource : PrismMotionResource {
    /** 不绑定真实输出地准备资源，返回实际完成的层级。 / Prepares without binding a live output and reports the actual level. */
    public suspend fun prepare(): PrismMotionPreparation

    /** 等待解绑并重置播放状态；不支持安全复用则返回 false。 / Awaits detach and resets playback, or returns false when safe reuse is unavailable. */
    public suspend fun parkAndReset(): Boolean

    /** 已安全归池后的额外保留字节；null 表示已计入准备资产成本。 / Additional retained bytes after parking; null means already included in the prepared asset. */
    public val retainedMemoryBytes: Long? get() = null

    public suspend fun releaseAndAwait(): Unit = release()
}

/**
 * 窄范围同步热租约能力；当前仅 Android KAP 主动实现，不从引擎 id 或普通 WarmResource 推断。
 * Explicit capability for immediate warm leases; currently opted into only by Android KAP, never inferred from an engine id.
 *
 * 实现保证所属引擎对同一不可变 APK Asset 的 supports/cacheKey 结果稳定。成功 park 后，直到独占租约接管，
 * 已认证的准备级别、健康状态及无输出状态不会自行失效；不能保证时必须返回 null。
 * The owning engine's resolution/key must be stable for an immutable APK asset. After successful parking, certified
 * preparation, health and detached output remain valid until exclusive acquisition; otherwise certification must be null.
 */
public interface PrismMotionImmediateWarmResource : PrismMotionWarmResource {
    /** 仅后台成功 park 后读取；不是现有输出确认。 / Read only on a worker after successful parking, never an output acknowledgement. */
    public val retainedPreparation: PrismMotionPreparation?

    /**
     * 组合提交后调用：只写播放参数，必须可在 Main 非阻塞执行，不做 IO/native、等待锁或触发输出绑定。
     * Called after composition commits: Main-safe nonblocking parameter writes only, with no IO/native work, lock waits or output attachment.
     */
    public fun applyRememberedPlayback(
        repeatCount: Int,
        autoPlay: Boolean,
    )
}
