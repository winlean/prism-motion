import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

val cliVersion = project.version.toString()
val versionSourceDirectory = layout.buildDirectory.dir("generated/prismVersion/kotlin")
val generateCliVersion by tasks.registering {
    inputs.property("version", cliVersion)
    outputs.dir(versionSourceDirectory)
    doLast {
        val output = versionSourceDirectory.get()
            .file("com/zxhhyj/prism/motion/clinative/PrismMotionVersion.kt").asFile
        output.parentFile.mkdirs()
        output.writeText(
            """
            package com.zxhhyj.prism.motion.clinative

            /** 从 Gradle 项目版本生成，禁止手动维护。 / Generated from the Gradle project version; do not edit manually. */
            internal object PrismMotionVersion {
                const val VERSION: String = "$cliVersion"
            }
            """.trimIndent() + "\n",
            Charsets.UTF_8,
        )
    }
}

val hostOs = System.getProperty("os.name").lowercase()
val onMac = hostOs.contains("mac")

kotlin {
    linuxX64 {
        binaries.configureEach {
            linkerOpts(
                "-L${rootProject.projectDir}/thirdparty/lib/linux-x86_64",
                "-lprismcodec", "-lopenh264", "-lstb", "-lstdc++",
            )
        }
        binaries {
            executable {
                entryPoint = "com.zxhhyj.prism.motion.clinative.main"
                baseName = "prism-motion"
            }
        }
        compilations.getByName("main").cinterops {
            val stb by creating {
                defFile(project.file("src/nativeInterop/cinterop/stb.def"))
                includeDirs(rootProject.file("thirdparty/upstream/stb"))
            }
            val prismcodec by creating {
                defFile(project.file("src/nativeInterop/cinterop/prismcodec.def"))
                includeDirs(rootProject.file("thirdparty/shim"))
            }
        }
    }
    mingwX64 {
        binaries {
            executable {
                entryPoint = "com.zxhhyj.prism.motion.clinative.main"
                baseName = "prism-motion"
            }
        }
    }
    if (onMac) {
        macosX64 {
            binaries {
                executable {
                    entryPoint = "com.zxhhyj.prism.motion.clinative.main"
                    baseName = "prism-motion"
                }
            }
        }
        macosArm64 {
            binaries {
                executable {
                    entryPoint = "com.zxhhyj.prism.motion.clinative.main"
                    baseName = "prism-motion"
                }
            }
        }
    }

    targets.configureEach {
        compilations.configureEach {
            compileTaskProvider.configure { dependsOn(generateCliVersion) }
        }
    }

    sourceSets {
        commonTest.dependencies { implementation(kotlin("test")) }
        val commonMain by getting {
            kotlin.srcDir(versionSourceDirectory)
            dependencies {
                api(projects.prismMotionProbe)
                api(projects.prismMotionFormat)
                api(projects.prismMotionKtx)
                api(projects.prismMotionVap)
                api(projects.prismMotionUtils)
            }
        }
        val cinteropMain by creating { dependsOn(commonMain) }
        val posixMain by creating { dependsOn(commonMain) }
        val mingwMain by creating { dependsOn(commonMain) }
        val linuxX64Main by getting { dependsOn(posixMain); dependsOn(cinteropMain) }
        val mingwX64Main by getting { dependsOn(mingwMain) }
        if (onMac) {
            val macosMain by creating { dependsOn(posixMain) }
            val macosX64Main by getting { dependsOn(macosMain); dependsOn(cinteropMain) }
            val macosArm64Main by getting { dependsOn(macosMain); dependsOn(cinteropMain) }
        }
    }
}

// ---- 内嵌原生工具（astcenc）到可执行文件末尾 ------------------------------

val MAGIC = "PMTOOLS1"

fun littleEndianLong(value: Long): ByteArray = ByteArray(8) { ((value ushr (8 * it)) and 0xFF).toByte() }
fun littleEndianInt(value: Int): ByteArray = ByteArray(4) { ((value ushr (8 * it)) and 0xFF).toByte() }

fun registerEmbed(taskName: String, linkTask: String, exeRelative: String, toolPlatform: String) {
    tasks.register(taskName) {
        dependsOn(linkTask)
        doLast {
            val exe = layout.buildDirectory.file(exeRelative).get().asFile
            if (!exe.exists()) {
                logger.lifecycle("跳过 $taskName：找不到 $exe")
                return@doLast
            }
            val bytes = exe.readBytes()
            val tail = if (bytes.size >= 24) bytes.copyOfRange(bytes.size - 24, bytes.size) else ByteArray(0)
            if (tail.isNotEmpty() && String(tail, 0, 8) == MAGIC) {
                logger.lifecycle("跳过 $taskName：已带工具 payload")
                return@doLast
            }
            val toolDir = rootProject.projectDir.resolve("thirdparty/tools/$toolPlatform")
            val suffix = if (toolPlatform.startsWith("windows")) ".exe" else ""
            val entries = listOf("astcenc").map { toolDir.resolve(it + suffix) }.filter { it.isFile }
            if (entries.isEmpty()) {
                logger.lifecycle("跳过 $taskName：$toolDir 下没有 astcenc")
                return@doLast
            }
            val buffer = ByteArrayOutputStream()
            for (file in entries) {
                val name = file.name.toByteArray()
                buffer.write(littleEndianInt(name.size))
                buffer.write(name)
                val data = file.readBytes()
                buffer.write(littleEndianLong(data.size.toLong()))
                buffer.write(data)
            }
            val payload = buffer.toByteArray()
            val offset = exe.length()
            exe.appendBytes(payload)
            exe.appendBytes(MAGIC.toByteArray())
            exe.appendBytes(littleEndianLong(offset))
            exe.appendBytes(littleEndianLong(payload.size.toLong()))
            logger.lifecycle("$taskName：已内嵌 ${entries.joinToString { it.name }}（${payload.size / 1024 / 1024} MB）")
        }
    }
}

registerEmbed("embedToolsLinux", "linkReleaseExecutableLinuxX64", "bin/linuxX64/releaseExecutable/prism-motion.kexe", "linux-x86_64")
registerEmbed("embedToolsWindows", "linkReleaseExecutableMingwX64", "bin/mingwX64/releaseExecutable/prism-motion.exe", "windows-x86_64")
if (onMac) {
    registerEmbed("embedToolsMacosArm64", "linkReleaseExecutableMacosArm64", "bin/macosArm64/releaseExecutable/prism-motion.kexe", "macos-arm64")
    registerEmbed("embedToolsMacosX64", "linkReleaseExecutableMacosX64", "bin/macosX64/releaseExecutable/prism-motion.kexe", "macos-x86_64")
}

tasks.register("embedTools") {
    dependsOn("embedToolsLinux", "embedToolsWindows")
    if (onMac) dependsOn("embedToolsMacosArm64", "embedToolsMacosX64")
}

// ---- 第三方库缺失时给出明确提示 ------------------------------------------

val hostToolPlatform = if (hostOs.contains("windows")) "windows-x86_64" else "linux-x86_64"
val requiredThirdparty = listOf(
    "upstream/stb/stb_image.h",
    "upstream/openh264/codec/api/wels/codec_api.h",
    "lib/$hostToolPlatform/libstb.a",
    "lib/$hostToolPlatform/libopenh264.a",
    "lib/$hostToolPlatform/libprismcodec.a",
).map { rootProject.file("thirdparty/$it") }

tasks.configureEach {
    if (name.startsWith("link") || name.startsWith("cinterop")) {
        doFirst {
            val missing = requiredThirdparty.filterNot { it.exists() }
            if (missing.isNotEmpty()) {
                throw GradleException(
                    "缺少第三方库：\n" + missing.joinToString("\n") { "  - $it" } +
                        "\n先运行 ./.cnb/scripts/build-thirdparty.sh $hostToolPlatform（需要 cc 与 nasm）",
                )
            }
        }
    }
}

// ---- 演示 / 基准素材生成 ------------------------------------------------

/**
 * 生成演示资产：尺寸 × 透明/不透明 × 质量，直接调 CLI 打包，不依赖外部脚本。
 * Generates demo assets (size x variant x quality) by invoking the CLI.
 */
val demoDataDir = rootProject.layout.projectDirectory.dir("demo-data")

tasks.register("generateDemoAssets") {
    group = "demo"
    description = "生成 demo-data 下的演示资产 / generates demo assets"
    dependsOn("embedToolsLinux")

    val sizes = (providers.gradleProperty("demoSizes").getOrElse("128,256,512")).split(',').map { it.trim().toInt() }
    val frames = providers.gradleProperty("demoFrames").getOrElse("24").toInt()
    val bitrates = (providers.gradleProperty("demoBitrates").getOrElse("1000,6000")).split(',').map { it.trim() }
    val formats = (providers.gradleProperty("demoFormats").getOrElse("rgba8,astc-8x8")).split(',').map { it.trim() }
    val cli = layout.buildDirectory.file("bin/linuxX64/releaseExecutable/prism-motion.kexe")

    doLast {
        val cliFile = cli.get().asFile
        check(cliFile.isFile) { "缺少 CLI：${cliFile.absolutePath}" }
        val outDir = demoDataDir.asFile.apply { mkdirs() }

        val frameRoot = Files.createTempDirectory("prism-motion-demo-frames-").toRealPath()
        try {
            for (size in sizes) {
                for (variant in listOf("tr", "op")) {
                    val frameDir = Files.createDirectory(frameRoot.resolve("$variant-$size")).toFile()
                    val name = if (variant == "tr") "alpha" else "opaque"
                    writeFrames(frameDir, size, frames, alpha = variant == "tr")

                    for (bitrate in bitrates) {
                        val output = File(outDir, "$name-$size-b$bitrate.prism")
                        check(!output.exists()) { "拒绝覆盖现有资产 / Refusing to overwrite existing asset: ${output.absolutePath}" }
                        execCli(cliFile, listOf("pack", "vap", "--frames", frameDir.absolutePath,
                            "--out", output.absolutePath, "--fps", "30", "--bitrate", bitrate))
                    }
                    for (format in formats) {
                        val output = File(outDir, "$name-$size-${format.replace("-", "")}.prism")
                        check(!output.exists()) { "拒绝覆盖现有资产 / Refusing to overwrite existing asset: ${output.absolutePath}" }
                        execCli(cliFile, listOf("pack", "kap", "--frames", frameDir.absolutePath,
                            "--out", output.absolutePath, "--fps", "30", "--format", format))
                    }
                }
            }
        } finally {
            check(frameRoot.toRealPath() == frameRoot) { "临时帧目录已重定向 / Temporary frame directory was redirected: $frameRoot" }
            Files.walk(frameRoot).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { path ->
                    check(path.toAbsolutePath().normalize().startsWith(frameRoot))
                    Files.delete(path)
                }
            }
        }
    }
}

/** 最小 PNG 编码器（避免依赖 java.desktop）。 / Minimal PNG encoder, no java.desktop needed. */
fun writeFrames(dir: File, size: Int, frames: Int, alpha: Boolean) {
    for (i in 0 until frames) {
        val channels = if (alpha) 4 else 3
        val raw = ByteArrayOutputStream()
        for (y in 0 until size) {
            raw.write(0) // filter: none
            for (x in 0 until size) {
                val r = x * 255 / size
                val g = y * 255 / size
                val b = i * 255 / frames
                raw.write(r); raw.write(g); raw.write(b)
                if (alpha) raw.write((x + y + i * size / frames) % 256)
            }
        }
        File(dir, "f%03d.png".format(i)).writeBytes(
            png(size, size, channels, raw.toByteArray()),
        )
    }
}

/** 拼一个 PNG：signature + IHDR + IDAT + IEND。 / Assembles a PNG file. */
fun png(width: Int, height: Int, channels: Int, raw: ByteArray): ByteArray {
    val deflated = ByteArrayOutputStream()
    DeflaterOutputStream(deflated).use { it.write(raw) }

    fun chunk(type: String, data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        fun u32(value: Int) {
            out.write(value ushr 24); out.write(value ushr 16); out.write(value ushr 8); out.write(value)
        }
        u32(data.size)
        out.write(type.toByteArray(Charsets.US_ASCII))
        out.write(data)
        val crc = CRC32()
        crc.update(type.toByteArray(Charsets.US_ASCII))
        crc.update(data)
        u32(crc.value.toInt())
        return out.toByteArray()
    }

    val ihdr = ByteArrayOutputStream()
    fun put32(value: Int) {
        ihdr.write(value ushr 24); ihdr.write(value ushr 16); ihdr.write(value ushr 8); ihdr.write(value)
    }
    put32(width); put32(height)
    ihdr.write(8) // bit depth
    ihdr.write(if (channels == 4) 6 else 2) // color type
    ihdr.write(0); ihdr.write(0); ihdr.write(0)

    val out = ByteArrayOutputStream()
    out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
    out.write(chunk("IHDR", ihdr.toByteArray()))
    out.write(chunk("IDAT", deflated.toByteArray()))
    out.write(chunk("IEND", ByteArray(0)))
    return out.toByteArray()
}

fun execCli(cli: File, args: List<String>) {
    val process = ProcessBuilder(listOf(cli.absolutePath) + args).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    check(process.waitFor() == 0) { "CLI 失败：$args\n$output" }
}
