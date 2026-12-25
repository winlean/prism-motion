package com.zxhhyj.kap.compose

import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 所有播放器共用主显示 Choreographer 上的一个回调，不排队 tick。 / All players use one callback on the main display's Choreographer; no queued ticks. */
internal object KtxVsyncClock {
    private val main = Handler(Looper.getMainLooper())
    private val callback = Choreographer.FrameCallback(::onFrame)
    private val clock: KtxSharedVsyncClock = KtxSharedVsyncClock(
        postFrame = { Choreographer.getInstance().postFrameCallback(callback) },
        removeFrame = { Choreographer.getInstance().removeFrameCallback(callback) },
        runOnOwner = { action ->
            if (Looper.myLooper() == main.looper) action() else main.post { action() }
        },
    )

    private fun onFrame(frameTimeNanos: Long) = clock.onFrame(frameTimeNanos)

    suspend fun awaitFrame(notBeforeNanos: Long): Long = withContext(Dispatchers.Main.immediate) {
        clock.awaitFrame(notBeforeNanos)
    }
}
