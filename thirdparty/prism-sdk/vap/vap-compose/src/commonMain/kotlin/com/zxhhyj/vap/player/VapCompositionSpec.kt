package com.zxhhyj.vap.player

import androidx.compose.runtime.Immutable

/**
 * Compose 播放器共用的编译期常量。
 *
 * Compile-time constants used across the Compose player.
 */
public object VapConstants {
    /**
     * 传给 [VapAnimation] / [animateVapCompositionAsState] 的 `iterations` 时表示无限循环。
     *
     * Sentinel for [VapAnimation] / [animateVapCompositionAsState] `iterations` to loop forever.
     */
    public const val IterateForever: Int = Int.MAX_VALUE
}

/**
 * [loadVapComposition] 的输入来源：文件路径、Android assets，或已持有的字节缓冲。
 *
 * Source spec for [loadVapComposition]: either a file path or an owned byte buffer.
 */
@Immutable
public sealed class VapCompositionSpec {
    /**
     * 位于文件系统绝对路径 [path] 的 MP4。
     *
     * MP4 located on the filesystem at absolute [path].
     */
    public data class File(val path: String) : VapCompositionSpec()

    /**
     * Android `assets/` 路径（例如 `raw/hanna_home.mp4`）。不拷到磁盘。
     *
     * Android `assets/` path (e.g. `raw/hanna_home.mp4`). No copy to disk.
     */
    public data class Asset(val assetPath: String) : VapCompositionSpec()

    /** 文件或未压缩 asset 内的只读 MP4 区间。 / Read-only MP4 region in a file or uncompressed asset. */
    public data class Region(val source: VapCompositionSpec, val offset: Long, val length: Long) : VapCompositionSpec() {
        init {
            require(source is File || source is Asset) { "Region requires a File or Asset spec" }
            require(offset >= 0L) { "Region offset must be non-negative" }
            require(length > 0L) { "Region length must be positive" }
            require(offset <= Long.MAX_VALUE - length) { "Region end overflows Long" }
        }
    }

    /**
     * 内存中的 MP4 字节。[invoke] 会复制 [data]；仅当缓冲区已为你所有、不会被外部修改时，
     * 才应使用 [wrap] 以避免再次拷贝。
     *
     * In-memory MP4 bytes. [invoke] copies [data]; use [wrap] only for an
     * already-owned buffer that will not be mutated.
     */
    public class Bytes private constructor(
        public val data: ByteArray,
    ) : VapCompositionSpec() {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other == null || this::class != other::class) return false
            other as Bytes
            return data.contentEquals(other.data)
        }

        override fun hashCode(): Int = data.contentHashCode()

        override fun toString(): String = "Bytes(size=${data.size})"

        public companion object {
            /**
             * 防御性拷贝：适用于调用方后续仍可能修改原缓冲区的场景。
             *
             * Defensive copy: safe for buffers the caller may still mutate.
             */
            public operator fun invoke(data: ByteArray): Bytes = Bytes(data.copyOf())

            /**
             * 直接持有 [data]；调用方必须在之后保证不再修改它。
             *
             * Takes ownership of [data]; caller must not mutate it afterwards.
             */
            public fun wrap(data: ByteArray): Bytes = Bytes(data)
        }
    }
}

/**
 * 将 [VapCompositionSpec] 转成解码器侧的 `VapSource`。
 *
 * Adapt a [VapCompositionSpec] into the decoder-side `VapSource`.
 */
public fun VapCompositionSpec.toVapSource(): VapSource = when (this) {
    is VapCompositionSpec.File -> VapSource.AbsolutePath(path)
    is VapCompositionSpec.Asset -> VapSource.Asset(assetPath)
    is VapCompositionSpec.Region -> VapSource.Region(source.toVapSource(), offset, length)
    // 已经是防御性拷贝（或 wrap）后的缓冲区，无需再次拷贝。
    // Already a defensive copy (or wrap); share buffer without a second copy.
    is VapCompositionSpec.Bytes -> VapSource.Bytes.wrap(data)
}

/**
 * [toVapSource] 的反向操作，供已持有 `VapSource` 的调用方使用。
 *
 * Inverse of [toVapSource] for callers that already hold a `VapSource`.
 */
public fun VapSource.toCompositionSpec(): VapCompositionSpec = when (this) {
    is VapSource.AbsolutePath -> VapCompositionSpec.File(path)
    is VapSource.Asset -> VapCompositionSpec.Asset(assetPath)
    is VapSource.Region -> VapCompositionSpec.Region(source.toCompositionSpec(), offset, length)
    is VapSource.Bytes -> VapCompositionSpec.Bytes.wrap(data)
}
