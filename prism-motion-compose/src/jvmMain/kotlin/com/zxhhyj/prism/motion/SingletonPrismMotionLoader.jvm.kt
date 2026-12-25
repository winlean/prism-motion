package com.zxhhyj.prism.motion

import androidx.compose.runtime.Composable
import com.zxhhyj.prism.motion.compose.PrismMotionLoader
import com.zxhhyj.prism.motion.compose.PrismMotionRegistry
import com.zxhhyj.prism.motion.compose.discoveredEngineFactories
import com.zxhhyj.prism.motion.compose.discoveredRendererFactories

/** 懒创建的进程级加载器；注册组件不打开资产、原生解码器或 GPU。 / Lazy process-wide loader; registering components never opens assets, native decoders or a GPU. */
public object SingletonPrismMotionLoader {
    private val holder = SingletonPrismMotionLoaderHolder<Unit>({ createDefaultPrismMotionLoader() })

    /** 复用应用级实例，不随某个窗口或组合的退出而关闭。 / Reuses the app instance independently of window or composition disposal. */
    public fun get(): PrismMotionLoader = holder.get(Unit)

    /** 首个工厂只在初始化前生效，不替换已有工厂或活动单例。 / Accepts the first factory before initialization without replacing an existing factory or live singleton. */
    public fun setSafe(factory: () -> PrismMotionLoader): Boolean = holder.setSafe { factory() }
}

@Composable
internal actual fun defaultPrismMotionLoader(): PrismMotionLoader = SingletonPrismMotionLoader.get()

internal fun createDefaultPrismMotionLoader(): PrismMotionLoader = PrismMotionLoader(
    registry = PrismMotionRegistry(
        engineFactories = discoveredEngineFactories(),
        rendererFactories = discoveredRendererFactories(),
        context = PrismMotionEngineContext(),
    ),
    maxMemoryBytes = 64L * 1024 * 1024,
    maxMemoryEntries = 16,
    maxIdlePlayers = 4,
    maxConcurrentPrepares = 2,
)
