package com.zxhhyj.prism.motion.compose

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import com.zxhhyj.prism.motion.PrismMotionRequest

@Composable
internal fun commonPrismMotionCalls(
    request: PrismMotionRequest,
    state: PrismMotionState,
    loader: PrismMotionLoader,
    modifier: Modifier,
    contentScale: ContentScale,
) {
    PrismMotion(request)
    PrismMotion(request, loader = loader)
    PrismMotion(request, modifier, loader, contentScale)
    PrismMotion(state)
    PrismMotion(state, modifier, contentScale)
}

internal object CommonPrismMotionRenderer : PrismMotionRenderer {
    @Composable
    override fun Render(state: PrismMotionState, modifier: Modifier, contentScale: ContentScale) = Unit
}
