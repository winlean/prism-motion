package com.zxhhyj.kap.android

import android.app.ActivityManager
import android.content.Context
import com.zxhhyj.kap.core.Ktx2Info
import java.io.IOException

/**
 * 纹理数组的显存策略：静态一次上传全部层；流式只保留环形层数并逐帧上传。
 *
 * How the texture array is kept in VRAM.
 *
 * - [Static] uploads every layer once. Lowest CPU, highest VRAM.
 * - [Streaming] keeps only [Streaming.ringSize] layers and uploads one layer per
 *   presented frame. Zstd levels are streamed into an internal cache file on first
 *   use; neither the whole compressed nor decoded level stays in the Java heap.
 *   Lower VRAM, slightly higher CPU / I/O.
 */
public sealed interface KtxPlaybackMode {
    public data object Static : KtxPlaybackMode

    public data class Streaming(public val ringSize: Int = 32) : KtxPlaybackMode {
        init {
            require(ringSize > 0) { "ringSize must be positive" }
        }
    }
}

/** 按解码后的纹理大小与设备内存等级推导默认值。 / Resolves the default from the decoded texture size and device memory class. */
public fun defaultKtxPlaybackMode(context: Context, info: Ktx2Info): KtxPlaybackMode.Streaming {
    val ringOverride = KtxDebugOptions.load(context).ringSize
    if (ringOverride != null) return KtxPlaybackMode.Streaming(ringOverride.coerceAtMost(info.layerCount))
    val lowRam = (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).isLowRamDevice
    return KtxPlaybackMode.Streaming(adaptiveKtxRingSize(info.layerBytes, info.layerCount, lowRam))
}

public fun KtxPlaybackMode.residentLayerCount(frameCount: Int): Int = when (this) {
    KtxPlaybackMode.Static -> frameCount
    is KtxPlaybackMode.Streaming -> ringSize.coerceIn(1, frameCount)
}

internal fun adaptiveKtxRingSize(layerBytes: Int, frameCount: Int, lowRam: Boolean): Int {
    require(layerBytes > 0 && frameCount > 0)
    // JNI 首次上传长度按 Int 计量；32 仍在 Vulkan 的最小数组层数上限内。
    // The initial JNI upload length is Int-sized; 32 is within Vulkan's minimum array-layer limit.
    val maxLayers = minOf(frameCount, 32, Int.MAX_VALUE / layerBytes)
    val residentBudget = if (lowRam) 2L * 1024 * 1024 else 4L * 1024 * 1024
    if (frameCount == maxLayers && frameCount.toLong() * layerBytes <= residentBudget) return frameCount
    val budget = if (lowRam) 256 * 1024 else 512 * 1024
    val affordable = minOf(maxLayers, (budget / layerBytes).coerceAtLeast(1))
    // 预算附近仍可承受时保留三层，免得原生在飞行槽位全部退役。
    // Keep three layers when affordable near the budget so native in-flight slots need not all retire.
    val minimum = if (3L * layerBytes <= 2L * budget) 3 else 1
    return minOf(maxLayers, maxOf(minimum, Integer.highestOneBit(affordable)))
}

internal fun checkedKtxUploadLength(layerBytes: Int, layers: Int): Int {
    val bytes = layerBytes.toLong() * layers
    if (layerBytes <= 0 || layers <= 0 || bytes > Int.MAX_VALUE) throw IOException("KTX2 texture upload is too large or empty")
    return bytes.toInt()
}
