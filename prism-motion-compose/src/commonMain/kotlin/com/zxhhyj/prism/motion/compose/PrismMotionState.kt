package com.zxhhyj.prism.motion.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import com.zxhhyj.prism.motion.PrismMotionEngineContext
import com.zxhhyj.prism.motion.PrismMotionEngineFactory
import com.zxhhyj.prism.motion.PrismMotionEngine
import com.zxhhyj.prism.motion.PrismEngineId
import com.zxhhyj.prism.motion.PrismMotionEngineRegistry
import com.zxhhyj.prism.motion.PrismMotionRequest
import com.zxhhyj.prism.motion.PrismMotionResource
import com.zxhhyj.prism.motion.PrismMotionStatus

/** 引擎提供的默认渲染实现。 / Engine-provided default rendering implementation. */
public interface PrismMotionRenderer {
    @Composable
    public fun Render(state: PrismMotionState, modifier: Modifier, contentScale: ContentScale)
}

/** 渲染器工厂；由引擎的 Compose artifact 提供。 / Renderer factory supplied by an engine's Compose artifact. */
public interface PrismMotionRendererFactory {
    public val id: PrismEngineId
    public fun create(): PrismMotionRenderer
}

/**
 * 一次动画的统一状态。加载失败也是状态的一部分（[PrismMotionStatus.Failed]），
 * 与 Coil 的 painter state 一致；没有资源时所有播放指令都是空操作。
 */
@Stable
public class PrismMotionState internal constructor(
    public val request: PrismMotionRequest,
    public val engine: PrismMotionEngine?,
    resource: PrismMotionResource?,
    internal val renderer: PrismMotionRenderer?,
    status: PrismMotionStatus,
    private val loadResult: PrismMotionResult.Success? = null,
) {
    private val initialResource = resource
    private val loadStatus = status
    private var released by mutableStateOf(false)

    /** 仅当前租约可操作的播放资源；释放后旧引用不能影响后续借用者。 / Lease-guarded playback controls; old references cannot affect a later borrower. */
    public val resource: PrismMotionResource?
        get() = if (released || loadResult?.isClosed == true) null else loadResult?.resource ?: initialResource

    /** 仅供引擎渲染器获取当前有效实例；不得持有它跨越本次渲染生命周期。 / Renderer-only active instance; never retain it beyond this rendering lifetime. */
    public val rendererResource: PrismMotionResource?
        get() = if (released || loadResult?.isClosed == true) null else loadResult?.rawResource ?: initialResource

    /** 加载来源与热播放器复用是独立指标，不代表已经上屏。 / Asset origin and warm-player reuse are independent of presentation. */
    public val dataSource: PrismMotionDataSource? get() = loadResult?.dataSource
    public val playbackReuse: PrismMotionPlaybackReuse? get() = loadResult?.playbackReuse
    public val preparation: com.zxhhyj.prism.motion.PrismMotionPreparation? get() = loadResult?.preparation

    public val status: PrismMotionStatus
        get() = if (released || loadResult?.isClosed == true) PrismMotionStatus.Idle else
            resource?.playbackError?.let { PrismMotionStatus.Failed(it) } ?: loadStatus

    /** 读取真实播放器状态，不额外维护可能失步的播放标志。 / Reads the actual player state without a second flag. */
    public val isPlaying: Boolean get() = resource?.playbackError == null && resource?.isPlaying == true

    public val hasOutput: Boolean get() = resource?.playbackError == null && resource?.hasOutput == true
    public val progress: Float get() = resource?.progress ?: 0f
    public val durationMs: Long get() = resource?.durationMs ?: 0L
    public val width: Int get() = resource?.width ?: 0
    public val height: Int get() = resource?.height ?: 0

    public fun play() {
        resource?.play()
    }

    public fun pause() {
        resource?.pause()
    }

    public fun seekTo(progress: Float) {
        resource?.seekTo(progress)
    }

    /** 释放本次租约；缓存内容由 Loader 管理，重复调用无副作用。 / Releases this lease, not loader-owned cache entries; repeated calls are harmless. */
    public fun release() {
        if (released) return
        val owned = resource
        released = true
        if (loadResult != null) loadResult.close() else owned?.release()
    }

    /** 归还并等待 Loader 的安全解绑/重置完成；直接 registry 路径仅执行普通释放。 / Returns a lease and awaits safe parking; direct registry loading only performs its normal release. */
    public suspend fun releaseAndAwait() {
        release()
        loadResult?.closeAndAwait()
    }
}

/** 引擎 + 渲染器的注册表；显式引擎优先，否则按支持能力选择。 / Registry of engines and renderers: an explicit engine wins, otherwise the source decides. */
public class PrismMotionRegistry(
    engines: List<PrismMotionEngine>,
    private val renderers: Map<PrismEngineId, PrismMotionRenderer>,
    context: PrismMotionEngineContext = PrismMotionEngineContext(),
) {
    public constructor(
        engineFactories: List<PrismMotionEngineFactory>,
        rendererFactories: List<PrismMotionRendererFactory>,
        context: PrismMotionEngineContext = PrismMotionEngineContext(),
    ) : this(
        engines = engineFactories.sortedByDescending { it.priority }.map { it.create(context) },
        renderers = rendererFactories.associate { it.id to it.create() },
        context = context,
    )

    internal val engines = PrismMotionEngineRegistry(engines, context)

    internal fun rendererFor(id: PrismEngineId): PrismMotionRenderer? = renderers[id]
}
