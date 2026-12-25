package com.zxhhyj.prism.motion.compose

import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.zxhhyj.prism.motion.PrismMotionRequest
import com.zxhhyj.prism.motion.PrismMotionStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * 组合预留的唯一所有者：构造仅非阻塞 claim，提交才配置播放，遗弃/遗忘也必定关闭。
 * Sole owner of a composition reservation: nonblocking claim during construction, playback only after commit, close on abandon/forget.
 */
internal class PrismMotionStateOwner(
    private val request: PrismMotionRequest,
    private val loader: PrismMotionLoader,
) : RememberObserver {
    private var owned: PrismMotionResult.Success? = null
    private var remembered = false
    private var disposed = false
    internal val hasMemoryClaim: Boolean
    internal var state: PrismMotionState by mutableStateOf(
        PrismMotionState(request, null, null, null, PrismMotionStatus.Preparing),
    )
        private set

    init {
        val claimed = loader.tryClaimMemory(request)
        hasMemoryClaim = claimed != null
        owned = claimed
        try {
            if (claimed != null) state = ready(claimed)
        } catch (error: Throwable) {
            // 初始化失败时还没有注册 RememberObserver，必须自行归还。
            // Initialization failure precedes RememberObserver registration, so return the claim here.
            claimed?.close()
            throw error
        }
    }

    override fun onRemembered() {
        if (disposed || remembered) return
        remembered = true
        try {
            owned?.commitRememberedPlayback()
        } catch (cancelled: CancellationException) {
            dispose()
            throw cancelled
        } catch (error: Throwable) {
            dispose()
            state = failed(error)
        }
    }

    override fun onAbandoned() { dispose() }
    override fun onForgotten() { dispose() }

    /** 命中预留时绝不并行 execute；取消和晚到结果仍沿用原有单一所有权规则。 / A reservation never executes again; cancellation/late results retain single ownership. */
    internal suspend fun loadIfNeeded() {
        if (hasMemoryClaim || disposed || !remembered) return
        when (val result = loader.execute(request)) {
            is PrismMotionResult.Error -> {
                currentCoroutineContext().ensureActive()
                if (!disposed) state = failed(result.error)
            }
            is PrismMotionResult.Success -> {
                try {
                    currentCoroutineContext().ensureActive()
                    if (disposed) return
                    owned = result
                    state = ready(result)
                    awaitCancellation()
                } finally {
                    if (owned === result) owned = null
                    result.close()
                }
            }
        }
    }

    private fun dispose() {
        if (disposed) return
        disposed = true
        remembered = false
        val result = owned
        owned = null
        // 遗弃时不要读写该未提交组合创建的 Snapshot 状态；只关闭普通字段持有的租约。
        // Abandonment must not access snapshot state created by uncommitted composition; close the plain-field lease only.
        result?.close()
    }

    private fun ready(result: PrismMotionResult.Success): PrismMotionState = PrismMotionState(
        request, result.engine, result.resource, result.renderer, PrismMotionStatus.Ready, result,
    )

    private fun failed(error: Throwable): PrismMotionState =
        PrismMotionState(request, null, null, null, PrismMotionStatus.Failed(error))
}
