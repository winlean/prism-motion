package com.zxhhyj.prism.motion.compose

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale

/** 支持独立 SurfaceView 输出的 Android 渲染器。 / Android renderer supporting SurfaceView output. */
public interface AndroidPrismMotionRenderer : PrismMotionRenderer {
    @Composable
    public fun RenderSurfaceView(state: PrismMotionState, modifier: Modifier, contentScale: ContentScale)
}
