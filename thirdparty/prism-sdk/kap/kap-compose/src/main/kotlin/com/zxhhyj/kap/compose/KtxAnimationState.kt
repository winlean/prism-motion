package com.zxhhyj.kap.compose

import android.content.Context
import android.util.Log
import android.view.Surface
import androidx.compose.runtime.Stable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.zxhhyj.kap.android.KtxAnimationComposition
import com.zxhhyj.kap.android.KtxPlaybackMode
import com.zxhhyj.kap.android.KtxPlayerStatus
import com.zxhhyj.kap.android.KtxSurfacePlayer
import com.zxhhyj.kap.android.KtxDebugOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * PAGView 语义的播放句柄：由调用方持有/提升，通过 [KtxAnimation] 挂载渲染 Surface。
 * Surface 摘除后保留引擎与纹理，下次挂载只重建交换链。
 *
 * PAGView-style playback handle: own it, hoist it, and attach a render Surface
 * through [KtxAnimation]. Detaching the Surface keeps the engine and its uploaded
 * textures so the next attachment only rebuilds the swapchain.
 */
@Stable
public class KtxAnimationState(
    public val composition: KtxAnimationComposition,
    public val playbackMode: KtxPlaybackMode = KtxPlaybackMode.Static,
    /** 呈现帧率覆盖；`null` 跟随 KTX2 元数据。 / Present-rate override; `null` follows the KTX2 metadata. */
    public val fps: Int? = null,
) {
    public var status: KtxPlayerStatus by mutableStateOf(KtxPlayerStatus.Idle)
        private set

    /**
     * 当前 TextureView 已在一次硬件 UI 帧提交时提交了帧并消费了新缓冲；显式 SurfaceView 则已在
     * 其新建的 Surface 上提交了可读帧。两者都不代表物理屏幕的呈现时序。实验性宿主恒为 false，
     * 输出被替换时重置。
     *
     * The current TextureView has submitted a frame and consumed a new buffer at a hardware UI
     * frame commit; an explicit SurfaceView has submitted a readable frame on its fresh Surface.
     * Neither proves physical-display timing. False for experimental hosts, and reset on replacement.
     */
    public var hasDisplayContent: Boolean by mutableStateOf(false)
        private set

    /** 输出被替换或失效时即变化，即使它的下一帧还没到。 / Changes whenever the output is replaced or invalidated, even before its next frame. */
    public var displayContentGeneration: Long by mutableLongStateOf(0L)
        private set

    private val hostOwnership = KtxHostOwnership<() -> ImageBitmap?>()

    /**
     * 当前 TextureView 最近一帧的像素副本；SurfaceView 不支持同步抓帧，返回 null。
     * 只在主线程调用，用于内存缓存（对齐 Coil 的已解码像素缓存）。
     */
    public fun captureFrame(): ImageBitmap? = hostOwnership.value()?.invoke()

    internal fun registerOwnedHost(): Long {
        val jobs: List<Job>
        val token: Long
        synchronized(this) {
            if (disposed || parking) return -1L
            if (displayContent.output != null) invalidateSurface()
            jobs = runJobs.snapshot()
            token = hostOwnership.claim()
        }
        jobs.forEach { it.cancel() }
        return token
    }

    internal fun ownsOwnedHost(token: Long): Boolean = synchronized(this) {
        !disposed && !parking && hostOwnership.owns(token)
    }

    internal fun bindFrameSnapshot(token: Long, snapshot: () -> ImageBitmap?) {
        synchronized(this) { if (!disposed && !parking) hostOwnership.bind(token, snapshot) }
    }

    internal fun unregisterOwnedHost(token: Long) {
        hostOwnership.release(token)
    }

    internal fun registerOwnedJob(token: Long, job: Job): Boolean = synchronized(this) {
        if (!ownsOwnedHost(token)) false else { trackRunJob(job); true }
    }

    private fun trackRunJob(job: Job) { runJobs.track(job) }

    public var isPlaying: Boolean by mutableStateOf(false)
        private set

    private var progressValue by mutableFloatStateOf(0f)

    /**
     * 归一化进度；赋值等同 PAGView 的 `setProgress`，播放中约 10Hz 刷新。
     *
     * Normalized progress in `[0, 1]`; assigning seeks like PAGView's
     * `setProgress`. Also updated at ~10 Hz while playing.
     */
    public var progress: Float
        get() = progressValue
        set(value) {
            seekTo(value)
        }

    /**
     * 额外重复次数：`-1` 无限，`0` 播一次，`n > 0` 共播 `n + 1` 次；下一帧生效。
     *
     * Extra plays after the first one. `-1` loops forever, `0` plays once,
     * `n > 0` plays `n + 1` times. Changing it takes effect on the next frame.
     */
    public var repeatCount: Int = 0

    /** 播放回调（worker 线程）。 / Playback callbacks; invoked on the playback worker thread. */
    @Volatile
    public var listener: KtxAnimationListener? = null

    /** 单次播放时长。 / Single-play duration derived from frame count and composition fps. */
    public val durationMs: Long
        get() = composition.frameCount.toLong() * 1000L / (fps ?: composition.fps).coerceAtLeast(1)

    /** 成功提交帧数，约 10 Hz 发布一次。 / Successful submission count, published at ~10 Hz. */
    public var presentedCount: Long by mutableLongStateOf(0L)
        private set

    internal val playing = MutableStateFlow(false)
    @Volatile
    internal var surfaceDestroyed: Boolean = false
    @Volatile
    private var session: KtxSurfacePlayer? = null
    private val releaseCompletion = CompletableDeferred<Unit>()
    @Volatile
    private var started = false
    @Volatile
    private var surfaceEpoch: Long = 0L
    @Volatile
    private var disposed: Boolean = false
    private val pendingSeek = AtomicReference<Float?>(null)
    /** 精确的逻辑播放位置归持有会话互斥锁的一方，跨 Surface 亦然。 / Exact logical position belongs to the session-mutex owner, including across Surfaces. */
    private val playbackCheckpoint = KtxPlaybackCheckpoint()
    /** 精确计数与受节流的 Compose 快照分开维护，跨 Surface 亦然。 / Exact count is separate from the throttled Compose snapshot, including across Surfaces. */
    private val submittedCount = AtomicLong()
    private val surfaceVersion = MutableStateFlow(0L)
    private val seekVersion = MutableStateFlow(0L)
    private val engineLock = Any()
    private val transitionMutex = Mutex()
    private val sessionMutex = Mutex()
    private val runJobs = KtxRunJobs()
    @Volatile private var parking = false
    private var externalHostUsed = false
    @Volatile private var gpuPrepared = false
    private val surfaceLock = Any()
    private val displayContent = KtxDisplayContentGate()
    private val readableOutput = MutableStateFlow<KtxSurfaceOutput?>(null)
    private var boundSurfaceEpoch: Long? = null // Guarded by surfaceLock.
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    @Volatile
    private var outputRevision = 0L

    /** 恢复播放，不释放引擎。 / Resume playback without releasing the engine. */
    public fun play() {
        applyPlaying(true)
    }

    /** 暂停播放，不释放引擎。 / Pause playback without releasing the engine. */
    public fun pause() {
        applyPlaying(false)
    }

    /** 暂停并回到第 0 帧（PAGView stop 语义）。 / Pause and seek back to the first frame. */
    public fun stop() {
        pause()
        seekTo(0f)
    }

    public fun toggle() {
        applyPlaying(!isPlaying)
    }

    /** 按归一化进度跳转，播放中与暂停时都可用。 / Seek to a normalized progress; works while playing and while paused. */
    public fun seekTo(progress: Float) {
        val target = progress.coerceIn(0f, 1f)
        pendingSeek.set(target)
        progressValue = target
        seekVersion.value++
    }

    internal fun applyPlaying(playing: Boolean) {
        isPlaying = playing
        this.playing.value = playing
    }

    internal fun onSurfaceAttached(
        width: Int,
        height: Int,
        initialTimestamp: Long = 0L,
        hostToken: Long? = null,
        proof: KtxOutputProof = KtxOutputProof.TextureView,
    ): Long {
        synchronized(this) {
            if (disposed || parking ||
                (hostToken != null && !hostOwnership.owns(hostToken)) ||
                (hostToken == null && hostOwnership.hasOwner())
            ) return -1L
            if (hostToken == null) externalHostUsed = true
            surfaceEpoch += 1
            surfaceDestroyed = false
            status = KtxPlayerStatus.Preparing
            surfaceWidth = width
            surfaceHeight = height
            outputRevision = 0L
            displayContent.reset(KtxSurfaceOutput(surfaceEpoch, outputRevision, initialTimestamp, proof))
            readableOutput.value = null
            hasDisplayContent = false
            displayContentGeneration++
            surfaceVersion.value++
            return surfaceEpoch
        }
    }

    internal fun awaitingDisplayOutput(epoch: Long): KtxSurfaceOutput? = synchronized(this) {
        if (!ownsSurface(epoch) || !displayContent.needsConsumption) null else displayContent.output
    }

    internal fun onDisplayBufferConsumed(output: KtxSurfaceOutput, timestamp: Long) {
        synchronized(this) {
            if (!ownsSurface(output.epoch)) return
            displayContent.onConsumed(output, timestamp)
            hasDisplayContent = displayContent.hasDisplayContent
        }
    }

    internal suspend fun awaitSurfaceViewSubmission(epoch: Long): KtxSurfaceOutput =
        checkNotNull(readableOutput.first { it?.epoch == epoch })

    internal fun onSurfaceViewBufferReadable(output: KtxSurfaceOutput) {
        synchronized(this) {
            if (!ownsSurface(output.epoch)) return
            displayContent.onReadableBuffer(output)
            hasDisplayContent = displayContent.hasDisplayContent
        }
    }

    private fun onFrameSubmitted(output: KtxSurfaceOutput) {
        synchronized(this) {
            if (!ownsSurface(output.epoch)) return
            displayContent.onSubmitted(output)
            if (displayContent.needsReadableBuffer && readableOutput.value != output) {
                readableOutput.value = output
            }
            hasDisplayContent = displayContent.hasDisplayContent
        }
    }

    internal fun onSurfaceDestroyed(epoch: Long) {
        // 旧 Surface 迟到的 destroy 回调不能把已经接管的新会话停掉。
        // Late destroy callbacks from a previous Surface must not kill the new
        // session that already attached.
        synchronized(this) {
            if (epoch != surfaceEpoch) return
            surfaceDestroyed = true
            displayContent.invalidate()
            readableOutput.value = null
            hasDisplayContent = false
            displayContentGeneration++
            surfaceVersion.value++
            if (status == KtxPlayerStatus.Ready || status == KtxPlayerStatus.Preparing) {
                status = KtxPlayerStatus.Idle
            }
            started = false
        }
    }

    private fun ownsSurface(epoch: Long): Boolean =
        !disposed && !parking && !surfaceDestroyed && epoch == surfaceEpoch

    /** SurfaceHolder 要求生产方在销毁回调返回前停止访问 holder。 / SurfaceHolder requires the producer to stop accessing the holder before destruction returns. */
    internal fun awaitSurfaceAccessRetired() {
        synchronized(surfaceLock) { }
    }

    internal suspend fun runSurface(
        context: Context,
        surface: Surface,
        epoch: Long,
    ) {
        val ownerJob = currentCoroutineContext().job
        synchronized(this) {
            if (!ownsSurface(epoch)) return
            trackRunJob(ownerJob)
        }
        sessionMutex.withLock {
            val surfaceStartedAt = System.nanoTime()
            if (!ownsSurface(epoch)) return@withLock
            val engine = withContext(Dispatchers.Default) { ensureSession(context) } ?: return@withLock
            try {
                withContext(Dispatchers.Default.limitedParallelism(1)) {
                    if (!publishStatus(KtxPlayerStatus.Preparing, epoch)) return@withContext
                    if (!started) {
                        listener?.onStart()
                        started = true
                    }
                    val attachState = synchronized(surfaceLock) {
                        attachKtxSurfaceIfCurrent(
                            isCurrent = { ownsSurface(epoch) && surface.isValid },
                            attach = {
                                boundSurfaceEpoch = epoch
                                engine.attach(surface, surfaceWidth, surfaceHeight)
                            },
                        )
                    }
                    when (attachState) {
                        KtxSurfaceAttachResult.Stale -> return@withContext
                        KtxSurfaceAttachResult.Failed -> throw IllegalStateException("nativeSetOutputSurface failed")
                        KtxSurfaceAttachResult.Attached -> Unit
                    }
                    runInterruptible(Dispatchers.IO) { engine.upload() }
                    gpuPrepared = true
                    if (!ownsSurface(epoch)) return@withContext
                    val debug = KtxDebugOptions.load(context)
                    withContext(renderDispatcher) {
                        runLoop(engine, epoch, surfaceStartedAt, debug)
                    }
                }
            } catch (e: CancellationException) {
                if (epoch == surfaceEpoch && presentedCount == 0L) listener?.onCancel()
                throw e
            } catch (t: Exception) {
                // 旧 Surface 的失败不能污染后来接管的新输出。 / An obsolete Surface must not fail its replacement.
                if (ownsSurface(epoch) && surface.isValid && publishStatus(KtxPlayerStatus.Failed(t), epoch)) {
                    Log.e(TAG, "KTX animation failed", t)
                    listener?.onError(t)
                }
            } finally {
                withContext(NonCancellable + Dispatchers.Default) {
                    synchronized(surfaceLock) {
                        presentedCount = submittedCount.get()
                        // 会话互斥锁把后继者排除在外；即使逻辑纪元已被撤销，也要退役这次原生绑定。
                        // The session mutex excludes the successor; retire this native binding even after its logical epoch was revoked.
                        if (boundSurfaceEpoch == epoch) {
                            engine.detachOutput()
                            boundSurfaceEpoch = null
                        }
                    }
                }
            }
        }
    }

    private fun ensureSession(context: Context): KtxSurfacePlayer? = synchronized(engineLock) {
        if (disposed) null else session ?: KtxSurfacePlayer(context, composition, playbackMode).also { session = it }
    }

    /** 在无用户 Surface 时完成纹理上传；没有输出、帧计数或可显示门控。 / Uploads textures without a user Surface, output acknowledgement or frame count. */
    public suspend fun prepare(context: Context) {
        transitionMutex.withLock {
            synchronized(this) {
                check(!disposed && !parking) { "KTX state is unavailable" }
                check(runJobs.isEmpty()) { "Prepare must run before attaching an output" }
            }
            sessionMutex.withLock {
                try {
                    withContext(Dispatchers.IO) {
                        val engine = checkNotNull(ensureSession(context)) { "KTX state is released" }
                        runInterruptible { engine.upload() }
                        currentCoroutineContext().ensureActive()
                        check(!disposed) { "KTX state was released during preparation" }
                        gpuPrepared = true
                    }
                } catch (e: CancellationException) {
                    closePreparedSession()
                    throw e
                } catch (e: Throwable) {
                    closePreparedSession()
                    throw e
                }
            }
        }
    }

    private suspend fun closePreparedSession() {
        withContext(NonCancellable + Dispatchers.IO) {
            val engine = synchronized(engineLock) { session.also { session = null } }
            synchronized(surfaceLock) { engine?.close() }
            gpuPrepared = false
        }
    }

    /** 撤销旧宿主并等待原生解绑后重置；实验外部宿主不满足可撤销契约。 / Revokes old hosts, awaits native detach and resets; experimental external hosts are not poolable. */
    public suspend fun parkAndReset(): Boolean {
        val jobs: List<Job>
        val reusable: Boolean
        synchronized(this) {
            if (disposed || parking) return false
            parking = true
            reusable = !externalHostUsed && status !is KtxPlayerStatus.Failed
            invalidateForTransition()
            listener = null
            jobs = runJobs.snapshot()
        }
        val caller = currentCoroutineContext().job
        if (jobs.any { it === caller }) {
            release()
            return false
        }
        try {
            return withContext(Dispatchers.Default) {
                transitionMutex.withLock {
                    check(stopAndJoinKtxRuns(jobs, caller)) { "Cannot park the current render job" }
                    sessionMutex.withLock parked@{
                        withContext(Dispatchers.IO) {
                            synchronized(surfaceLock) {
                                session?.let { engine ->
                                    engine.detachOutput()
                                    check(engine.trimUploadResources()) { "KTX output retirement failed" }
                                }
                            }
                        }
                        synchronized(this@KtxAnimationState) {
                            if (disposed || !reusable) return@parked false
                            applyPlaying(false)
                            pendingSeek.set(null)
                            playbackCheckpoint.restart()
                            progressValue = 0f
                            submittedCount.set(0L)
                            presentedCount = 0L
                            repeatCount = 0
                            started = false
                            surfaceWidth = 0
                            surfaceHeight = 0
                            outputRevision = 0L
                            seekVersion.value = 0L
                            status = KtxPlayerStatus.Idle
                            parking = false
                            gpuPrepared
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            release()
            throw e
        } catch (e: Exception) {
            release()
            return false
        } catch (e: Throwable) {
            release()
            throw e
        }
    }

    private fun invalidateForTransition() {
        hostOwnership.revoke()
        invalidateSurface()
    }

    private fun invalidateSurface() {
        surfaceDestroyed = true
        surfaceEpoch++
        displayContent.invalidate()
        readableOutput.value = null
        hasDisplayContent = false
        displayContentGeneration++
        surfaceVersion.value++
        if (status == KtxPlayerStatus.Ready || status == KtxPlayerStatus.Preparing) status = KtxPlayerStatus.Idle
        started = false
    }

    internal fun resize(
        surface: Surface,
        width: Int,
        height: Int,
        epoch: Long,
        initialTimestamp: Long = 0L,
        isCurrentSize: () -> Boolean = { true },
    ) {
        synchronized(surfaceLock) {
            if (!isCurrentSize() || !ownsSurface(epoch) || !surface.isValid || width <= 0 || height <= 0) return
            synchronized(this) {
                if (!ownsSurface(epoch) || (surfaceWidth == width && surfaceHeight == height)) return
                // SurfaceView 几何尺寸变化必须重建 holder，不能复用已排队的缓冲。
                // A SurfaceView geometry change must recreate its holder, not reuse queued buffers.
                if (displayContent.output?.proof == KtxOutputProof.FreshSurfaceView) return
                surfaceWidth = width
                surfaceHeight = height
                outputRevision++
                displayContent.reset(KtxSurfaceOutput(epoch, outputRevision, initialTimestamp))
                hasDisplayContent = false
                displayContentGeneration++
            }
            try {
                if (boundSurfaceEpoch == epoch) session?.attach(surface, width, height)
            } finally {
                // 暂停中的播放欠重建后的交换链当前帧；要等 resize 完成后再唤醒，presentation 用的是同一把 surfaceLock。
                // A paused run owes the recreated swapchain its current frame. Wake only after
                // the resize has finished; presentation uses this same surfaceLock.
                synchronized(this) {
                    if (ownsSurface(epoch)) surfaceVersion.value++
                }
            }
        }
    }

    /** 立即撤销输出，后台等待所有会话操作后释放原生句柄。 / Revokes output immediately and closes native handles after all session operations finish. */
    public fun release() {
        val jobs = synchronized(this) {
            if (disposed) return
            disposed = true
            parking = true
            listener = null
            applyPlaying(false)
            invalidateForTransition()
            runJobs.snapshot()
        }
        jobs.forEach { it.cancel() }
        releaseScope.launch {
            try {
                transitionMutex.withLock {
                    jobs.forEach { it.join() }
                    sessionMutex.withLock { closePreparedSession() }
                }
                releaseCompletion.complete(Unit)
            } catch (error: Throwable) {
                releaseCompletion.completeExceptionally(error)
                throw error
            }
        }
    }

    public suspend fun releaseAndAwait() {
        val caller = currentCoroutineContext().job
        check(synchronized(this) { runJobs.snapshot().none { it === caller } }) { "Cannot await release from the render job" }
        release()
        releaseCompletion.await()
    }

    public fun retainedMemoryBytes(): Long = synchronized(engineLock) { session?.residentMemoryBytes() ?: 0L }

    private suspend fun runLoop(engine: KtxSurfacePlayer, epoch: Long, surfaceStartedAt: Long, debug: KtxDebugOptions) {
        val frameRate = (fps ?: composition.fps).coerceAtLeast(1)
        val totalFrames = composition.frameCount.toLong().coerceAtLeast(1L)
        val timeline = KtxFrameTimeline(frameRate)
        timeline.seekTo(playbackCheckpoint.frame)
        var nextDeadline = 0L
        var lastFrame = playbackCheckpoint.frame
        var lastPresentedOutputRevision = -1L
        var lastProgressAt = 0L
        var lastIteration = -1L
        var ready = false
        var completed = playbackCheckpoint.completed
        var forcePresent = false
        var firstTick = true
        var lastCountAt = 0L
        val probe = if (debug.measure) KtxCadenceProbe(frameRate) else null

        while (currentCoroutineContext().isActive &&
            !surfaceDestroyed &&
            epoch == surfaceEpoch
        ) {
            val seek = pendingSeek.get()?.let { pendingSeek.getAndSet(null) }
            if (seek != null) {
                timeline.seekTo(playbackCheckpoint.seek(seek, totalFrames))
                lastFrame = -1L
                lastIteration = -1L
                completed = false
                forcePresent = true
                progressValue = seek
            }
            val repeat = repeatCount
            val maxFrames = if (repeat < 0) Long.MAX_VALUE else (repeat + 1L) * totalFrames
            // 暂停的播放器仍欠新 Surface（或一次 seek）一帧真实画面；呈现之后保持该帧，不推进时间轴。
            // A paused player still owes a new Surface (or a seek) its real frame.
            // Once presented, keep that frame without advancing the timeline.
            if ((!playing.value || debug.holdFrameZero) && ready && !forcePresent &&
                outputRevision == lastPresentedOutputRevision
            ) {
                presentedCount = submittedCount.get()
                timeline.pause()
                nextDeadline = 0L
                combine(playing, surfaceVersion, seekVersion) { play, _, _ ->
                    (play && !debug.holdFrameZero) || surfaceDestroyed || epoch != surfaceEpoch ||
                        outputRevision != lastPresentedOutputRevision || pendingSeek.get() != null
                }.first { it }
                continue
            }
            // 新输出在 attach/upload 之后立即欠上当前帧。只有这第一次尝试绕过 vsync；
            // 即使尝试失败，也必须等到真实刷新再重试。正常播放仍由 vsync 驱动。
            // A new output owes its current frame immediately after attach/upload.
            // Only this first attempt bypasses vsync; even a failed attempt must
            // await a real refresh before retrying. Normal playback stays vsync-driven.
            val eager = firstTick
            firstTick = false
            val now = if (eager) System.nanoTime() else KtxVsyncClock.awaitFrame(nextDeadline)
            if (surfaceDestroyed || epoch != surfaceEpoch) break
            val advancing = playing.value && !debug.holdFrameZero
            if (!advancing && ready && !forcePresent && outputRevision == lastPresentedOutputRevision) continue
            if (completed && advancing) {
                // 有限次播放完成后用户再次点 Play：从头开始。
                // A finite clip completed and the user pressed Play again.
                completed = false
                playbackCheckpoint.restart()
                timeline.restart()
                lastFrame = -1L
                lastIteration = -1L
                progressValue = 0f
            }
            val frame = when {
                debug.holdFrameZero -> debug.heldFrame.toLong().coerceAtMost(totalFrames - 1)
                completed -> lastFrame.coerceAtLeast(0L) // Resize repaints the completed frame; it is not Play.
                // 这次抢先重绘不锚定也不推进动画时间；下一次真实 vsync 仍从当前帧启动时间轴。
                // The eager repaint doesn't anchor/advance animation time; the
                // next real vsync starts the timeline at the same current frame.
                else -> timeline.advance(now, advancing && !eager)
            }
            if (!completed && repeat >= 0 && frame >= maxFrames) {
                presentedCount = submittedCount.get()
                publishProgress(1f)
                isPlaying = false
                playing.value = false
                forcePresent = false
                completed = true
                playbackCheckpoint.complete()
                listener?.onEnd()
                continue
            }
            if (frame != lastFrame || outputRevision != lastPresentedOutputRevision || forcePresent) {
                var attemptedOutputRevision = -1L
                val presented = synchronized(surfaceLock) {
                    if (!ownsSurface(epoch)) {
                        false
                    } else {
                        val output = synchronized(this) { displayContent.output }
                        attemptedOutputRevision = outputRevision
                        engine.present((frame % Int.MAX_VALUE).toInt()).also { submitted ->
                            if (submitted && output != null) onFrameSubmitted(output)
                        }
                    }
                }
                probe?.record(presented, frame, System.nanoTime())?.let {
                    Log.i("KtxCadence", "source=${composition.source} $it")
                }
                if (presented) {
                    playbackCheckpoint.onPresented(frame)
                    lastPresentedOutputRevision = attemptedOutputRevision
                    lastFrame = frame
                    forcePresent = false
                    val actualPresented = submittedCount.incrementAndGet()
                    if (!debug.throttleState || !ready || now - lastCountAt >= 100_000_000L) {
                        presentedCount = actualPresented
                        lastCountAt = now
                    }
                    val normalized = ((frame % totalFrames).toFloat() / totalFrames).coerceIn(0f, 1f)
                    val iteration = frame / totalFrames
                    if (lastIteration >= 0L && iteration != lastIteration) listener?.onRepeat()
                    lastIteration = iteration
                    listener?.onUpdate(normalized)
                    if (!ready) {
                        Log.i(TAG, "first present source=${composition.source} surface_to_present_ms=${(System.nanoTime() - surfaceStartedAt) / 1_000_000}")
                        ready = true
                        publishStatus(KtxPlayerStatus.Ready, epoch)
                    }
                }
            }
            // 暂停中的 seek 拥有自己的精确进度；为重绘替换后的输出不得把它量化。
            // A paused seek owns its exact progress; repainting a replacement output must not quantize it.
            if (advancing && !completed && now - lastProgressAt >= 100_000_000L) {
                lastProgressAt = now
                publishProgress(((frame % totalFrames).toFloat() / totalFrames).coerceIn(0f, 1f))
            }
            nextDeadline = if (!eager && lastFrame == frame && lastPresentedOutputRevision == outputRevision) {
                timeline.nextDeadline(now, frame)
            } else {
                // 只在下一个真实 vsync 上重试，绝不空转或堆积任务。
                // Retry only on the next actual vsync; never spin or enqueue work.
                0L
            }
        }
    }

    private fun publishStatus(next: KtxPlayerStatus, epoch: Long): Boolean = synchronized(this) {
        if (!ownsSurface(epoch)) return@synchronized false
        status = next
        true
    }

    private fun publishProgress(value: Float) {
        progressValue = value
    }

    private companion object {
        const val TAG = "KtxAnim"
        val renderDispatcher = Dispatchers.Default.limitedParallelism(2)
        val releaseScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
}
