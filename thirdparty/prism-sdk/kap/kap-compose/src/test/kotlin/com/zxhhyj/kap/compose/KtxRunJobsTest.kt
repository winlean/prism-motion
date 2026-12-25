package com.zxhhyj.kap.compose

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KtxRunJobsTest {
    @Test
    fun parkAwaitsOuterOwnerFinallyNotJustRenderReturn() = runBlocking {
        val tracked = KtxRunJobs()
        val enteredDetach = CompletableDeferred<Unit>()
        val allowDetach = CompletableDeferred<Unit>()
        var released = false
        val owner = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    enteredDetach.complete(Unit)
                    allowDetach.await()
                    released = true
                }
            }
        }
        tracked.track(owner)
        val parking = async(start = CoroutineStart.UNDISPATCHED) { stopAndJoinKtxRuns(tracked.snapshot()) }
        enteredDetach.await()
        assertFalse(parking.isCompleted)
        assertFalse(released)
        assertEquals(listOf(owner), tracked.snapshot())
        allowDetach.complete(Unit)
        assertTrue(parking.await())
        assertTrue(released)
        assertTrue(tracked.isEmpty())
    }

    @Test
    fun duplicateTrackingAndAlreadyCompletedJobsDoNotRemainRetained() = runBlocking {
        val tracked = KtxRunJobs()
        val owner = launch { }
        tracked.track(owner)
        tracked.track(owner)
        owner.join()
        assertTrue(tracked.isEmpty())
        tracked.track(owner)
        assertTrue(tracked.isEmpty())
    }

    @Test
    fun currentRenderJobIsNeverCancelledOrJoinedByItself() = runBlocking {
        val caller = currentCoroutineContext().job
        assertFalse(stopAndJoinKtxRuns(listOf(caller)))
        assertTrue(caller.isActive)
    }
}
