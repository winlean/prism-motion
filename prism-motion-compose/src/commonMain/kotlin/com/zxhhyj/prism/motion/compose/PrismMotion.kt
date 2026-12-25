package com.zxhhyj.prism.motion.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import com.zxhhyj.prism.motion.PrismMotionEngine
import com.zxhhyj.prism.motion.PrismMotionRequest
import com.zxhhyj.prism.motion.PrismMotionResource
import com.zxhhyj.prism.motion.PrismMotionStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** 应用级加载器；在根组合提供一次，不要为每个动画重新创建缓存。 / App-scoped loader; provide it above animation lifetimes. */
public val LocalPrismMotionLoader: ProvidableCompositionLocal<PrismMotionLoader?> =
    staticCompositionLocalOf<PrismMotionLoader?> { null }

/** 根组合级 Loader；跨 Activity 使用时应改由 Application 持有。 / Root-composition loader; use application ownership to outlive activities. */
@Composable
public fun rememberPrismMotionLoader(
    registry: PrismMotionRegistry,
    maxMemoryBytes: Long = 64L * 1024 * 1024,
    maxMemoryEntries: Int = 16,
    maxIdlePlayers: Int = 4,
    maxConcurrentPrepares: Int = 2,
): PrismMotionLoader {
    val loader = remember(registry, maxMemoryBytes, maxMemoryEntries, maxIdlePlayers, maxConcurrentPrepares) {
        PrismMotionLoader(registry, maxMemoryBytes, maxMemoryEntries, maxIdlePlayers, maxConcurrentPrepares)
    }
    LaunchedEffect(loader) {
        try {
            awaitCancellation()
        } finally {
            withContext(NonCancellable) { loader.shutdown() }
        }
    }
    return loader
}

/** 通过共享加载器取得独占播放租约；退出只归还本次租约。 / Acquires an exclusive playback lease and returns only that lease on disposal. */
@Composable
public fun rememberPrismMotionState(
    request: PrismMotionRequest,
    loader: PrismMotionLoader = requireNotNull(LocalPrismMotionLoader.current) {
        "Low-level com.zxhhyj.prism.motion.compose API requires an explicit PrismMotionLoader or LocalPrismMotionLoader; " +
            "use com.zxhhyj.prism.motion.PrismMotion/rememberPrismMotionState from the prism-motion module for automatic singleton loading"
    },
): PrismMotionState {
    // RememberObserver 覆盖未提交组合的归还；不能仅依赖可能根本未启动的 Effect。
    // RememberObserver returns reservations from abandoned composition, where effects might never start.
    val owner = remember(request, loader) { PrismMotionStateOwner(request, loader) }
    // 此 observer 先于下面及调用方/renderer 的 Effect 注册，提交配置不会覆盖其后发出的 play 意图。
    // Register this observer before effects here and downstream, so committed options precede their playback intent.
    LaunchedEffect(owner) { owner.loadIfNeeded() }
    return owner.state
}

/**
 * 按请求加载并持有资源；只在请求更换或离开组合时释放，不在 Preparing → Ready 时释放。
 * Owns a loaded resource until the request changes or composition ends, not on Preparing → Ready.
 */
@Composable
public fun rememberPrismMotionState(
    request: PrismMotionRequest,
    registry: PrismMotionRegistry,
): PrismMotionState {
    var state by remember(request, registry) {
        mutableStateOf(PrismMotionState(request, null, null, null, PrismMotionStatus.Preparing))
    }
    LaunchedEffect(request, registry) {
        var engine: PrismMotionEngine? = null
        try {
            val selected = registry.engines.engineFor(request)
                ?: error("No engine supports this Prism payload")
            engine = selected
            ownPrismMotionResource(open = { selected.open(request.source) }) { resource ->
                resource.setRepeatCount(request.repeatCount)
                if (request.autoPlay) resource.play() else resource.pause()
                state = PrismMotionState(request, selected, resource, registry.rendererFor(selected.id), PrismMotionStatus.Ready)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            state = PrismMotionState(request, engine, null, null, PrismMotionStatus.Failed(e))
        }
    }
    return state
}

/**
 * 资源所有权绑定加载协程，覆盖取消和发布失败；回收的是本次打开的实例。
 * Binds ownership to the loading coroutine, releasing the exact instance on cancellation or publication failure.
 */
internal suspend fun ownPrismMotionResource(
    open: suspend () -> PrismMotionResource,
    publish: (PrismMotionResource) -> Unit,
) {
    var owned: PrismMotionResource? = null
    try {
        val resource = open()
        owned = resource
        currentCoroutineContext().ensureActive()
        publish(resource)
        awaitCancellation()
    } finally {
        owned?.release()
    }
}

/** 像图像请求一样加载并显示动画，缓存与预加载共享同一个 Loader。 / Loads and renders an animation with the same loader used for preloading. */
@Composable
public fun PrismMotion(
    request: PrismMotionRequest,
    modifier: Modifier = Modifier,
    loader: PrismMotionLoader = requireNotNull(LocalPrismMotionLoader.current) {
        "Low-level com.zxhhyj.prism.motion.compose API requires an explicit PrismMotionLoader or LocalPrismMotionLoader; " +
            "use com.zxhhyj.prism.motion.PrismMotion/rememberPrismMotionState from the prism-motion module for automatic singleton loading"
    },
    contentScale: ContentScale = ContentScale.Fit,
) {
    PrismMotion(rememberPrismMotionState(request, loader), modifier, contentScale)
}

/** 按引擎的默认输出方式渲染。 / Renders through the engine's default output. */
@Composable
public fun PrismMotion(
    state: PrismMotionState,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Fit,
) {
    val renderer = state.renderer ?: return
    if (state.resource == null) return
    key(state) { renderer.Render(state, modifier, contentScale) }
}
