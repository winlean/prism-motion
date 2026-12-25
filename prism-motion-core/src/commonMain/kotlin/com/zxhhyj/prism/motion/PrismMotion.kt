package com.zxhhyj.prism.motion

import kotlin.jvm.JvmInline

/**
 * 一次动画的来源。引擎只按能力声明自己支持哪些来源，不做静默降级。
 *
 * Source of one animation. Engines declare the sources they support and never degrade silently.
 */
public sealed interface PrismMotionSource {
    public data class Asset(
        public val path: String,
    ) : PrismMotionSource

    public data class File(
        public val path: String,
    ) : PrismMotionSource

    public data class Bytes(
        public val bytes: ByteArray,
    ) : PrismMotionSource {
        override fun equals(other: Any?): Boolean = other is Bytes && bytes.contentEquals(other.bytes)

        override fun hashCode(): Int = bytes.contentHashCode()
    }
}

/** 引擎标识；由引擎 artifact 决定，核心不再枚举具体引擎。 / Engine id supplied by the engine artifact; core no longer enumerates engines. */
@JvmInline
public value class PrismEngineId(
    public val value: String,
)

/** 引擎的公开 token；由各引擎 artifact 提供，避免在调用侧写字符串或常量对象。 / Public engine token supplied by each engine artifact. */
public interface PrismMotionEngineRef {
    public val id: PrismEngineId

    /** 显式指定且加载器未注册该引擎时，用工厂直接创建；默认不提供。 / Creates the engine when explicitly selected but not registered. */
    public fun create(context: PrismMotionEngineContext): PrismMotionEngine? = null
}

/** 创建引擎时传入的平台上下文；Android 携带 application Context。 / Platform context passed to engine factories; Android carries the application Context. */
public class PrismMotionEngineContext(
    public val platformContext: Any? = null,
)

/** 引擎创建工厂；由引擎 artifact 提供，核心不再依赖具体实现。 / Engine factory supplied by an engine artifact. */
public interface PrismMotionEngineFactory {
    public val id: PrismEngineId
    public val priority: Int get() = 0

    public fun create(context: PrismMotionEngineContext): PrismMotionEngine
}

/** 唯一对外资源容器；内部载荷决定引擎，不由后缀猜测。 / The sole external container; its payload, not a suffix guess, selects the engine. */
public enum class PrismMotionFormat(
    public val suffix: String,
) {
    Prism(".prism"),
    ;

    public companion object {
        /** 按文件名后缀识别格式；不认识时返回 null，由调用方明确失败。 / Detects the format from the file-name suffix; an unknown suffix returns null so the caller fails loudly. */
        public fun ofFileName(fileName: String): PrismMotionFormat? =
            entries.firstOrNull { fileName.endsWith(it.suffix, ignoreCase = true) }
    }
}

/**
 * 引擎输出的目标。平台无关：Android 用 [AndroidPrismMotionSurface]，JVM 用
 * [HeadlessPrismMotionSurface] 或调用方自己的实现。
 */
public interface PrismMotionSurface

public data class PrismMotionRequest(
    val source: PrismMotionSource,
    /** 显式指定引擎；null 时按 [PrismMotionEngine.supports] 自动选择。 / Explicit engine token; null selects by capability. */
    val engine: PrismMotionEngineRef? = null,
    /** 额外播放次数，-1 表示无限循环。 / Extra plays; -1 loops indefinitely. */
    val repeatCount: Int = 0,
    /** 加载后自动播放；false 时只准备首帧。 / Play on load; false prepares a still frame. */
    val autoPlay: Boolean = true,
    /** 同时控制共享准备数据与闲置热实例的读写。 / Controls both prepared-data and idle-player cache reads/writes. */
    val memoryCachePolicy: PrismMotionCachePolicy = PrismMotionCachePolicy.ENABLED,
    /** 显式缓存身份；跨源共用键时由调用方保证内容一致。 / Explicit cache identity; the caller guarantees content equality across sources. */
    val memoryCacheKey: String? = null,
    /** 文件默认不缓存；版本变化使同路径内容产生新条目。 / Files are uncached by default; changing the version creates a new entry. */
    val sourceVersion: String? = null,
)

public sealed interface PrismMotionStatus {
    public data object Idle : PrismMotionStatus

    public data object Preparing : PrismMotionStatus

    public data object Ready : PrismMotionStatus

    public data class Failed(
        val error: Throwable,
    ) : PrismMotionStatus
}

/**
 * 一次打开的资源。两个引擎都必须能把输出挂到外部 [PrismMotionSurface]；
 * 宿主（TextureView / SurfaceView / 外部 Surface）由调用方选择。
 */
public interface PrismMotionResource {
    public val width: Int
    public val height: Int
    public val durationMs: Long

    /** 当前输出是否已经有一帧可显示的内容。 / Whether the current output already holds a frame it can show. */
    public val hasOutput: Boolean
    public val progress: Float
    public val isPlaying: Boolean

    /** 累计成功提交帧数；未知时为 null，不等同物理屏幕扫描帧数。 / Successful frame submissions, or null if unavailable; not scanout timing. */
    public val presentedFrameCount: Long? get() = null

    /** 底层播放错误；避免把空白输出误当成低开销。 / Playback failure, so blank output is not mistaken for low overhead. */
    public val playbackError: Throwable? get() = null

    /** 设置额外播放次数；-1 无限循环。 / Sets extra plays; -1 loops indefinitely. */
    public fun setRepeatCount(repeatCount: Int): Unit = Unit

    public fun attach(
        surface: PrismMotionSurface,
        width: Int,
        height: Int,
    )

    public fun resize(
        width: Int,
        height: Int,
    )

    public fun detach()

    public fun play()

    public fun pause()

    public fun seekTo(progress: Float)

    public fun release()
}

/** 引擎只负责“能不能开”和“怎么开”。 / An engine only answers whether a source opens and how. */
public interface PrismMotionEngine {
    public val id: PrismEngineId

    public suspend fun supports(source: PrismMotionSource): Boolean

    public suspend fun open(source: PrismMotionSource): PrismMotionResource
}

/** 显式优先，其次按支持能力选；都不支持时返回 null，由调用方明确失败。 / Prefers the explicit engine, then capability; returns null when none supports the source so the caller fails loudly. */
public class PrismMotionEngineRegistry(
    engines: List<PrismMotionEngine>,
    private val context: PrismMotionEngineContext = PrismMotionEngineContext(),
) {
    private val engines = engines.associateBy { it.id }

    public val engineIds: Set<PrismEngineId> get() = engines.keys

    public suspend fun engineFor(request: PrismMotionRequest): PrismMotionEngine? {
        request.engine?.let { ref ->
            engines[ref.id]?.let { engine -> return engine.takeIf { it.supports(request.source) } }
            val created = ref.create(context) ?: return null
            return created.takeIf { it.supports(request.source) }
        }
        return engines.values.firstOrNull { it.supports(request.source) }
    }
}
