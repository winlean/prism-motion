package com.zxhhyj.prism.motion.compose

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import com.zxhhyj.prism.motion.PrismMotionRequest
import com.zxhhyj.prism.motion.PrismMotionSurface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrismMotionPlatformApiTest {
    @Test
    fun androidHasExplicitOutputOverloadsAlongsideDefaultOverloads() {
        val classLoader = javaClass.classLoader
        val output = PrismMotionOutput::class.java
        assertEquals("com.zxhhyj.prism.motion.compose.PrismMotionOutput", output.name)
        val defaultMethods = Class.forName("com.zxhhyj.prism.motion.compose.PrismMotionKt", false, classLoader)
            .declaredMethods.filter { it.name == "PrismMotion" }
        val explicitMethods = Class.forName("com.zxhhyj.prism.motion.compose.PrismMotion_androidKt", false, classLoader)
            .declaredMethods.filter { it.name == "PrismMotion" }
        val receivers = setOf(PrismMotionRequest::class.java, PrismMotionState::class.java)
        assertEquals(2, defaultMethods.size)
        assertEquals(receivers, defaultMethods.map { it.parameterTypes.first() }.toSet())
        assertTrue(defaultMethods.none { output in it.parameterTypes })
        assertEquals(2, explicitMethods.size)
        assertEquals(receivers, explicitMethods.map { it.parameterTypes.first() }.toSet())
        assertTrue(explicitMethods.all { output in it.parameterTypes })
    }

    @Test
    fun commonRendererImplementorsDoNotNeedSurfaceViewSupport() {
        assertTrue(PrismMotionRenderer::class.java.isAssignableFrom(AndroidPrismMotionRenderer::class.java))
        assertFalse(AndroidPrismMotionRenderer::class.java.isInstance(CommonPrismMotionRenderer))
    }
}

@Composable
internal fun androidPrismMotionCalls(
    request: PrismMotionRequest,
    state: PrismMotionState,
    loader: PrismMotionLoader,
    modifier: Modifier,
    contentScale: ContentScale,
    surface: PrismMotionSurface,
) {
    PrismMotion(request)
    PrismMotion(request, modifier, loader, contentScale)
    PrismMotion(state)
    PrismMotion(state, modifier, contentScale)
    PrismMotion(request, output = PrismMotionOutput.SurfaceView)
    PrismMotion(request, modifier, loader, contentScale, PrismMotionOutput.TextureView)
    PrismMotion(request, output = PrismMotionOutput.Detached)
    PrismMotion(request, output = PrismMotionOutput.External(surface))
    PrismMotion(state, output = PrismMotionOutput.SurfaceView)
    PrismMotion(state, modifier, contentScale, PrismMotionOutput.TextureView)
    PrismMotion(state, output = PrismMotionOutput.Detached)
    PrismMotion(state, output = PrismMotionOutput.External(surface))
}
