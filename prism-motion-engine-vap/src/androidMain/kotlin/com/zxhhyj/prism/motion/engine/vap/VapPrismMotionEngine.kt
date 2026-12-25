package com.zxhhyj.prism.motion.engine.vap

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import com.zxhhyj.prism.motion.PrismAndroidSources
import com.zxhhyj.prism.motion.PrismMotionPreparingEngine
import com.zxhhyj.prism.motion.PrismMotionPreparedAsset
import com.zxhhyj.prism.motion.PrismMotionPreparation
import com.zxhhyj.prism.motion.PrismEngineId
import com.zxhhyj.prism.motion.PrismMotionFrameObservable
import com.zxhhyj.prism.motion.PrismMotionFrameObserver
import com.zxhhyj.prism.motion.PrismMotionResource
import com.zxhhyj.prism.motion.PrismMotionSource
import com.zxhhyj.prism.motion.PrismMotionSurface
import com.zxhhyj.prism.motion.compose.PrismMotionRegistry
import com.zxhhyj.prism.motion.compose.PrismMotionRenderer
import com.zxhhyj.prism.motion.compose.PrismMotionState
import com.zxhhyj.prism.motion.format.PrismAlphaMode
import com.zxhhyj.prism.motion.format.PrismContainer
import com.zxhhyj.prism.motion.format.PrismPayloadKind
import com.zxhhyj.prism.motion.integerPlaybackFps
import com.zxhhyj.prism.motion.requireNativeMetadata
import com.zxhhyj.vap.player.VapAnimation
import com.zxhhyj.vap.player.VapAnimationState
import com.zxhhyj.vap.player.VapComposition
import com.zxhhyj.vap.player.VapPlayerStatus
import com.zxhhyj.vap.player.VapSource
import com.zxhhyj.vap.player.animateVapCompositionAsState
import com.zxhhyj.vap.player.loadVapCompositionAsync
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * 只打开 Prism 中的 VAP 载荷，复用原版 MediaCodec 播放器与暖待机调度。
 * Opens only Prism VAP payloads using the original MediaCodec player and warm-stage scheduler.
 */
public class PrismMotionVapEngine(context: Context) : PrismMotionPreparingEngine {
    private val context = context.applicationContext

    override val id: PrismEngineId = PrismEngineId("vap")

    /** 在 IO 上按容器载荷判断，不接受裸 MP4。 / Checks the container payload on IO, rejecting bare MP4. */
    override suspend fun supports(source: PrismMotionSource): Boolean = withContext(Dispatchers.IO) {
        PrismAndroidSources.supports(context, source, PrismPayloadKind.Vap)
    }

    /** 校验外层声明后打开有界载荷，文件与资产不提取到临时文件。 / Validates and opens bounded payloads without extracting files or assets. */
    override suspend fun open(source: PrismMotionSource): PrismMotionResource {
        val prepared = loadPrepared(source, prewarmGpu = true)
        return try { prepared.createResource() } finally { prepared.release() }
    }

    /** 只准备容器和配置；不创建或缓存 MediaCodec 会话。 / Prepares container/config only, never creates or pools MediaCodec sessions. */
    override suspend fun prepare(source: PrismMotionSource): PrismMotionPreparedAsset = loadPrepared(source, prewarmGpu = false)

    private suspend fun loadPrepared(source: PrismMotionSource, prewarmGpu: Boolean): PrismMotionPreparedAsset {
        val descriptor = withContext(Dispatchers.IO) { PrismAndroidSources.inspect(context, source) }
        require(descriptor.kind == PrismPayloadKind.Vap) { "VAP requires a Prism video payload" }
        val metadata = descriptor.metadata
        metadata.integerPlaybackFps()
        val vapSource = when (source) {
            is PrismMotionSource.Asset -> VapSource.Region(
                VapSource.Asset(source.path), descriptor.payloadOffset, descriptor.payloadLength,
            )
            is PrismMotionSource.File -> VapSource.Region(
                VapSource.AbsolutePath(source.path), descriptor.payloadOffset, descriptor.payloadLength,
            )
            is PrismMotionSource.Bytes -> withContext(Dispatchers.IO) {
                // 仅显式内存来源复制并校验载荷；SDK 接管副本，不再复制或落盘。
                // Only explicit RAM sources copy and verify the payload; the SDK owns that copy without disk extraction.
                VapSource.Bytes.wrap(PrismContainer.extractPayload(source.bytes, verifyPayload = true))
            }
        }
        val composition = loadVapCompositionAsync(vapSource, prewarmGpu)
        val config = composition.config
        metadata.requireNativeMetadata(config.width, config.height, config.totalFrames, config.fps)
        // VAP 公开头部只声明 alpha 是否存在，不提供预乘标记。
        // The public VAP header declares alpha presence, not premultiplication semantics.
        require(config.hasAlpha == (metadata.alphaMode != PrismAlphaMode.Opaque)) {
            "Prism alpha mode does not match video payload"
        }
        currentCoroutineContext().ensureActive()
        return PreparedVapAsset(composition, (vapSource as? VapSource.Bytes)?.data?.size?.toLong() ?: 0L)
    }
}

/** 共享只读配置，每次独立创建播放开关及组合期解码器。 / Shares read-only config and creates independent controls and composition-owned decoders. */
private class PreparedVapAsset(composition: VapComposition, sourceBytes: Long) : PrismMotionPreparedAsset {
    private var retained: VapComposition? = composition
    override val engineId = PrismEngineId("vap")
    override val width = composition.config.width
    override val height = composition.config.height
    override val durationMs = composition.config.totalFrames.toLong() * 1000L / composition.config.fps.coerceAtLeast(1)
    override val preparation = PrismMotionPreparation.METADATA
    /**
     * 为上游按需静帧保留成本；并不表示已解码或允许用海报冒充输出。
     * Budgets the still pixels upstream may decode; it does not mean output is decoded or that a poster may pass for it.
     */
    override val memorySizeBytes: Long = run {
        val pixels = width.toLong() * height
        val overhead = 4096L + sourceBytes
        if (pixels > (Long.MAX_VALUE - overhead) / 4L) Long.MAX_VALUE else overhead + pixels * 4L
    }

    override suspend fun createResource(): PrismMotionResource {
        currentCoroutineContext().ensureActive()
        return synchronized(this) { VapAnimationResource(checkNotNull(retained) { "Prepared VAP asset is released" }) }
    }

    override fun release() { synchronized(this) { retained = null } }
}

private class VapAnimationResource(val composition: VapComposition) : PrismMotionResource, PrismMotionFrameObservable {
    @Volatile private var frameObserver: PrismMotionFrameObserver? = null

    override fun setFrameObserver(observer: PrismMotionFrameObserver?) {
        frameObserver = observer
    }

    fun onPresented() {
        frameObserver?.onFramePresented(System.nanoTime())
    }
    /** 播放开关提升为 Compose 状态，交给 VAP 自己的暖待机切换。 */
    var playing by mutableStateOf(false)
    var released by mutableStateOf(false)
        private set
    var iterations by mutableIntStateOf(1)
        private set
    var failure by mutableStateOf<Throwable?>(null)
        private set

    fun onFailure(error: Throwable) {
        failure = error
    }

    /** 由渲染器在组合期绑定；绑定前所有播放指令都是空操作。 / Bound by the renderer during composition; until then every playback call is a no-op. */
    var player: VapAnimationState? = null

    override val width: Int get() = composition.config.width
    override val height: Int get() = composition.config.height
    override val durationMs: Long
        get() {
            val config = composition.config
            return config.totalFrames.toLong() * 1000L / config.fps.coerceAtLeast(1)
        }

    override val hasOutput: Boolean get() = player?.status is VapPlayerStatus.Ready
    override val progress: Float get() = player?.progress ?: 0f
    override val isPlaying: Boolean get() = !released && playing && player?.isPlaying == true
    override val presentedFrameCount: Long get() = player?.presentedCount ?: 0L
    override val playbackError: Throwable? get() = failure ?: (player?.status as? VapPlayerStatus.Failed)?.error

    override fun setRepeatCount(repeatCount: Int) {
        require(repeatCount >= -1)
        iterations = if (repeatCount == -1 || repeatCount == Int.MAX_VALUE) Int.MAX_VALUE else repeatCount + 1
    }

    /**
     * 目前只支持 TextureView 宿主：Surface 由 [VapAnimation] 自己持有。
     * Only TextureView hosts are supported: [VapAnimation] owns the Surface itself.
     */
    override fun attach(surface: PrismMotionSurface, width: Int, height: Int) = Unit
    override fun resize(width: Int, height: Int) = Unit
    override fun detach() = Unit

    override fun play() {
        if (!released) playing = true
    }

    override fun pause() {
        playing = false
    }

    /** VAP 的定位由 request/解码器决定，统一门面暂不暴露任意 seek。 */
    override fun seekTo(progress: Float) = Unit

    override fun release() {
        if (released) return
        frameObserver = null
        playing = false
        released = true
        player = null
    }
}

/** 用 VAP 的统一渲染器；宿主仍是 [VapAnimation] 自己的 Surface / Canvas 路径。 */
public object PrismMotionVapRenderer : PrismMotionRenderer {
    @Composable
    override fun Render(state: PrismMotionState, modifier: Modifier, contentScale: ContentScale) {
        val resource = state.rendererResource as? VapAnimationResource ?: return
        if (resource.released) return
        val player = animateVapCompositionAsState(
            composition = resource.composition,
            isPlaying = resource.playing,
            iterations = resource.iterations,
            // 上游未设置错误监听时会重新抛出；门面必须收敛为失败状态。
            // Without an error listener upstream rethrows; the facade must retain a failure state.
            onError = resource::onFailure,
            onPresented = resource::onPresented,
        )
        SideEffect { resource.player = player }
        // 从组合移除后由上游异步关闭 MediaCodec/Vulkan，不在主线程重复销毁。
        // Upstream closes MediaCodec/Vulkan asynchronously on disposal, not twice on Main.
        DisposableEffect(resource, player) {
            onDispose { if (resource.player === player) resource.player = null }
        }
        VapAnimation(
            animationState = player,
            modifier = modifier,
            contentScale = contentScale,
        )
    }
}

/** 从当前 Android 上下文创建仅含 VAP 的注册表。 / Creates a VAP-only registry from the current Android context. */
@Composable
public fun rememberPrismMotionVapRegistry(): PrismMotionRegistry {
    val context = LocalContext.current.applicationContext
    return remember(context) {
        PrismMotionRegistry(
            engines = listOf(PrismMotionVapEngine(context)),
            renderers = mapOf(PrismEngineId("vap") to PrismMotionVapRenderer),
        )
    }
}
