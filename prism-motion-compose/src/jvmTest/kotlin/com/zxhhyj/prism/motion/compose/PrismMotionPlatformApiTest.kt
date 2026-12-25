package com.zxhhyj.prism.motion.compose

import com.zxhhyj.prism.motion.PrismMotionRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PrismMotionPlatformApiTest {
    @Test
    fun onlyDefaultRenderingIsAvailableOnJvm() {
        val classLoader = javaClass.classLoader
        assertFailsWith<ClassNotFoundException> {
            Class.forName("com.zxhhyj.prism.motion.compose.PrismMotionOutput", false, classLoader)
        }
        assertFailsWith<ClassNotFoundException> {
            Class.forName("com.zxhhyj.prism.motion.compose.AndroidPrismMotionRenderer", false, classLoader)
        }
        val methods = Class.forName("com.zxhhyj.prism.motion.compose.PrismMotionKt", false, classLoader)
            .declaredMethods.filter { it.name == "PrismMotion" }
        assertEquals(2, methods.size)
        assertEquals(
            setOf(PrismMotionRequest::class.java, PrismMotionState::class.java),
            methods.map { it.parameterTypes.first() }.toSet(),
        )
    }
}
