package com.zxhhyj.prism.motion.engine.kap

import android.content.Context
import com.zxhhyj.prism.motion.PrismMotionSurface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import com.zxhhyj.prism.motion.PrismMotionPreparingEngine
import com.zxhhyj.prism.motion.PrismMotionPreparedAsset
import com.zxhhyj.prism.motion.PrismMotionPreparation
import com.zxhhyj.prism.motion.PrismMotionImmediateWarmResource
import com.zxhhyj.prism.motion.PrismEngineId
import com.zxhhyj.prism.motion.PrismMotionResource
import com.zxhhyj.prism.motion.PrismMotionFrameObservable
import com.zxhhyj.prism.motion.PrismMotionFrameObserver
import com.zxhhyj.kap.compose.KtxAnimationListener
import com.zxhhyj.prism.motion.PrismMotionSource
import com.zxhhyj.prism.motion.PrismAndroidSources
import com.zxhhyj.prism.motion.integerPlaybackFps
import com.zxhhyj.prism.motion.requireNativeMetadata
import com.zxhhyj.prism.motion.format.PrismAlphaMode
import com.zxhhyj.prism.motion.format.PrismPayloadKind
import com.zxhhyj.prism.motion.compose.AndroidPrismMotionRenderer
import com.zxhhyj.prism.motion.compose.PrismMotionRegistry
import com.zxhhyj.prism.motion.compose.PrismMotionState
import com.zxhhyj.kap.android.KtxAnimationSource
import com.zxhhyj.kap.android.KtxPlaybackMode
import com.zxhhyj.kap.android.defaultKtxPlaybackMode
import com.zxhhyj.kap.android.loadKtxAnimationAsync
import com.zxhhyj.kap.android.prewarmKtxLevelAsync
import com.zxhhyj.kap.compose.KtxAnimation
import com.zxhhyj.kap.compose.KtxAnimationOutput
import com.zxhhyj.kap.compose.KtxAnimationState
import com.zxhhyj.kap.android.KtxAnimationComposition
import com.zxhhyj.kap.android.KtxPlayerStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * 复用原版 KAP 的流式 Vulkan 路径，不在门面层复制帧或替换调度器。
 * Uses the original streaming Vulkan path without copying frames or replacing its scheduler.
 */
public class PrismMotionKapEngine(
    context: Context,
    private val playbackMode: KtxPlaybackMode? = null,
) : PrismMotionPreparingEngine {
    private val context = context.applicationContext

    override val id: PrismEngineId = PrismEngineId("kap")

    override suspend fun supports(source: PrismMotionSource): Boolean = withContext(Dispatchers.IO) {
        PrismAndroidSources.supports(context, source, PrismPayloadKind.Ktx2, allowBytes = false)
    }

    override suspend fun open(source: PrismMotionSource): PrismMotionResource {
        val prepared = loadPrepared(source, prepareData = false, prewarmGpu = true)
        return try { prepared.createResource() } finally { prepared.release() }
    }

    override suspend fun prepare(source: PrismMotionSource): PrismMotionPreparedAsset =
        loadPrepared(source, prepareData = true, prewarmGpu = false)

    private suspend fun loadPrepared(source: PrismMotionSource, prepareData: Boolean, prewarmGpu: Boolean): PrismMotionPreparedAsset {
        val baseSource = when (source) {
            is PrismMotionSource.Asset -> KtxAnimationSource.Asset(source.path)
            is PrismMotionSource.File -> KtxAnimationSource.File(source.path)
            is PrismMotionSource.Bytes -> error("KAP embedded engine does not accept in-memory bytes")
        }
        val descriptor = withContext(Dispatchers.IO) { PrismAndroidSources.inspect(context, source) }
        require(descriptor.kind == PrismPayloadKind.Ktx2) { "KAP requires a Prism texture payload" }
        val metadata = descriptor.metadata
        metadata.integerPlaybackFps()
        val ktxSource = KtxAnimationSource.Region(baseSource, descriptor.payloadOffset, descriptor.payloadLength)
        val composition = loadKtxAnimationAsync(context, ktxSource, prewarmGpu)
        metadata.requireNativeMetadata(composition.width, composition.height, composition.frameCount, composition.fps)
        if (metadata.alphaMode != PrismAlphaMode.Opaque) {
            require(composition.info.premultiplied == (metadata.alphaMode == PrismAlphaMode.Premultiplied)) {
                "Prism alpha mode does not match texture payload"
            }
        }
        val mode = playbackMode ?: defaultKtxPlaybackMode(context, composition.info)
        val dataReady = prepareData && composition.info.isZstd && prewarmKtxLevelAsync(context, composition, mode)
        currentCoroutineContext().ensureActive()
        return PreparedKapAsset(context, composition, mode, dataReady)
    }
}

/** 准备资产只保留源与头部；闲置播放器的 Vulkan 分配由 Loader 单独计费。 */
private class PreparedKapAsset(
    private val context: Context,
    composition: KtxAnimationComposition,
    private val playbackMode: KtxPlaybackMode,
    dataReady: Boolean,
) : PrismMotionPreparedAsset {
    private var retained: KtxAnimationComposition? = composition
    override val engineId = PrismEngineId("kap")
    override val width = composition.width
    override val height = composition.height
    override val durationMs = composition.frameCount.toLong() * 1000L / composition.fps.coerceAtLeast(1)
    override val preparation = if (dataReady) PrismMotionPreparation.DATA else PrismMotionPreparation.METADATA
    override val memorySizeBytes: Long = 4096L + composition.info.keyValues.entries.sumOf {
        (it.key.length.toLong() + it.value.length) * 2L + 64L
    }

    override suspend fun createResource(): PrismMotionResource {
        currentCoroutineContext().ensureActive()
        return synchronized(this) {
            KapAnimationResource(context, KtxAnimationState(checkNotNull(retained) { "Prepared KAP asset is released" }, playbackMode))
        }
    }

    override fun release() { synchronized(this) { retained = null } }
}

private class KapAnimationResource(private val context: Context, internal val player: KtxAnimationState) : PrismMotionImmediateWarmResource, PrismMotionFrameObservable {
    @Volatile private var parkedPreparation: PrismMotionPreparation? = null
    override val retainedPreparation: PrismMotionPreparation? get() = parkedPreparation
    override val retainedMemoryBytes: Long? get() = parkedPreparation?.let { player.retainedMemoryBytes() }

    /**
     * 这里只写 KAP 播放状态；不触碰会话、Surface、原生上传或 SDK 生命周期锁。
     * These are KAP state writes only: no session, Surface, native upload or SDK lifecycle locks.
     */
    override fun applyRememberedPlayback(repeatCount: Int, autoPlay: Boolean) {
        parkedPreparation = null
        require(repeatCount >= -1) { "repeatCount must be >= -1: $repeatCount" }
        setRepeatCount(repeatCount)
        if (autoPlay) play() else pause()
    }

    @Volatile private var frameObserver: PrismMotionFrameObserver? = null
    private val frameListener = object : KtxAnimationListener {
        override fun onUpdate(progress: Float) {
            frameObserver?.onFramePresented(System.nanoTime())
        }
    }

    override fun setFrameObserver(observer: PrismMotionFrameObserver?) {
        frameObserver = observer
        player.listener = if (observer == null) null else frameListener
    }
    override val width: Int get() = player.composition.width
    override val height: Int get() = player.composition.height
    override val durationMs: Long get() = player.durationMs
    override val hasOutput: Boolean get() = player.hasDisplayContent
    override val progress: Float get() = player.progress
    override val isPlaying: Boolean get() = player.isPlaying
    override val presentedFrameCount: Long get() = player.presentedCount
    override val playbackError: Throwable? get() = (player.status as? KtxPlayerStatus.Failed)?.error
    override fun setRepeatCount(repeatCount: Int) {
        require(repeatCount >= -1)
        player.repeatCount = repeatCount
    }

    /**
     * 输出宿主由 KtxAnimation 持有。
     * The output host is owned by KtxAnimation.
     */
    override fun attach(surface: PrismMotionSurface, width: Int, height: Int) = Unit
    override fun resize(width: Int, height: Int) = Unit
    override fun detach() = Unit

    override fun play() = player.play()
    override fun pause() = player.pause()
    override fun seekTo(progress: Float) = player.seekTo(progress)
    override suspend fun prepare(): PrismMotionPreparation {
        parkedPreparation = null
        player.prepare(context)
        return PrismMotionPreparation.GPU_RESIDENT
    }

    override suspend fun parkAndReset(): Boolean {
        parkedPreparation = null
        setFrameObserver(null)
        // SDK true 已等待完整 owner Job/解绑/重置，并确认 gpuPrepared；不改变任何输出门控。
        // SDK true awaits the full owner jobs/detach/reset and certifies gpuPrepared; output gates stay unchanged.
        return player.parkAndReset().also { parked ->
            if (parked) parkedPreparation = PrismMotionPreparation.GPU_RESIDENT
        }
    }

    override fun release() {
        parkedPreparation = null
        setFrameObserver(null)
        player.release()
    }

    override suspend fun releaseAndAwait() {
        release()
        player.releaseAndAwait()
    }
}

/** 两种输出宿主复用同一播放状态和原生纹理。 / Both output hosts share one playback state and native texture. */
public object PrismMotionKapRenderer : AndroidPrismMotionRenderer {
    @Composable
    override fun Render(state: PrismMotionState, modifier: Modifier, contentScale: ContentScale) {
        val player = (state.rendererResource as? KapAnimationResource)?.player ?: return
        KtxAnimation(animationState = player, modifier = modifier, contentScale = contentScale)
    }

    @Composable
    override fun RenderSurfaceView(state: PrismMotionState, modifier: Modifier, contentScale: ContentScale) {
        val player = (state.rendererResource as? KapAnimationResource)?.player ?: return
        KtxAnimation(
            animationState = player,
            modifier = modifier,
            contentScale = contentScale,
            output = KtxAnimationOutput.SurfaceView,
        )
    }
}

/** 便捷入口：只注册 KAP 一个引擎。 / Convenience entry point that registers the KAP engine alone. */
@Composable
public fun rememberPrismMotionKapRegistry(context: Context): PrismMotionRegistry = remember(context) {
    PrismMotionRegistry(
        engines = listOf(PrismMotionKapEngine(context)),
        renderers = mapOf(PrismEngineId("kap") to PrismMotionKapRenderer),
    )
}
