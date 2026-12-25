package com.zxhhyj.kap.compose

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** 每个帧源只挂一个回调；所有队列访问都限制在其持有线程上。 / One callback per frame source; all queue access is confined to its owner thread. */
internal class KtxSharedVsyncClock(
    private val postFrame: () -> Unit,
    private val removeFrame: () -> Unit,
    private val runOnOwner: (() -> Unit) -> Unit,
) {
    private class Waiter(val deadline: Long, val continuation: CancellableContinuation<Long>)

    private val waiters = ArrayList<Waiter>()
    private val ready = ArrayList<Waiter>()
    private var posted = false

    fun onFrame(frameTimeNanos: Long) {
        posted = false
        val iterator = waiters.iterator()
        while (iterator.hasNext()) {
            val waiter = iterator.next()
            if (!waiter.continuation.isActive) {
                iterator.remove()
            } else if (frameTimeNanos >= waiter.deadline) {
                iterator.remove()
                ready.add(waiter)
            }
        }
        // 先把到期的请求摘下来再恢复：紧接着的续体可能会去等下一帧。
        // Detach due requests before resuming: an immediate continuation may await another frame.
        schedule()
        for (waiter in ready) {
            if (waiter.continuation.isActive) waiter.continuation.resume(frameTimeNanos)
        }
        ready.clear()
    }

    suspend fun awaitFrame(notBeforeNanos: Long): Long = suspendCancellableCoroutine { continuation ->
        val waiter = Waiter(notBeforeNanos, continuation)
        waiters.add(waiter)
        continuation.invokeOnCancellation {
            runOnOwner {
                if (waiters.remove(waiter) && waiters.isEmpty() && posted) {
                    removeFrame()
                    posted = false
                }
            }
        }
        schedule()
    }

    private fun schedule() {
        if (waiters.isNotEmpty() && !posted) {
            posted = true
            postFrame()
        }
    }
}
