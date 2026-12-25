package com.zxhhyj.prism.motion

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import com.zxhhyj.prism.motion.compose.PrismMotionLoader
import com.zxhhyj.prism.motion.compose.PrismMotionOutput
import com.zxhhyj.prism.motion.compose.PrismMotionState
import com.zxhhyj.prism.motion.compose.PrismMotion as CorePrismMotion

@Composable
public fun PrismMotion(
    request: PrismMotionRequest,
    modifier: Modifier = Modifier,
    loader: PrismMotionLoader? = null,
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
    CorePrismMotion(state = state, modifier = modifier, contentScale = contentScale, output = output)
}
