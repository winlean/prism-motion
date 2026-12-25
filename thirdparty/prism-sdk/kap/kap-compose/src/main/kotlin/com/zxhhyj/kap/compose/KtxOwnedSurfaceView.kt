package com.zxhhyj.kap.compose

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@Composable
internal fun KtxOwnedSurfaceView(animationState: KtxAnimationState, modifier: Modifier) {
    val context = LocalContext.current
    var generation by remember { mutableIntStateOf(0) }
    key(generation) {
        val scope = rememberCoroutineScope()
        val owner = remember(context, scope, animationState) {
            KtxSurfaceViewOwner(context, scope, animationState) { generation++ }
        }
        AndroidView(
            factory = { viewContext ->
                SurfaceView(viewContext).apply {
                    setZOrderOnTop(true)
                    holder.setFormat(PixelFormat.TRANSLUCENT)
                    owner.bind(this)
                }
            },
            modifier = modifier,
            onReset = null,
            onRelease = { view ->
                view.holder.removeCallback(owner)
                owner.dispose()
            },
            update = {},
        )
    }
}

private class KtxSurfaceViewOwner(
    private val context: Context,
    private val scope: CoroutineScope,
    private val animationState: KtxAnimationState,
    private val replaceView: () -> Unit,
) : SurfaceHolder.Callback2 {
    private class Lease(val epoch: Long, val surface: Surface) {
        val redrawFinished = CompletableDeferred<Unit>()
    }

    private val lifecycle = KtxSurfaceViewLifecycle()
    private val handler = Handler(Looper.getMainLooper())
    private var ownerToken = -1L
    private var disposed = false
    private var view: SurfaceView? = null
    private var lease: Lease? = null
    private var surfaceJob: Job? = null

    fun bind(view: SurfaceView) {
        this.view = view
        ownerToken = animationState.registerOwnedHost()
        view.holder.addCallback(this)
    }

    private fun isCurrentOwner(): Boolean = !disposed && animationState.ownsOwnedHost(ownerToken)
    private fun isCurrentLease(current: Lease): Boolean = isCurrentOwner() && lease === current && current.surface.isValid

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (!isCurrentOwner()) return
        invalidateLease()
        lifecycle.onCreated()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (!isCurrentOwner()) return
        when (lifecycle.onChanged(width, height)) {
            KtxSurfaceViewLifecycle.Change.Ignore -> Unit
            KtxSurfaceViewLifecycle.Change.Attach -> startLease(holder.surface, width, height)
            KtxSurfaceViewLifecycle.Change.Replace -> {
                // 尺寸改变后的队列仍可能把上一块缓冲交给 PixelCopy。
                // A resized queue could still yield its previous buffer to PixelCopy.
                invalidateLease()
                replaceView()
            }
        }
    }

    private fun startLease(surface: Surface, width: Int, height: Int) {
        val previousJob = surfaceJob
        surfaceJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (!animationState.registerOwnedJob(ownerToken, currentCoroutineContext().job)) return@launch
            currentCoroutineContext().ensureActive()
            val epoch = animationState.onSurfaceAttached(
                width = width,
                height = height,
                hostToken = ownerToken,
                proof = KtxOutputProof.FreshSurfaceView,
            )
            if (epoch < 0L) return@launch
            val current = Lease(epoch, surface)
            lease = current
            try {
                previousJob?.cancelAndJoin()
                if (!isCurrentLease(current)) return@launch
                coroutineScope {
                    val readiness = launch { confirmReadableBuffer(current) }
                    try {
                        animationState.runSurface(context, surface, epoch)
                    } finally {
                        readiness.cancel()
                    }
                }
            } finally {
                current.redrawFinished.complete(Unit)
                if (!disposed && lease === current && !animationState.ownsOwnedHost(ownerToken)) {
                    // 已 park 或已被替换的宿主可能一直挂载到下一次 Compose 更新。
                    // A parked or replaced owner may remain mounted until the next Compose update.
                    view?.visibility = View.INVISIBLE
                }
            }
        }
    }

    private suspend fun confirmReadableBuffer(current: Lease) {
        val output = animationState.awaitSurfaceViewSubmission(current.epoch)
        if (!isCurrentLease(current)) return
        // 只要帧已入队就放行平台重绘事务；PixelCopy 是独立的就绪检查，
        // 并不能证明合成器的锁存或扫描输出。
        // Unblock the platform redraw transaction once a frame is queued; PixelCopy is a
        // separate readiness check and does not certify the compositor's latch or scanout.
        current.redrawFinished.complete(Unit)
        withTimeoutOrNull(2_000L) {
            repeat(8) { attempt ->
                if (!isCurrentLease(current)) return@withTimeoutOrNull
                val result = copyPixel(current.surface)
                if (!isCurrentLease(current)) return@withTimeoutOrNull
                when (result) {
                    PixelCopy.SUCCESS -> {
                        animationState.onSurfaceViewBufferReadable(output)
                        return@withTimeoutOrNull
                    }
                    PixelCopy.ERROR_SOURCE_INVALID, PixelCopy.ERROR_DESTINATION_INVALID -> return@withTimeoutOrNull
                }
                if (attempt < 7) delay(32L)
            }
        }
    }

    private suspend fun copyPixel(surface: Surface): Int = suspendCancellableCoroutine { continuation ->
        val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        try {
            PixelCopy.request(surface, bitmap, { result ->
                // PixelCopy 本身不可取消；这块位图只由它最终的回调负责。
                // PixelCopy itself is not cancellable; only its eventual callback owns this bitmap.
                bitmap.recycle()
                if (continuation.isActive) continuation.resumeWith(Result.success(result))
            }, handler)
        } catch (_: IllegalArgumentException) {
            bitmap.recycle()
            continuation.resumeWith(Result.success(PixelCopy.ERROR_SOURCE_INVALID))
        }
    }

    override fun surfaceRedrawNeeded(holder: SurfaceHolder) = Unit // API 29+ calls the asynchronous variant.

    override fun surfaceRedrawNeededAsync(holder: SurfaceHolder, drawingFinished: Runnable) {
        val current = lease?.takeIf(::isCurrentLease)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                if (current != null) withTimeoutOrNull(3_000L) { current.redrawFinished.await() }
            } finally {
                withContext(NonCancellable + Dispatchers.Default) { drawingFinished.run() }
            }
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        lifecycle.onDestroyed()
        invalidateLease()
    }

    private fun invalidateLease() {
        val current = lease ?: return
        lease = null
        animationState.onSurfaceDestroyed(current.epoch)
        surfaceJob?.cancel()
        current.redrawFinished.complete(Unit)
        // holder 拥有 Java Surface；必须在本次回调返回前停止原生生产方访问。
        // The holder owns the Java Surface; stop native producer access before this callback returns.
        animationState.awaitSurfaceAccessRetired()
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        invalidateLease()
        animationState.unregisterOwnedHost(ownerToken)
        view = null
    }
}
