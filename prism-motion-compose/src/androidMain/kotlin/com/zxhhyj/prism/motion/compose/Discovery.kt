package com.zxhhyj.prism.motion.compose

import java.util.ServiceLoader
import com.zxhhyj.prism.motion.PrismMotionEngineFactory

internal actual fun discoveredEngineFactories(): List<PrismMotionEngineFactory> =
    ServiceLoader.load(PrismMotionEngineFactory::class.java).toList()

internal actual fun discoveredRendererFactories(): List<PrismMotionRendererFactory> =
    ServiceLoader.load(PrismMotionRendererFactory::class.java).toList()
