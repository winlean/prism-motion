package com.zxhhyj.prism.motion.engine.vap

import com.zxhhyj.prism.motion.PrismEngineId
import com.zxhhyj.prism.motion.PrismMotionEngineFactory
import com.zxhhyj.prism.motion.compose.PrismMotionRendererFactory
import java.util.ServiceLoader
import kotlin.test.Test
import kotlin.test.assertTrue

class ServiceLoaderTest {
    @Test
    fun serviceFileRegistersEngineAndRendererFactories() {
        val engineIds = ServiceLoader.load(PrismMotionEngineFactory::class.java, javaClass.classLoader)
            .map { it.id }.toSet()
        val rendererIds = ServiceLoader.load(PrismMotionRendererFactory::class.java, javaClass.classLoader)
            .map { it.id }.toSet()
        assertTrue(PrismEngineId("vap") in engineIds)
        assertTrue(PrismEngineId("vap") in rendererIds)
    }
}
