package com.zxhhyj.prism.motion.engine.vap

import androidx.compose.ui.graphics.ImageBitmap
import com.zxhhyj.prism.motion.PrismMotionPreparingEngine
import com.zxhhyj.prism.motion.PrismMotionPreparedAsset
import com.zxhhyj.prism.motion.PrismMotionPreparation
import com.zxhhyj.prism.motion.PrismEngineId
import com.zxhhyj.prism.motion.PrismMotionResource
import com.zxhhyj.prism.motion.PrismMotionSource
import com.zxhhyj.prism.motion.PrismJvmSources
import com.zxhhyj.prism.motion.integerPlaybackFps
import com.zxhhyj.prism.motion.requireNativeMetadata
import com.zxhhyj.prism.motion.format.PrismPayloadKind
import com.zxhhyj.prism.motion.format.PrismAlphaMode
import com.zxhhyj.prism.motion.compose.JvmFrameResource
import com.zxhhyj.prism.motion.compose.rgbaToImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * VAP 引擎的 JVM 实现：自有 MP4 解封装 + OpenH264 解码（JNA），不再依赖 FFmpeg。
 * JVM VAP engine: own MP4 demuxer + OpenH264 decoding via JNA; no FFmpeg.
 */
public class PrismMotionVapEngine : PrismMotionPreparingEngine {

    override val id: PrismEngineId = PrismEngineId("vap")

    override suspend fun supports(source: PrismMotionSource): Boolean = withContext(Dispatchers.IO) {
        PrismJvmSources.supports(source, PrismPayloadKind.Vap)
    }

    override suspend fun open(source: PrismMotionSource): PrismMotionResource {
        val prepared = prepare(source)
        return try { prepared.createResource() } finally { prepared.release() }
    }

    /** 只共享私有解码像素，每次借用创建独立的播放状态。 / Shares private decoded pixels and creates fresh playback state per lease. */
    override suspend fun prepare(source: PrismMotionSource): PrismMotionPreparedAsset {
        val (frames, config) = withContext(Dispatchers.IO) {
            val payload = PrismJvmSources.payload(source)
            require(payload.descriptor.kind == PrismPayloadKind.Vap) { "VAP requires a Prism video payload" }
            val metadata = payload.descriptor.metadata
            metadata.integerPlaybackFps()
            val demuxed = VapMp4.demux(payload.bytes)
            val native = demuxed.config
            metadata.requireNativeMetadata(native.width, native.height, native.frameCount, native.fps)
            require(native.hasAlpha == (metadata.alphaMode != PrismAlphaMode.Opaque)) { "Prism alpha mode does not match video payload" }
            val i420Frames = VapDecodeNative.decodeAll(
                demuxed.samples,
                demuxed.config.videoWidth,
                demuxed.config.videoHeight,
            )
            i420Frames.map { VapFrames.compose(it, demuxed.config) } to demuxed.config
        }
        check(frames.isNotEmpty()) { "VAP 解码没有产出帧" }
        return PreparedVapAsset(frames, config.fps)
    }

}

/** 准备结果只拥有帧引用，释放不修改仍被播放实例持有的数组。 / Preparation owns references; release never mutates arrays held by players. */
internal class PreparedVapAsset(frames: List<VapFrame>, private val fps: Int) : PrismMotionPreparedAsset {
    private var retained: List<VapFrame>? = frames
    override val engineId = PrismEngineId("vap")
    override val width = frames.first().width
    override val height = frames.first().height
    override val durationMs = frames.size.toLong() * 1000L / fps.coerceAtLeast(1)
    override val memorySizeBytes = frames.sumOf { it.rgba.size.toLong() }
    override val preparation = PrismMotionPreparation.DECODED_FRAMES

    override suspend fun createResource(): PrismMotionResource = synchronized(this) {
        VapJvmResource(checkNotNull(retained) { "Prepared VAP asset is released" }, fps)
    }

    override fun release() {
        synchronized(this) { retained = null }
    }
}

/** JVM 侧的 VAP 资源：帧已在打开时解码，位图转换仍由每实例执行。 / JVM resource shares decoded frames; bitmap conversion remains per instance. */
internal class VapJvmResource(
    frames: List<VapFrame>,
    fps: Int,
) : JvmFrameResource(
    frameWidth = frames.first().width,
    frameHeight = frames.first().height,
    frameCount = frames.size,
    fps = fps,
) {
    private var frames = frames

    override fun onRelease() {
        frames = emptyList()
    }

    override fun renderFrame(index: Int): ImageBitmap {
        val frame = frames[index]
        return rgbaToImageBitmap(frame.width, frame.height, frame.rgba)
    }
}
