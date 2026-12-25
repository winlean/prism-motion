package com.zxhhyj.prism.motion

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import com.zxhhyj.prism.motion.compose.LocalPrismMotionLoader
import com.zxhhyj.prism.motion.compose.PrismMotionLoader
import com.zxhhyj.prism.motion.compose.PrismMotionState
import com.zxhhyj.prism.motion.compose.PrismMotion as CorePrismMotion
import com.zxhhyj.prism.motion.compose.rememberPrismMotionState as coreRememberPrismMotionState

/** 自动使用应用级加载器；显式参数优先于 Local，最后使用内置单例。 / Uses the app singleton after an explicit loader or composition-local override. */
@Composable
public fun PrismMotion(
    request: PrismMotionRequest,
    modifier: Modifier = Modifier,
    loader: PrismMotionLoader? = null,
    contentScale: ContentScale = ContentScale.Fit,
) {
    CorePrismMotion(
        request = request,
        modifier = modifier,
        loader = resolvePrismMotionLoader(loader),
        contentScale = contentScale,
    )
}

/** 只展示已有状态，不创建加载器，也不改变状态或资源的所有权。 / Displays existing state without creating a loader or changing resource ownership. */
@Composable
public fun PrismMotion(
    state: PrismMotionState,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Fit,
) {
    CorePrismMotion(state = state, modifier = modifier, contentScale = contentScale)
}

/** 取得独立播放状态；退出组合只归还本次租约，不关闭应用级加载器。 / Acquires independent playback state; disposal returns its lease without shutting down the app loader. */
@Composable
public fun rememberPrismMotionState(
    request: PrismMotionRequest,
    loader: PrismMotionLoader? = null,
): PrismMotionState = coreRememberPrismMotionState(request, resolvePrismMotionLoader(loader))

@Composable
private fun resolvePrismMotionLoader(loader: PrismMotionLoader?): PrismMotionLoader =
    loader ?: LocalPrismMotionLoader.current ?: defaultPrismMotionLoader()

@Composable
internal expect fun defaultPrismMotionLoader(): PrismMotionLoader
