package com.zxhhyj.kap.compose

import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KtxSharedVsyncClockTest {
    @Test
    fun concurrentRequestsShareOneCallbackAndRespectTheirOwnDeadlines() = runBlocking {
        val frames = FakeFrames()
        val first = async(start = CoroutineStart.UNDISPATCHED) { frames.clock.awaitFrame(100) }
        val second = async(start = CoroutineStart.UNDISPATCHED) { frames.clock.awaitFrame(100) }
        val later = async(start = CoroutineStart.UNDISPATCHED) { frames.clock.awaitFrame(250) }
        assertEquals(1, frames.posts)

        frames.tick(100)
        assertEquals(100L, first.await())
        assertEquals(100L, second.await())
        assertFalse(later.isCompleted)
        assertEquals(2, frames.posts)
        frames.tick(200)
        assertFalse(later.isCompleted)
        assertEquals(3, frames.posts)
        frames.tick(300)
        assertEquals(300L, later.await())
        assertFalse(frames.posted)
        assertEquals(3, frames.posts)
    }

    @Test
    fun immediateContinuationCannotConsumeTheSameTickAgain() = runBlocking {
        val frames = FakeFrames()
        val repeated = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            listOf(frames.clock.awaitFrame(0), frames.clock.awaitFrame(0))
        }
        val once = async(start = CoroutineStart.UNDISPATCHED) { frames.clock.awaitFrame(0) }
        frames.tick(100)
        assertEquals(100L, once.await())
        assertFalse(repeated.isCompleted)
        assertEquals(2, frames.posts)
        frames.tick(200)
        assertEquals(listOf(100L, 200L), repeated.await())
        assertFalse(frames.posted)
    }

    @Test
    fun cancellationRemovesOnlyItsRequestAndStopsWhenIdle() = runBlocking {
        val frames = FakeFrames()
        val first = async(start = CoroutineStart.UNDISPATCHED) { frames.clock.awaitFrame(100) }
        val second = async(start = CoroutineStart.UNDISPATCHED) { frames.clock.awaitFrame(200) }
        first.cancel()
        assertTrue(frames.posted)
        assertEquals(0, frames.removes)
        second.cancel()
        assertFalse(frames.posted)
        assertEquals(1, frames.removes)
        first.join()
        second.join()
    }

    @Test
    fun offOwnerCancellationCleanupCannotRemoveAReplacementCallback() = runBlocking {
        val frames = FakeFrames()
        val old = async(start = CoroutineStart.UNDISPATCHED) { frames.clock.awaitFrame(0) }
        thread { old.cancel() }.join()
        val replacement = async(start = CoroutineStart.UNDISPATCHED) { frames.clock.awaitFrame(200) }
        // 一次 tick 可能在持有线程清理之前就退役掉已取消的请求。
        // A tick may retire the cancelled request before its owner-thread cleanup runs.
        frames.tick(100)
        frames.drainOwner()
        assertTrue(frames.posted)
        assertEquals(0, frames.removes)
        frames.tick(200)
        assertEquals(200L, replacement.await())
        assertFalse(frames.posted)
        old.join()
    }

    @Test
    fun anImmediateContinuationCanCancelAnotherReadyRequest() = runBlocking {
        val frames = FakeFrames()
        lateinit var other: Deferred<Long>
        val first = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            frames.clock.awaitFrame(0).also { other.cancel() }
        }
        other = async(start = CoroutineStart.UNDISPATCHED) { frames.clock.awaitFrame(0) }
        frames.tick(100)
        assertEquals(100L, first.await())
        other.join()
        assertTrue(other.isCancelled)
        assertFalse(frames.posted)
    }

    @Test
    fun mixedPlayerRatesShareRefreshesWithoutEarlyWakeups() = runBlocking {
        val frames = FakeFrames()
        fun player(fps: Int, count: Int) = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            val timeline = KtxFrameTimeline(fps)
            var deadline = 0L
            List(count) {
                val now = frames.clock.awaitFrame(deadline)
                timeline.advance(now, playing = true).also { frame ->
                    deadline = timeline.nextDeadline(now, frame)
                }
            }
        }
        val thirty = player(30, 31)
        val sixty = player(60, 61)
        repeat(61) { tick -> frames.tick(tick * 1_000_000_000L / 60) }
        assertEquals((0L..30L).toList(), thirty.await())
        assertEquals((0L..60L).toList(), sixty.await())
        assertEquals(61, frames.posts)
        assertFalse(frames.posted)
    }

    @Test
    fun independentFrameSourcesDoNotShareRequestsOrTimestamps() = runBlocking {
        val first = FakeFrames()
        val second = FakeFrames()
        val a = async(start = CoroutineStart.UNDISPATCHED) { first.clock.awaitFrame(0) }
        val b = async(start = CoroutineStart.UNDISPATCHED) { second.clock.awaitFrame(0) }
        first.tick(123)
        assertEquals(123L, a.await())
        assertFalse(b.isCompleted)
        second.tick(456)
        assertEquals(456L, b.await())
        assertFalse(first.posted)
        assertFalse(second.posted)
    }

    private class FakeFrames {
        private val owner = Thread.currentThread()
        private val pending = ConcurrentLinkedQueue<() -> Unit>()
        var posts = 0
            private set
        var removes = 0
            private set
        var posted = false
            private set
        val clock = KtxSharedVsyncClock(
            postFrame = {
                check(!posted)
                posted = true
                posts++
            },
            removeFrame = {
                check(posted)
                posted = false
                removes++
            },
            runOnOwner = { action ->
                if (Thread.currentThread() === owner) action() else pending.add(action)
            },
        )

        fun tick(time: Long) {
            check(posted)
            posted = false
            clock.onFrame(time)
        }

        fun drainOwner() {
            while (true) (pending.poll() ?: return).invoke()
        }
    }
}
