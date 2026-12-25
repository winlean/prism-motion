package com.zxhhyj.kap.compose

import com.zxhhyj.kap.compose.KtxSurfaceViewLifecycle.Change
import org.junit.Assert.assertEquals
import org.junit.Test

class KtxSurfaceViewLifecycleTest {
    @Test
    fun attachOnlyAfterCreationAndValidGeometry() {
        val lifecycle = KtxSurfaceViewLifecycle()
        assertEquals(Change.Ignore, lifecycle.onChanged(120, 80))
        lifecycle.onCreated()
        assertEquals(Change.Ignore, lifecycle.onChanged(0, 0))
        assertEquals(Change.Attach, lifecycle.onChanged(120, 80))
        assertEquals(Change.Ignore, lifecycle.onChanged(120, 80))
    }

    @Test
    fun resizeRequiresNewHolderEvenIfSizeReturnsToOriginal() {
        val lifecycle = KtxSurfaceViewLifecycle()
        lifecycle.onCreated()
        assertEquals(Change.Attach, lifecycle.onChanged(120, 80))
        assertEquals(Change.Replace, lifecycle.onChanged(200, 80))
        assertEquals(Change.Ignore, lifecycle.onChanged(120, 80))
        lifecycle.onDestroyed()
        lifecycle.onCreated()
        assertEquals(Change.Ignore, lifecycle.onChanged(200, 80))
        val replacement = KtxSurfaceViewLifecycle()
        replacement.onCreated()
        assertEquals(Change.Attach, replacement.onChanged(200, 80))
    }

    @Test
    fun destructionAndCreationOnSameViewBeginANewHolderLifetime() {
        val lifecycle = KtxSurfaceViewLifecycle()
        lifecycle.onCreated()
        assertEquals(Change.Attach, lifecycle.onChanged(120, 80))
        lifecycle.onDestroyed()
        assertEquals(Change.Ignore, lifecycle.onChanged(120, 80))
        lifecycle.onCreated()
        assertEquals(Change.Attach, lifecycle.onChanged(120, 80))
    }

    @Test
    fun collapsedGeometryCannotReuseOldQueueOnExpansion() {
        val lifecycle = KtxSurfaceViewLifecycle()
        lifecycle.onCreated()
        assertEquals(Change.Attach, lifecycle.onChanged(120, 80))
        assertEquals(Change.Replace, lifecycle.onChanged(0, 80))
        assertEquals(Change.Ignore, lifecycle.onChanged(120, 80))
    }
}
