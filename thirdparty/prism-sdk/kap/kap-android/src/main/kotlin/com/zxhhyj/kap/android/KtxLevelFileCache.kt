package com.zxhhyj.kap.android

import android.content.Context
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.IOException
import java.io.FileNotFoundException
import java.security.MessageDigest

/** 原始 ASTC/RGBA level 缓存，不是第二份 KTX2；所有数据都留在内部 cacheDir 中。 / Raw ASTC/RGBA level cache, not a second KTX2. All data stays in internal cacheDir. */
internal object KtxLevelFileCache {
    private val lock = Any()

    /**
     * 序列化准备过程可限制解码器内存峰值，并避免重复解码与重复发布；播放读取不持有该锁。
     * Serializing preparation bounds peak decoder memory and prevents duplicate decoding/publication. Playback reads do not hold this lock.
     */
    fun open(context: Context, composition: KtxAnimationComposition): KtxByteReader =
        withLevelInput(context, composition) { input ->
            val version = input.fileVersion()
            val location = location(context, composition, version)
            if (KtxDebugOptions.load(context).fastCacheHit) {
                openPublished(location, composition, input, version)?.let { return@withLevelInput it }
            }
            synchronized(lock) {
                checkInterrupted()
                verifyVersion(input, version)
                openPublished(location, composition, input, version)
                    ?: prepare(composition, location, input, version)
            }
        }

    private fun prepare(
        composition: KtxAnimationComposition,
        location: Location,
        input: KtxNativeInput,
        version: KtxFileRegionVersion,
    ): KtxByteReader {
        val source = composition.source
        val info = composition.info
        val directory = location.directory
        val sourceKey = location.sourceKey
        val target = location.target
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("Cannot create KTX level cache")
        }
        val temporary = File.createTempFile("$sourceKey-", ".tmp", directory)
        try {
            ParcelFileDescriptor.open(
                temporary,
                ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_TRUNCATE,
            ).use { output ->
                val ok = input.decompressZstd(output.fd, info.uncompressedLength)
                checkInterrupted()
                if (!ok) throw IOException("Zstd level decode failed: $source")
            }
            verifyVersion(input, version)
            if (temporary.length() != info.uncompressedLength || !temporary.renameTo(target)) {
                throw IOException("Cannot publish KTX level cache: $source")
            }
            // 已打开的旧 reader 各自持有快照，旧缓存被取消链接后仍可继续读取。
            // Open old readers retain their own snapshot even after the old cache is unlinked.
            directory.listFiles()?.filter {
                it.name.startsWith("$sourceKey-") && it != target
            }?.forEach { it.delete() }
        } finally {
            temporary.delete()
        }
        return FileKtxReader(target.path)
    }

    fun openPrepared(context: Context, composition: KtxAnimationComposition): KtxByteReader? =
        withLevelInput(context, composition) { input ->
            val version = input.fileVersion()
            openPublished(location(context, composition, version), composition, input, version)
        }

    private fun openPublished(
        location: Location,
        composition: KtxAnimationComposition,
        input: KtxNativeInput,
        version: KtxFileRegionVersion,
    ): KtxByteReader? {
        val reader = try {
            FileKtxReader(location.target.path)
        } catch (_: FileNotFoundException) {
            return null
        }
        var keep = false
        try {
            if (reader.size != composition.info.uncompressedLength) return null
            verifyVersion(input, version)
            keep = true
            return reader
        } finally {
            if (!keep) reader.close()
        }
    }

    private inline fun <T> withLevelInput(
        context: Context,
        composition: KtxAnimationComposition,
        block: (KtxNativeInput) -> T,
    ): T {
        checkInterrupted()
        return openKtxReader(context, composition.source).use { reader ->
            reader.openNativeInput(composition.info.levelOffset, composition.info.levelLength).use(block)
        }
    }

    private fun verifyVersion(input: KtxNativeInput, expected: KtxFileRegionVersion) {
        if (input.fileVersion() != expected) throw IOException("KTX source changed during cache preparation")
    }

    private data class Location(val directory: File, val target: File, val sourceKey: String)

    private fun location(context: Context, composition: KtxAnimationComposition, version: KtxFileRegionVersion): Location {
        val info = composition.info
        val sourceKey = digest(composition.source.toString())
        val versionKey = digest("v2:$version:${info.vkFormat}:${info.width}:${info.height}:${info.layerCount}:${info.uncompressedLength}")
        val directory = File(context.applicationContext.cacheDir, "kap-levels")
        return Location(directory, File(directory, "$sourceKey-$versionKey.level"), sourceKey)
    }

    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("KTX decode interrupted")
    }

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
