package com.zxhhyj.prism.motion

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import com.zxhhyj.prism.motion.compose.PrismMotionLoader
import com.zxhhyj.prism.motion.compose.PrismMotionRegistry
import com.zxhhyj.prism.motion.compose.discoveredEngineFactories
import com.zxhhyj.prism.motion.compose.discoveredRendererFactories
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** 懒创建的进程级加载器；不扫描资产，也不在创建时打开 GPU 或解码器。 / Lazy process-wide loader; construction never scans assets or opens a GPU/decoder. */
public object SingletonPrismMotionLoader {
    private val holder = SingletonPrismMotionLoaderHolder(
        defaultFactory = ::createDefaultPrismMotionLoader,
        onCreate = ::registerMemoryCallbacks,
    )

    /** 只向引擎和自定义工厂传应用上下文；离开组合不会关闭此单例。 / Passes only application context to engines/factories; composition disposal never shuts it down. */
    public fun get(context: Context): PrismMotionLoader = holder.get(
        requireNotNull(context.applicationContext) { "SingletonPrismMotionLoader requires an application context" },
    )

    /** 首个工厂只在初始化前生效，不替换已存在的工厂或加载器；不得捕获 Activity。 / Accepts the first factory before initialization, never replacing it or a live loader; do not capture an Activity. */
    public fun setSafe(factory: (Context) -> PrismMotionLoader): Boolean = holder.setSafe(factory)
}

@Composable
internal actual fun defaultPrismMotionLoader(): PrismMotionLoader =
    SingletonPrismMotionLoader.get(LocalContext.current.applicationContext)

private fun createDefaultPrismMotionLoader(context: Context): PrismMotionLoader = PrismMotionLoader(
    registry = PrismMotionRegistry(
        engineFactories = discoveredEngineFactories(),
        rendererFactories = discoveredRendererFactories(),
        context = PrismMotionEngineContext(context.applicationContext),
    ),
    maxMemoryBytes = 64L * 1024 * 1024,
    maxMemoryEntries = 16,
    maxIdlePlayers = 4,
    maxConcurrentPrepares = 2,
)

private fun registerMemoryCallbacks(context: Context, loader: PrismMotionLoader) {
    context.registerComponentCallbacks(object : ComponentCallbacks2 {
        private val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, error ->
                Log.w("PrismMotion", "Unable to clear singleton loader memory", error)
            },
        )

        override fun onConfigurationChanged(newConfig: Configuration) = Unit

        override fun onLowMemory() = clearMemoryAsync()

        override fun onTrimMemory(level: Int) {
            if (level == 5 || level == 10 || level == 15 || level >= 60) clearMemoryAsync()
        }

        private fun clearMemoryAsync() {
            scope.launch { loader.clearMemory() }
        }
    })
}
