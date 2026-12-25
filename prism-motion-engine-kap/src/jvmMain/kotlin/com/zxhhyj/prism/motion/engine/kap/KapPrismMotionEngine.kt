package com.zxhhyj.prism.motion.engine.kap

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
import com.zxhhyj.prism.motion.ktx.KtxFormat
import com.zxhhyj.prism.motion.ktx.KtxReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 解码后的一帧 RGBA 像素。 / One decoded RGBA frame. */
internal class KtxFrame(val width: Int, val height: Int, val rgba: ByteArray)

/** 一个 KTX2 动画的解码结果。 / Decoded KTX2 animation. */
internal class KtxAnimation(
    val width: Int,
    val height: Int,
    val fps: Int,
    val frames: List<KtxFrame>,
)

/**
 * KAP 引擎的 JVM 实现：KTX2 + ASTC/RGBA8 在 JVM 上软件解码，不依赖 Vulkan。
 * JVM KAP engine: decodes KTX2 + ASTC/RGBA8 in software, no Vulkan required.
 */
public class PrismMotionKapEngine : PrismMotionPreparingEngine {

    override val id: PrismEngineId = PrismEngineId("kap")

    override suspend fun supports(source: PrismMotionSource): Boolean = withContext(Dispatchers.IO) {
        PrismJvmSources.supports(source, PrismPayloadKind.Ktx2)
    }

    override suspend fun open(source: PrismMotionSource): PrismMotionResource {
        val prepared = prepare(source)
        return try { prepared.createResource() } finally { prepared.release() }
    }

    /** 私有 RGBA 帧由准备结果共享，播放实例只拥有自己的可变时间线。 / Shares private RGBA data, never mutable playback state. */
    override suspend fun prepare(source: PrismMotionSource): PrismMotionPreparedAsset {
        val animation = withContext(Dispatchers.IO) {
            val payload = PrismJvmSources.payload(source)
            require(payload.descriptor.kind == PrismPayloadKind.Ktx2) { "KAP requires a Prism texture payload" }
            val metadata = payload.descriptor.metadata
            metadata.integerPlaybackFps()
            val parsed = KtxReader.read(payload.bytes)
            metadata.requireNativeMetadata(parsed.width, parsed.height, parsed.layers.size, parsed.fps)
            if (metadata.alphaMode != PrismAlphaMode.Opaque) {
                require((parsed.keyValues["anim.premultiplied"] == "true") == (metadata.alphaMode == PrismAlphaMode.Premultiplied)) {
                    "Prism alpha mode does not match texture payload"
                }
            }
            decode(parsed)
        }
        return PreparedKtxAsset(animation)
    }

    private fun decode(parsed: com.zxhhyj.prism.motion.ktx.KtxAnimation): KtxAnimation {
        val frames = parsed.layers.mapIndexed { index, layer ->
            val rgba = when (parsed.format) {
                KtxFormat.RGBA8 -> layer
                null -> error("不支持的 vkFormat=${parsed.vkFormat}")
                else -> AstcDecoder.decode(layer, parsed.width, parsed.height, parsed.vkFormat)
            }
            if (rgba.size != parsed.width * parsed.height * 4) {
                error("第 $index 帧解码后大小不符")
            }
            KtxFrame(parsed.width, parsed.height, rgba)
        }
        return KtxAnimation(parsed.width, parsed.height, parsed.fps, frames)
    }

}

/** 释放只丢弃本对象的引用，不清空仍被活动资源持有的像素。 / Release drops only this owner's reference, never active resources' pixels. */
internal class PreparedKtxAsset(animation: KtxAnimation) : PrismMotionPreparedAsset {
    private var retained: KtxAnimation? = animation
    override val engineId = PrismEngineId("kap")
    override val width = animation.width
    override val height = animation.height
    override val durationMs = animation.frames.size.toLong() * 1000L / animation.fps.coerceAtLeast(1)
    override val memorySizeBytes = animation.frames.sumOf { it.rgba.size.toLong() }
    override val preparation = PrismMotionPreparation.DECODED_FRAMES

    override suspend fun createResource(): PrismMotionResource = synchronized(this) {
        KapJvmResource(checkNotNull(retained) { "Prepared KAP asset is released" })
    }

    override fun release() {
        synchronized(this) { retained = null }
    }
}
