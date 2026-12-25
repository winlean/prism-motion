package com.zxhhyj.prism.motion.compose

import com.zxhhyj.prism.motion.PrismMotionEngineFactory

internal expect fun discoveredEngineFactories(): List<PrismMotionEngineFactory>
internal expect fun discoveredRendererFactories(): List<PrismMotionRendererFactory>
