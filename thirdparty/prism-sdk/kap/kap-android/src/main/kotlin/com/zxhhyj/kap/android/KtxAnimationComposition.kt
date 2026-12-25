package com.zxhhyj.kap.android

import android.content.Context
import com.zxhhyj.kap.core.Ktx2Info
import com.zxhhyj.kap.core.Ktx2Parser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * 已加载的 KTX2 动画。加载时只解析头部；播放时由 Surface 会话读取完整数据
 * （静态）或环形层（流式）。
 *
 * Loaded KTX2 animation. Header-only until play; the Surface session reads the
 * payload (static) or the ring layers (streaming).
 */
public class KtxAnimationComposition internal constructor(
    public val source: KtxAnimationSource,
    public val info: Ktx2Info,
) {
    public val width: Int get() = info.width
    public val height: Int get() = info.height
    public val frameCount: Int get() = info.layerCount
    public val fps: Int get() = info.fps
    public val loop: Boolean get() = info.loop
    public val format: com.zxhhyj.kap.core.KtxFormat? get() = info.format
}

/**
 * 阻塞式头部加载。UI 代码优先使用 [loadKtxAnimationAsync]。
 *
 * Blocking header load. Prefer [loadKtxAnimationAsync] from UI code.
 */
public fun loadKtxAnimation(
    context: Context,
    source: KtxAnimationSource,
): KtxAnimationComposition = loadKtxAnimation(context, source, prewarmGpu = true)

/** 允许纯数据加载不创建共享 Vulkan 设备，显式热实例随后自行准备。 / Allows data-only loading without creating the shared Vulkan device. */
public fun loadKtxAnimation(
    context: Context,
    source: KtxAnimationSource,
    prewarmGpu: Boolean,
): KtxAnimationComposition {
    if (prewarmGpu) KtxNative.nativePrewarm()
    val reader = openKtxReader(context.applicationContext, source)
    return try {
        val prefix = readPrefix(reader)
        val info = Ktx2Parser.parse(prefix, requireLevelData = false)
        if (info.levelOffset > reader.size || info.levelLength > reader.size - info.levelOffset) {
            throw IOException(
                "KTX2 is truncated: file=${reader.size} " +
                    "levelOffset=${info.levelOffset} levelLength=${info.levelLength}",
            )
        }
        KtxAnimationComposition(source = source, info = info)
    } finally {
        reader.close()
    }
}

/** IO 线程头部加载，可取消。 / Header load on `Dispatchers.IO`, cancellable via `runInterruptible`. */
public suspend fun loadKtxAnimationAsync(
    context: Context,
    source: KtxAnimationSource,
): KtxAnimationComposition = loadKtxAnimationAsync(context, source, prewarmGpu = true)

/** 显式控制设备预热的可取消头部加载。 / Cancellable header loading with explicit device warmup policy. */
public suspend fun loadKtxAnimationAsync(
    context: Context,
    source: KtxAnimationSource,
    prewarmGpu: Boolean,
): KtxAnimationComposition = withContext(Dispatchers.IO) {
    runInterruptible { loadKtxAnimation(context, source, prewarmGpu) }
}

/**
 * 预解压到应用内部缓存文件；只做数据准备，不创建 Surface、不上传纹理。
 *
 * Prepare a Zstd level before mounting a Surface using the internal file cache.
 * Only the explicit legacy upload experiment prepares Static in memory.
 *
 * This is data preparation only; it does not create a Surface or upload textures.
 */
public fun prewarmKtxLevel(
    context: Context,
    source: KtxAnimationSource,
    playbackMode: KtxPlaybackMode = KtxPlaybackMode.Static,
): Boolean {
    val appContext = context.applicationContext
    return prewarmKtxLevel(appContext, loadKtxAnimation(appContext, source), playbackMode)
}

/** 复用已验证头部，只准备 level 数据，不额外预热共享设备。 / Reuses validated metadata and prepares level data without warming the shared device. */
public fun prewarmKtxLevel(
    context: Context,
    composition: KtxAnimationComposition,
    playbackMode: KtxPlaybackMode = KtxPlaybackMode.Static,
): Boolean {
    val appContext = context.applicationContext
    val source = composition.source
    val info = composition.info
    if (!info.isZstd) return false
    if (playbackMode is KtxPlaybackMode.Streaming || KtxDebugOptions.loadUploadOptions(appContext).initialFileUpload) {
        // 只有更小的 ring 之后确实需要完整缓存时，才保留渐进式实验路径。
        // Preserve the progressive experiment only when a smaller ring actually needs the full cache later.
        if (playbackMode is KtxPlaybackMode.Streaming && playbackMode.ringSize < info.layerCount &&
            KtxDebugOptions.load(appContext).earlyCache
        ) return false
        KtxLevelFileCache.open(appContext, composition).use { return true }
    }
    if (info.uncompressedLength > Int.MAX_VALUE) return false
    val raw = KtxDecodedCache.getOrLoad(source) {
        val compressed = readKtxLevel(appContext, source, info)
        KtxNative.nativeDecompressZstd(
            compressed,
            info.uncompressedLength.toInt(),
        )
    }
    return raw != null
}

/** [prewarmKtxLevel] 的 IO 线程版本。 / IO-thread variant of [prewarmKtxLevel]. */
public suspend fun prewarmKtxLevelAsync(
    context: Context,
    source: KtxAnimationSource,
    playbackMode: KtxPlaybackMode = KtxPlaybackMode.Static,
): Boolean = withContext(Dispatchers.IO) {
    runInterruptible {
        prewarmKtxLevel(context.applicationContext, source, playbackMode)
    }
}

/** 既有 composition 的 IO 数据预加载，不重读元数据或启动设备预热。 / IO data preparation from an existing composition without rereading headers or warming a device. */
public suspend fun prewarmKtxLevelAsync(
    context: Context,
    composition: KtxAnimationComposition,
    playbackMode: KtxPlaybackMode = KtxPlaybackMode.Static,
): Boolean = withContext(Dispatchers.IO) {
    runInterruptible { prewarmKtxLevel(context.applicationContext, composition, playbackMode) }
}

internal fun readKtxLevel(
    context: Context,
    source: KtxAnimationSource,
    info: Ktx2Info,
): ByteArray {
    if (info.levelLength > Int.MAX_VALUE) {
        throw IOException("KTX2 level is too large to read")
    }
    val reader = openKtxReader(context.applicationContext, source)
    return try {
        val bytes = ByteArray(info.levelLength.toInt())
        reader.readAt(info.levelOffset, bytes, 0, bytes.size)
        bytes
    } finally {
        reader.close()
    }
}

internal fun readPrefix(reader: KtxByteReader): ByteArray {
    val header = ByteArray(Ktx2Parser.HEADER_BYTES)
    reader.readAt(0, header, 0, header.size)
    val length = Ktx2Parser.keyValuePrefixLength(header)
    if (length == header.size) return header
    requireKtxRange(reader.size, 0L, length.toLong())
    val prefix = ByteArray(length)
    reader.readAt(0, prefix, 0, prefix.size)
    return prefix
}
