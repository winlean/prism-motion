package com.zxhhyj.kap.android

import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Test

class KtxResidentFramesTest {
    @Test fun initialFramesAndRepeatedFramesDoNotUpload() {
        val ring = KtxResidentFrames(4)
        repeat(4) { frame ->
            assertTrue(ring.present(frame, { true }, { error("already resident") }))
        }
        assertTrue(ring.present(4, { error("not resident") }, { true }))
        assertTrue(ring.present(4, { true }, { error("already resident") }))
        assertTrue(ring.present(0, { error("overwritten") }, { true }))
    }

    @Test fun failedUploadEvictsOldAndNewIdentities() {
        val ring = KtxResidentFrames(1)
        assertFalse(ring.present(1, { error("not resident") }, { false }))
        assertFalse(ring.present(1, { error("failed upload") }, { false }))
        assertTrue(ring.present(0, { error("old data may have changed") }, { true }))
    }

    @Test fun renderOnlyWsiFailurePreservesResidentIdentity() {
        val ring = KtxResidentFrames(4)
        assertFalse(ring.present(3, { false }, { error("already resident") }))
        assertTrue(ring.present(3, { true }, { error("render-only failure cannot overwrite") }))
    }

    @Test fun failedPresentAfterSubmittedUploadNeverShowsOldFrameOnSeek() {
        val ring = KtxResidentFrames(4)
        val texture = IntArray(4) { it }
        assertFalse(ring.present(4, { error("not resident") }, { slot -> texture[slot] = 4; false }))
        assertTrue(ring.present(0, { error("old frame already overwritten") }, { slot -> texture[slot] = 0; true }))
        assertEquals(0, texture[0])
        assertTrue(ring.present(0, { slot -> texture[slot] == 0 }, { error("already restored") }))
    }

    @Test fun loopsAndSeeksAlwaysPresentTheLogicalFrame() {
        for (ringSize in listOf(1, 3, 4, 8, 11)) {
            val frameCount = 11
            val ring = KtxResidentFrames(ringSize)
            val texture = IntArray(ringSize) { it }
            var uploads = 0
            for (absolute in (0..23).toList() + listOf(4, 4, 8, 1, 10, 0, 32, 11)) {
                val layer = absolute % frameCount
                assertTrue(ring.present(layer, { slot ->
                    assertEquals(layer, texture[slot])
                    true
                }, { slot ->
                    uploads++
                    texture[slot] = layer
                    true
                }))
            }
            if (ringSize == frameCount) assertEquals(0, uploads) else assertTrue(uploads > 0)
        }
    }

    @Test fun readFailureInvalidatesSlot() {
        val ring = KtxResidentFrames(1)
        try {
            ring.present(1, { error("not resident") }, { throw java.io.IOException() })
            error("expected failure")
        } catch (_: java.io.IOException) {
            assertTrue(ring.present(0, { error("invalid slot") }, { true }))
        }
    }
}
