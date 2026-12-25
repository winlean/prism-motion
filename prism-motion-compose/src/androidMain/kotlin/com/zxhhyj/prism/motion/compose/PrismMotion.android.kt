package com.zxhhyj.prism.motion.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import com.zxhhyj.prism.motion.PrismMotionRequest

@Composable
public fun PrismMotion(
    request: PrismMotionRequest,
    modifier: Modifier = Modifier,
    loader: PrismMotionLoader = requireNotNull(LocalPrismMotionLoader.current) {
        "Low-level com.zxhhyj.prism.motion.compose API requires an explicit PrismMotionLoader or LocalPrismMotionLoader; " +
            "use com.zxhhyj.prism.motion.PrismMotion/rememberPrismMotionState from the prism-motion module for automatic singleton loading"
    },
    contentScale: ContentScale = ContentScale.Fit,
    output: PrismMotionOutput,
) {
    PrismMotion(rememberPrismMotionState(request, loader), modifier, contentScale, output)
}

@Composable
public fun PrismMotion(
    state: PrismMotionState,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Fit,
    output: PrismMotionOutput,
) {
    when (output) {
        PrismMotionOutput.TextureView -> PrismMotion(state, modifier, contentScale)
        PrismMotionOutput.Detached -> Box(modifier)
        PrismMotionOutput.SurfaceView -> {
            if (state.resource == null) return
            val renderer = requireNotNull(state.renderer as? AndroidPrismMotionRenderer) {
                "PrismMotionOutput.SurfaceView is not supported by engine ${state.engine?.id}; use TextureView"
            }
            key(state, output) { renderer.RenderSurfaceView(state, modifier, contentScale) }
        }
        is PrismMotionOutput.External -> throw IllegalArgumentException(
            "PrismMotionOutput $output is not implemented yet; use TextureView",
        )
    }
}
