package com.zxhhyj.prism.motion.engine.kap

import com.zxhhyj.prism.motion.PrismMotionPreparation
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PreparedKtxAssetTest {
    @Test
    fun decodedBudgetIsExactAndPlaybackOwnershipIsIndependent() = runBlocking<Unit> {
        val prepared = PreparedKtxAsset(KtxAnimation(2, 1, 30, listOf(
            KtxFrame(2, 1, ByteArray(8)), KtxFrame(2, 1, ByteArray(8)),
        )))
        assertEquals(16L, prepared.memorySizeBytes)
        assertEquals(PrismMotionPreparation.DECODED_FRAMES, prepared.preparation)
        val first = prepared.createResource()
        val second = prepared.createResource()
        try {
            first.seekTo(0.5f)
            first.play()
            assertEquals(0.5f, first.progress)
            assertEquals(0f, second.progress)
            assertFalse(second.isPlaying)
            assertFalse(first.hasOutput)
            prepared.release()
            first.release()
            second.play()
            second.seekTo(0.5f)
            assertTrue(second.isPlaying)
            assertEquals(0.5f, second.progress)
            assertFailsWith<IllegalStateException> { prepared.createResource() }
        } finally {
            first.release()
            second.release()
            prepared.release()
        }
    }
}
