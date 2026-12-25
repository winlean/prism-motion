package com.zxhhyj.kap.compose

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KtxHostOwnershipTest {
    @Test
    fun parkRevokesOldCallbacksAndSnapshot() {
        val hosts = KtxHostOwnership<String>()
        val old = hosts.claim()
        assertTrue(hosts.bind(old, "old pixels"))
        hosts.revoke()
        assertFalse(hosts.owns(old))
        assertFalse(hosts.bind(old, "late pixels"))
        assertNull(hosts.value())
    }

    @Test
    fun lateOldDisposeCannotClearNewOwner() {
        val hosts = KtxHostOwnership<String>()
        val old = hosts.claim()
        hosts.revoke()
        val next = hosts.claim()
        assertNotEquals(old, next)
        hosts.bind(next, "new snapshot")
        hosts.clear(old)
        hosts.release(old)
        assertTrue(hosts.owns(next))
        assertEquals("new snapshot", hosts.value())
    }

    @Test
    fun replacementRejectsOldBindWithoutNeedingDispose() {
        val hosts = KtxHostOwnership<String>()
        val old = hosts.claim()
        val next = hosts.claim()
        assertFalse(hosts.bind(old, "late old snapshot"))
        assertTrue(hosts.bind(next, "current snapshot"))
        assertEquals("current snapshot", hosts.value())
    }

    @Test
    fun disposingCurrentOwnerRevokesItsTokenPermanently() {
        val hosts = KtxHostOwnership<String>()
        val current = hosts.claim()
        hosts.bind(current, "snapshot")
        hosts.release(current)
        assertNull(hosts.value())
        assertFalse(hosts.owns(current))
        assertFalse(hosts.bind(current, "late snapshot"))
    }
}
