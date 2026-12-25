package com.zxhhyj.kap.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Properties

class KtxPlaybackDefaultsTest {
    @Test fun manifestCanDisableExperimentsEvenForDebugBuilds() {
        assertFalse(ktxExperimentOverridesAllowed(2, manifestEnabled = false))
        assertTrue(ktxExperimentOverridesAllowed(2, manifestEnabled = true))
        assertFalse(ktxExperimentOverridesAllowed(0, manifestEnabled = true))
        assertFalse(ktxExperimentOverridesAllowed(0, manifestEnabled = false))
    }
    @Test fun notificationThrottlingIsEnabledWithoutOtherExperiments() {
        val defaults = KtxDebugOptions()
        assertTrue(defaults.throttleState)
        assertNull(defaults.ringSize)
        assertFalse(defaults.initialFileUpload)
        assertFalse(defaults.residentFrames)
        assertFalse(defaults.narrowTeardown)
        assertFalse(defaults.fastCacheHit)
        assertFalse(defaults.earlyCache)
        assertFalse(defaults.measure)
        assertFalse(defaults.legacyFrameUpload)
        assertFalse(defaults.filterTest)
        assertFalse(defaults.filterAuto)
        assertFalse(defaults.nativeHue)
        assertFalse(defaults.holdFrameZero)
        assertFalse(defaults.forcePressed)
        assertFalse(defaults.filterNormal)
        org.junit.Assert.assertEquals("embedded", defaults.surfaceMode)
    }

    @Test fun unthrottledModeRemainsAvailableForDebugComparisons() {
        assertFalse(KtxDebugOptions(throttleState = false).throttleState)
    }

    @Test fun productionUploadDefaultsAndIndependentDebugOverrides() {
        assertTrue(KtxUploadOptions().initialFileUpload)
        assertTrue(KtxUploadOptions().residentFrames)
        val overrides = Properties()
        assertEquals(KtxUploadOptions(), resolveKtxUploadOptions(overrides))
        overrides.setProperty("initialFileUpload", "false")
        assertEquals(KtxUploadOptions(initialFileUpload = false), resolveKtxUploadOptions(overrides))
        overrides.setProperty("residentFrames", "false")
        assertEquals(KtxUploadOptions(initialFileUpload = false, residentFrames = false), resolveKtxUploadOptions(overrides))
        overrides.setProperty("initialFileUpload", "true")
        assertEquals(KtxUploadOptions(residentFrames = false), resolveKtxUploadOptions(overrides))
    }

    @Test fun adaptiveRingUsesDecodedBytesAndMemoryCapabilityRatherThanFrameRate() {
        assertEquals(4, adaptiveKtxRingSize(128 * 1024, 240, lowRam = false))
        assertEquals(8, adaptiveKtxRingSize(64 * 1024, 240, lowRam = false))
        assertEquals(32, adaptiveKtxRingSize(4 * 1024, 240, lowRam = false))
        assertEquals(3, adaptiveKtxRingSize(128 * 1024, 240, lowRam = true))
        assertEquals(4, adaptiveKtxRingSize(64 * 1024, 240, lowRam = true))
    }

    @Test fun adaptiveRingKeepsAffordableShortClipsFullyResidentAndBoundsHugeTextures() {
        assertEquals(24, adaptiveKtxRingSize(128 * 1024, 24, lowRam = false))
        assertEquals(12, adaptiveKtxRingSize(128 * 1024, 12, lowRam = true))
        assertEquals(3, adaptiveKtxRingSize(128 * 1024, 24, lowRam = true))
        assertEquals(2, adaptiveKtxRingSize(128 * 1024, 2, lowRam = true))
        assertEquals(1, adaptiveKtxRingSize(Int.MAX_VALUE, Int.MAX_VALUE, lowRam = false))
        assertThrows(IllegalArgumentException::class.java) { adaptiveKtxRingSize(0, 20, lowRam = false) }
    }

    @Test fun explicitModesDoNotUseAdaptiveBudgetAndUploadLengthCannotOverflow() {
        assertEquals(32, KtxPlaybackMode.Streaming().residentLayerCount(99))
        assertEquals(24, KtxPlaybackMode.Streaming(64).residentLayerCount(24))
        assertEquals(64, KtxPlaybackMode.Streaming(64).residentLayerCount(99))
        assertEquals(1, KtxPlaybackMode.Streaming(1).residentLayerCount(99))
        assertEquals(99, KtxPlaybackMode.Static.residentLayerCount(99))
        assertEquals(Int.MAX_VALUE, checkedKtxUploadLength(Int.MAX_VALUE, 1))
        assertThrows(IOException::class.java) { checkedKtxUploadLength(Int.MAX_VALUE, 2) }
        assertThrows(IOException::class.java) { checkedKtxUploadLength(0, 1) }
    }
}
