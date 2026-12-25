package com.zxhhyj.prism.motion.compose

import androidx.compose.runtime.snapshots.Snapshot
import com.zxhhyj.prism.motion.PrismMotionCachePolicy
import com.zxhhyj.prism.motion.PrismEngineId
import com.zxhhyj.prism.motion.PrismMotionEngineRef
import com.zxhhyj.prism.motion.PrismMotionFrameObservable
import com.zxhhyj.prism.motion.PrismMotionFrameObserver
import com.zxhhyj.prism.motion.PrismMotionImmediateWarmResource
import com.zxhhyj.prism.motion.PrismMotionPreparation
import com.zxhhyj.prism.motion.PrismMotionPreparedAsset
import com.zxhhyj.prism.motion.PrismMotionPreparingEngine
import com.zxhhyj.prism.motion.PrismMotionRequest
import com.zxhhyj.prism.motion.PrismMotionResource
import com.zxhhyj.prism.motion.PrismMotionSource
import com.zxhhyj.prism.motion.PrismMotionStatus
import com.zxhhyj.prism.motion.PrismMotionSurface
import com.zxhhyj.prism.motion.PrismMotionWarmResource
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** 纯 fake 验证预留与 RememberObserver 协议，不把 JVM 结果当作设备首帧速度。 / Fakes verify reservations/lifecycle, not device first-frame speed. */
class PrismMotionImmediateWarmTest {
    private val request = PrismMotionRequest(PrismMotionSource.Asset("warm.prism"), autoPlay = false)

    @Test
    fun claimUsesRecordedResolutionAndNoEngineResourceOrFactoryCalls() = test {
        val engine = Engine()
        val loader = loader(engine)
        loader.preload(request)
        val calls = engine.counts()
        engine.forbidCalls.set(true)
        val result = assertNotNull(loader.tryClaimMemory(request))
        assertSame(engine.resources.single(), result.rawResource)
        assertTrue(result.cacheKey!!.contains("custom-resolved-key"))
        assertEquals(calls, engine.counts())
        assertEquals(0, engine.configurations.get())
        engine.forbidCalls.set(false)
        result.closeAndAwait()
        loader.shutdown()
        assertReleasedExactlyOnce(engine)
    }

    @Test
    fun initialReadyCommitsOnlyAfterRememberedAndNeverExecutesAgain() = test {
        val engine = Engine()
        val loader = loader(engine)
        loader.preload(request)
        val calls = engine.counts()
        val owner = PrismMotionStateOwner(request.copy(autoPlay = true, repeatCount = 3), loader)
        assertTrue(owner.hasMemoryClaim)
        assertEquals(PrismMotionStatus.Ready, owner.state.status)
        assertEquals(0, engine.plays.get())
        assertFalse(owner.state.hasOutput)
        owner.onRemembered()
        owner.onRemembered()
        owner.loadIfNeeded()
        assertEquals(calls, engine.counts())
        assertEquals(1, engine.configurations.get())
        assertEquals(1, engine.plays.get())
        assertEquals(3, engine.resources.single().repeats)
        val state = owner.state
        owner.onForgotten()
        owner.onForgotten()
        state.releaseAndAwait()
        assertEquals(PrismMotionStatus.Idle, state.status)
        loader.shutdown()
        assertReleasedExactlyOnce(engine)
    }

    @Test
    fun committedPausedOptionsDoNotOverwriteLaterApplicationPlay() = test {
        val engine = Engine()
        val loader = loader(engine)
        loader.preload(request)
        val owner = PrismMotionStateOwner(request, loader)
        owner.onRemembered()
        assertFalse(owner.state.isPlaying)
        // 模拟后续 App/renderer Effect 发出的意图；加载 Effect 不得再配置 autoPlay=false。
        // Model intent from a downstream App/renderer effect: the load effect must not reapply autoPlay=false.
        owner.state.play()
        owner.loadIfNeeded()
        owner.onRemembered()
        assertTrue(owner.state.isPlaying)
        assertEquals(1, engine.configurations.get())
        val state = owner.state
        owner.onForgotten()
        state.releaseAndAwait()
        loader.shutdown()
        assertReleasedExactlyOnce(engine)
    }

    @Test
    fun abandonedReservationReturnsWithoutPlayingAndCanBeClaimedAgain() = test {
        val engine = Engine()
        val loader = loader(engine)
        loader.preload(request)
        val owner = PrismMotionStateOwner(request.copy(autoPlay = true), loader)
        val state = owner.state
        owner.onAbandoned()
        owner.onAbandoned()
        owner.onRemembered()
        owner.loadIfNeeded()
        state.releaseAndAwait()
        assertEquals(0, engine.configurations.get())
        assertEquals(0, engine.plays.get())
        val next = assertNotNull(loader.tryClaimMemory(request))
        assertSame(engine.resources.single(), next.rawResource)
        next.closeAndAwait()
        loader.shutdown()
        assertReleasedExactlyOnce(engine)
    }

    @Test
    fun abandonmentAfterDiscardedSnapshotDoesNotReadUncommittedState() = test {
        val engine = Engine()
        val loader = loader(engine)
        loader.preload(request)
        val snapshot = Snapshot.takeMutableSnapshot()
        val owner = try {
            snapshot.enter { PrismMotionStateOwner(request.copy(autoPlay = true), loader) }
        } finally {
            snapshot.dispose()
        }
        val reserved = PrismMotionStateOwner::class.java.getDeclaredField("owned").let { field ->
            field.isAccessible = true
            field.get(owner) as PrismMotionResult.Success
        }
        owner.onAbandoned()
        reserved.closeAndAwait()
        assertEquals(0, engine.plays.get())
        assertEquals(0, engine.configurations.get())
        loader.shutdown()
        assertReleasedExactlyOnce(engine)
    }

    @Test
    fun oneIdlePlayerCannotBeClaimedByTwoConcurrentDisplays() = test {
        val engine = Engine()
        val loader = loader(engine)
        loader.preload(request)
        val attempts = listOf(
            async(Dispatchers.Default) { loader.tryClaimMemory(request) },
            async(Dispatchers.Default) { loader.tryClaimMemory(request) },
        )
        val results = attempts.map { it.await() }
        val first = results.filterNotNull().single()
        assertNull(loader.tryClaimMemory(request))
        val second = success(loader)
        assertNotSame(first.rawResource, second.rawResource)
        assertEquals(PrismMotionPlaybackReuse.NEW, second.playbackReuse)
        assertEquals(2, engine.resources.size)
        first.closeAndAwait()
        second.closeAndAwait()
        loader.shutdown()
        assertReleasedExactlyOnce(engine)
    }

    @Test
    fun contentionMissesImmediatelyAndLeavesIdleForOrdinaryFallback() = test {
        val engine = Engine()
        val loader = loader(engine)
        loader.preload(request)
        // JVM 私有字段反射只用于制造锁竞争，不增加生产测试钩子。
        // JVM reflection creates contention without adding a production testing hook.
        val mutex = PrismMotionLoader::class.java.getDeclaredField("mutex").let { field ->
            field.isAccessible = true
            field.get(loader) as Mutex
        }
        mutex.lock()
        val owner = try {
            assertNull(loader.tryClaimMemory(request))
            PrismMotionStateOwner(request, loader)
        } finally {
            mutex.unlock()
        }
        assertFalse(owner.hasMemoryClaim)
        assertEquals(PrismMotionStatus.Preparing, owner.state.status)
        val fallback = success(loader)
        assertEquals(PrismMotionPlaybackReuse.WARM_POOL, fallback.playbackReuse)
        owner.onAbandoned()
        fallback.closeAndAwait()
        loader.shutdown()
        assertReleasedExactlyOnce(engine)
    }

    @Test
    fun allPoliciesPreserveReadAndReturnWriteRules() = test {
        for (policy in PrismMotionCachePolicy.entries) {
            val engine = Engine()
            val loader = loader(engine)
            loader.preload(request)
            val changed = request.copy(memoryCachePolicy = policy)
            val claimed = loader.tryClaimMemory(changed)
            assertEquals(policy.readEnabled, claimed != null)
            val result = claimed ?: assertIs<PrismMotionResult.Success>(loader.execute(changed))
            val raw = result.rawResource as Resource
            result.closeAndAwait()
            if (!policy.writeEnabled) assertEquals(1, raw.releases.get())
            loader.shutdown()
            assertReleasedExactlyOnce(engine)
        }
    }

    @Test
    fun changedSourceVersionEngineAndExplicitKeyCannotAlias() = test {
        val engine = Engine()
        val loader = loader(engine)
        loader.preload(request)
        val changed = listOf(
            request.copy(source = PrismMotionSource.Asset("other.prism")),
            request.copy(source = PrismMotionSource.File("warm.prism"), memoryCacheKey = "custom-resolved-key"),
            request.copy(source = PrismMotionSource.Bytes(byteArrayOf(1)), memoryCacheKey = "custom-resolved-key"),
            request.copy(sourceVersion = "v2"),
            request.copy(engine = KapRef),
            request.copy(engine = VapRef),
            request.copy(memoryCacheKey = "custom-resolved-key"),
            request.copy(repeatCount = -2),
        )
        engine.forbidCalls.set(true)
        changed.forEach { assertNull(loader.tryClaimMemory(it)) }
        engine.forbidCalls.set(false)
        val result = assertNotNull(loader.tryClaimMemory(request))
        result.closeAndAwait()
        loader.shutdown()
        assertReleasedExactlyOnce(engine)
    }

    @Test
    fun explicitEngineKeyAndVersionRequireExactPreviouslyValidatedAlias() = test {
        val engine = Engine()
        val loader = loader(engine)
        val explicit = request.copy(engine = KapRef, memoryCacheKey = "explicit", sourceVersion = "v1")
        loader.preload(explicit)
        assertNull(loader.tryClaimMemory(request))
        assertNull(loader.tryClaimMemory(explicit.copy(engine = null)))
        assertNull(loader.tryClaimMemory(explicit.copy(memoryCacheKey = "another")))
        assertNull(loader.tryClaimMemory(explicit.copy(sourceVersion = "v2")))
        assertNull(loader.tryClaimMemory(explicit.copy(source = PrismMotionSource.Asset("other.prism"))))
        val result = assertNotNull(loader.tryClaimMemory(explicit))
        assertTrue(result.cacheKey!!.contains("explicit"))
        result.closeAndAwait()
        loader.shutdown()
        assertReleasedExactlyOnce(engine)
    }

    @Test
    fun genericWarmResourceAndUncertifiedPreparationRemainOnOldPath() = test {
        for (immediate in listOf(false, true)) {
            val engine = Engine(immediate)
            engine.certification = PrismMotionPreparation.METADATA
            val loader = loader(engine)
            loader.preload(request)
            assertNull(loader.tryClaimMemory(request))
            val before = engine.warmPrepares.get()
            val fallback = success(loader)
            assertEquals(PrismMotionPlaybackReuse.WARM_POOL, fallback.playbackReuse)
            assertEquals(before + 1, engine.warmPrepares.get())
            fallback.closeAndAwait()
            loader.shutdown()
            assertReleasedExactlyOnce(engine)
        }
    }

    @Test
    fun fileAndBytesCannotOptInEvenWithExplicitCacheIdentity() = test {
        for (source in listOf(PrismMotionSource.File("warm.prism"), PrismMotionSource.Bytes(byteArrayOf(1, 2)))) {
            val engine = Engine()
            val loader = loader(engine)
            val changed = request.copy(source = source, memoryCacheKey = "explicit", sourceVersion = "v1")
            loader.preload(changed)
            engine.forbidCalls.set(true)
            assertNull(loader.tryClaimMemory(changed))
            engine.forbidCalls.set(false)
            loader.shutdown()
            assertReleasedExactlyOnce(engine)
        }
    }

    @Test
    fun unhealthyParkNeverProducesAnImmediateLease() = test {
        val engine = Engine()
        val loader = loader(engine)
        val result = success(loader)
        (result.rawResource as Resource).failure = IllegalStateException("failed output")
        result.closeAndAwait()
        assertNull(loader.tryClaimMemory(request))
        assertEquals(1, engine.resources.single().releases.get())
        loader.shutdown()
        assertReleasedExactlyOnce(engine)
    }

    @Test
    fun clearInvalidateShutdownAndEvictionRemoveAliasesAndReleaseOnce() = test {
        for (operation in listOf("clear", "invalidate", "shutdown", "evict")) {
            val engine = Engine()
            val loader = loader(engine, entries = 1)
            loader.preload(request)
            when (operation) {
                "clear" -> loader.clearMemory()
                "invalidate" -> loader.invalidate(request)
                "shutdown" -> loader.shutdown()
                "evict" -> loader.preload(request.copy(source = PrismMotionSource.Asset("other.prism")))
            }
            assertEquals(1, engine.resources.first().releases.get())
            assertEquals(1, engine.assets.first().releases.get())
            assertNull(loader.tryClaimMemory(request))
            loader.shutdown()
            assertReleasedExactlyOnce(engine)
        }
    }

    @Test
    fun clearDuringParkCannotPublishALateAlias() = test {
        val engine = Engine()
        val loader = loader(engine)
        val result = success(loader)
        val raw = result.rawResource as Resource
        raw.parkGate = CompletableDeferred()
        result.close()
        raw.parkStarted.await()
        loader.clearMemory()
        assertNull(loader.tryClaimMemory(request))
        raw.parkGate!!.complete(Unit)
        result.closeAndAwait()
        assertNull(loader.tryClaimMemory(request))
        loader.shutdown()
        assertReleasedExactlyOnce(engine)
    }

    @Test
    fun oldGateAndLateObserverCannotAffectNewImmediateBorrower() = test {
        val engine = Engine()
        val loader = loader(engine)
        val old = success(loader)
        var callbacks = 0
        (old.resource as PrismMotionFrameObservable).setFrameObserver(PrismMotionFrameObserver { callbacks++ })
        val staleObserver = (old.rawResource as Resource).observer!!
        old.closeAndAwait()
        val next = assertNotNull(loader.tryClaimMemory(request.copy(autoPlay = true)))
        next.commitRememberedPlayback()
        old.resource.pause()
        old.resource.seekTo(0.9f)
        old.resource.release()
        staleObserver.onFramePresented(1L)
        assertTrue(next.resource.isPlaying)
        assertEquals(0f, next.resource.progress)
        assertFalse(old.resource.hasOutput)
        assertFalse(next.resource.hasOutput)
        assertEquals(0, callbacks)
        next.closeAndAwait()
        loader.shutdown()
        assertReleasedExactlyOnce(engine)
    }

    @Test
    fun playbackConfigurationErrorsAndCancellationCloseAndEvictReservation() = test {
        for (error in listOf(IllegalStateException("configure failed"), CancellationException("cancel commit"))) {
            val engine = Engine()
            val loader = loader(engine)
            loader.preload(request)
            val owner = PrismMotionStateOwner(request, loader)
            val reserved = owner.state
            engine.configurationError = error
            try {
                owner.onRemembered()
                assertFalse(error is CancellationException)
                assertIs<PrismMotionStatus.Failed>(owner.state.status)
            } catch (cancelled: CancellationException) {
                assertSame(error, cancelled)
            }
            owner.onForgotten()
            owner.onAbandoned()
            reserved.releaseAndAwait()
            assertNull(loader.tryClaimMemory(request))
            assertEquals(1, engine.resources.single().releases.get())
            loader.shutdown()
            assertReleasedExactlyOnce(engine)
        }
    }

    @Test
    fun cancelledFallbackStillCleansUpAndNeverPublishesReady() = test {
        val engine = Engine()
        engine.prepareGate = CompletableDeferred()
        val loader = loader(engine)
        val owner = PrismMotionStateOwner(request, loader)
        assertFalse(owner.hasMemoryClaim)
        owner.onRemembered()
        val loading = launch { owner.loadIfNeeded() }
        engine.prepareStarted.await()
        owner.onForgotten()
        loading.cancelAndJoin()
        loader.shutdown()
        assertNull(loader.tryClaimMemory(request))
        assertEquals(PrismMotionStatus.Preparing, owner.state.status)
        assertNull(owner.state.resource)
        assertTrue(engine.resources.isEmpty())
    }

    private fun test(block: suspend CoroutineScope.() -> Unit): Unit = runBlocking { withTimeout(10_000, block) }
    private fun loader(engine: Engine, entries: Int = 16) = PrismMotionLoader(
        PrismMotionRegistry(listOf(engine), emptyMap()), maxMemoryEntries = entries,
    )
    private suspend fun success(loader: PrismMotionLoader) = assertIs<PrismMotionResult.Success>(loader.execute(request))
    private fun assertReleasedExactlyOnce(engine: Engine) {
        assertTrue(engine.resources.all { it.releases.get() == 1 })
        assertTrue(engine.assets.all { it.releases.get() == 1 })
    }

    private object KapRef : PrismMotionEngineRef {
        override val id: PrismEngineId = PrismEngineId("kap")
    }

    private object VapRef : PrismMotionEngineRef {
        override val id: PrismEngineId = PrismEngineId("vap")
    }

    private class Engine(val immediate: Boolean = true) : PrismMotionPreparingEngine {
        val forbidCalls = AtomicBoolean()
        override val id: PrismEngineId get() {
            check(!forbidCalls.get()) { "engine getter during claim" }
            return PrismEngineId("kap")
        }
        val supports = AtomicInteger()
        val keys = AtomicInteger()
        val prepares = AtomicInteger()
        val factories = AtomicInteger()
        val warmPrepares = AtomicInteger()
        val configurations = AtomicInteger()
        val plays = AtomicInteger()
        val assets = CopyOnWriteArrayList<Asset>()
        val resources = CopyOnWriteArrayList<Resource>()
        val prepareStarted = CompletableDeferred<Unit>()
        var prepareGate: CompletableDeferred<Unit>? = null
        @Volatile var certification: PrismMotionPreparation? = PrismMotionPreparation.GPU_RESIDENT
        @Volatile var configurationError: Throwable? = null
        fun counts() = listOf(supports.get(), keys.get(), prepares.get(), factories.get(), warmPrepares.get())
        override suspend fun supports(source: PrismMotionSource): Boolean {
            check(!forbidCalls.get())
            supports.incrementAndGet()
            return true
        }
        override suspend fun cacheKey(source: PrismMotionSource): String {
            check(!forbidCalls.get())
            keys.incrementAndGet()
            return when (source) {
                is PrismMotionSource.Asset -> "custom-resolved-key:${source.path}"
                is PrismMotionSource.File -> "file:${source.path}"
                is PrismMotionSource.Bytes -> "bytes:test"
            }
        }
        override suspend fun open(source: PrismMotionSource): PrismMotionResource = error("legacy open is not expected")
        override suspend fun prepare(source: PrismMotionSource): PrismMotionPreparedAsset {
            check(!forbidCalls.get())
            prepares.incrementAndGet()
            prepareStarted.complete(Unit)
            prepareGate?.await()
            return Asset(this).also(assets::add)
        }
    }

    private class Asset(val engine: Engine) : PrismMotionPreparedAsset {
        override val engineId = PrismEngineId("kap")
        override val width = 16
        override val height = 16
        override val durationMs = 1000L
        override val memorySizeBytes = 8L
        override val preparation = PrismMotionPreparation.DATA
        val releases = AtomicInteger()
        override suspend fun createResource(): PrismMotionResource {
            check(!engine.forbidCalls.get())
            engine.factories.incrementAndGet()
            return (if (engine.immediate) ImmediateResource(engine) else Resource(engine)).also(engine.resources::add)
        }
        override fun release() { releases.incrementAndGet() }
    }

    private open class Resource(val engine: Engine) : PrismMotionWarmResource, PrismMotionFrameObservable {
        val releases = AtomicInteger()
        val parkStarted = CompletableDeferred<Unit>()
        var parkGate: CompletableDeferred<Unit>? = null
        var repeats = 0
        var position = 0f
        var output = false
        var playing = false
        @Volatile var observer: PrismMotionFrameObserver? = null
        @Volatile var failure: Throwable? = null
        override val width = 16
        override val height = 16
        override val durationMs = 1000L
        override val hasOutput get() = output
        override val progress get() = position
        override val isPlaying get() = playing
        override val playbackError: Throwable? get() {
            check(!engine.forbidCalls.get()) { "resource getter during claim" }
            return failure
        }
        override suspend fun prepare(): PrismMotionPreparation {
            check(!engine.forbidCalls.get())
            engine.warmPrepares.incrementAndGet()
            return PrismMotionPreparation.GPU_RESIDENT
        }
        override suspend fun parkAndReset(): Boolean {
            parkStarted.complete(Unit)
            parkGate?.await()
            playing = false
            position = 0f
            output = false
            observer = null
            return true
        }
        override fun setRepeatCount(repeatCount: Int) { repeats = repeatCount }
        override fun attach(surface: PrismMotionSurface, width: Int, height: Int) = Unit
        override fun resize(width: Int, height: Int) = Unit
        override fun detach() = Unit
        override fun play() { playing = true; engine.plays.incrementAndGet() }
        override fun pause() { playing = false }
        override fun seekTo(progress: Float) { position = progress }
        override fun release() { releases.incrementAndGet(); playing = false }
        override fun setFrameObserver(observer: PrismMotionFrameObserver?) { this.observer = observer }
    }

    private class ImmediateResource(engine: Engine) : Resource(engine), PrismMotionImmediateWarmResource {
        override val retainedPreparation: PrismMotionPreparation? get() {
            check(!engine.forbidCalls.get()) { "certification getter during claim" }
            return engine.certification
        }
        override fun applyRememberedPlayback(repeatCount: Int, autoPlay: Boolean) {
            engine.configurations.incrementAndGet()
            engine.configurationError?.let { throw it }
            setRepeatCount(repeatCount)
            if (autoPlay) play() else pause()
        }
    }
}
