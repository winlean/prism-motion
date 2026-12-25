package com.zxhhyj.prism.motion.utils

import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray

/**
 * 文件系统统一走 kotlinx-io，各平台共用一份实现；
 * 只有进程、环境变量、权限这些系统调用留在 [Sys] 的平台 actual 里。
 */
public object Platform {

    public fun exists(path: String): Boolean = SystemFileSystem.exists(Path(path))

    public fun isDirectory(path: String): Boolean =
        SystemFileSystem.metadataOrNull(Path(path))?.isDirectory == true

    public fun mkdirs(path: String) {
        SystemFileSystem.createDirectories(Path(path))
    }

    public fun readFile(path: String): ByteArray =
        SystemFileSystem.source(Path(path)).use { it.buffered().readByteArray() }

    public fun writeFile(path: String, bytes: ByteArray) {
        // 必须关闭 buffered 包装，否则数据留在缓冲区里。 / The buffered wrapper must be closed or the bytes stay in its buffer.
        SystemFileSystem.sink(Path(path)).buffered().use { it.write(bytes) }
    }

    public fun listDirectory(path: String): List<String> =
        SystemFileSystem.list(Path(path)).map { it.name }.sorted()

    public fun removeRecursively(path: String) {
        val target = Path(path)
        if (!SystemFileSystem.exists(target)) return
        if (SystemFileSystem.metadataOrNull(target)?.isDirectory == true) {
            for (child in SystemFileSystem.list(target)) removeRecursively(child.toString())
        }
        SystemFileSystem.delete(target, mustExist = false)
    }

    public fun makeTempDir(prefix: String): String = Sys.makeTempDir(prefix)

    public fun chmodExecutable(path: String): Unit = Sys.chmodExecutable(path)

    public fun selfExecutable(): String? = selfExecutablePath()

    public fun runProcess(argv: List<String>): Int = Sys.runProcess(argv)

    public fun env(name: String): String? = Sys.env(name)

    public val executableSuffix: String get() = Sys.executableSuffix

    public val pathSeparator: Char get() = Sys.pathSeparator
}

/** 平台相关的系统调用：posix 与 Windows 各一套。 */
internal expect object Sys {
    public fun makeTempDir(prefix: String): String
    public fun chmodExecutable(path: String)
    public fun runProcess(argv: List<String>): Int
    public fun env(name: String): String?
    val executableSuffix: String
    val pathSeparator: Char
}

/** 当前可执行文件的绝对路径；各平台实现不同（/proc、_NSGetExecutablePath、GetModuleFileName）。 */
internal expect fun selfExecutablePath(): String?

/** 错误输出走 stderr，保证 stdout 只有 JSON / 结果。 */
public expect fun err(message: String)
