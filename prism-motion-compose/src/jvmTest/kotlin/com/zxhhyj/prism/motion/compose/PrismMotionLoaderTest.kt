@file:Suppress("level:noSwallowCancellation", "level:nonCancellableCleanup")

// 测试代码需要模拟取消与清理收口行为以断言资源所有权，故在测试文件局部豁免这两条规则。
// Tests simulate cancellation and cleanup finalization to assert resource ownership; these two rules are locally suppressed in test files.

package com.zxhhyj.prism.motion.compose

import com.zxhhyj.prism.motion.PrismMotionCachePolicy
import com.zxhhyj.prism.motion.PrismEngineId
import com.zxhhyj.prism.motion.PrismMotionFrameObservable
import com.zxhhyj.prism.motion.PrismMotionFrameObserver
import com.zxhhyj.prism.motion.PrismMotionPreparation
import com.zxhhyj.prism.motion.PrismMotionPreparedAsset
import com.zxhhyj.prism.motion.PrismMotionPreparingEngine
import com.zxhhyj.prism.motion.PrismMotionRequest
import com.zxhhyj.prism.motion.PrismMotionResource
import com.zxhhyj.prism.motion.PrismMotionSource
import com.zxhhyj.prism.motion.PrismMotionSurface
import com.zxhhyj.prism.motion.PrismMotionWarmResource
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** 纯 fake 覆盖缓存与租约语义，不把 JVM 测试当成设备秒开测量。 / Fakes verify ownership/cache semantics, not device first-frame latency. */
class PrismMotionLoaderTest {
    private val request = PrismMotionRequest(PrismMotionSource.Asset("test.prism"), autoPlay = false)

    @Test
    fun preloadActuallyPreparesAndParksBeforeReturningThenExclusivelyReuses() = test {
        val engine = Engine()
        val loader = loader(engine)
        val preload = assertIs<PrismMotionPreloadResult.Success>(loader.preload(request))
        assertEquals(PrismMotionPreparation.GPU_RESIDENT, preload.preparation)
        assertTrue(preload.retained)
        assertTrue(preload.warmResourceRetained)
        assertEquals(1, engine.resources.single().parks.get())
        val next = success(loader)
        assertEquals(PrismMotionDataSource.MEMORY_CACHE, next.dataSource)
        assertEquals(PrismMotionPlaybackReuse.WARM_POOL, next.playbackReuse)
        assertSame(engine.resources.single(), next.rawResource)
        assertFalse(next.resource.hasOutput)
        next.closeAndAwait()
        loader.shutdown()
        assertEquals(1, engine.prepares.get())
        assertEquals(1, engine.resources.single().releases.get())
        assertEquals(1, engine.assets.single().releases.get())
    }

    @Test
    fun concurrentDisplaysHaveDifferentPlayersButSharePreparedData() = test {
        val engine = Engine()
        engine.prepareGate = CompletableDeferred()
        val loader = loader(engine)
        val one = async { success(loader) }
        val two = async { success(loader) }
        engine.started.await()
        engine.prepareGate!!.complete(Unit)
        val first = one.await()
        val second = two.await()
        assertEquals(1, engine.prepares.get())
        assertNotSame(first.rawResource, second.rawResource)
        first.resource.play()
        assertFalse(second.resource.isPlaying)
        first.closeAndAwait()
        second.closeAndAwait()
        loader.shutdown()
        assertTrue(engine.resources.all { it.releases.get() == 1 })
        assertEquals(1, engine.assets.single().releases.get())
    }

    @Test
    fun allFourPoliciesApplyToBothDataAndWarmPool() = test {
        for (policy in PrismMotionCachePolicy.entries) {
            val engine = Engine()
            val loader = loader(engine)
            loader.preload(request)
            val loaded = success(loader, request.copy(memoryCachePolicy = policy))
            assertEquals(if (policy.readEnabled) PrismMotionDataSource.MEMORY_CACHE else PrismMotionDataSource.SOURCE, loaded.dataSource)
            assertEquals(if (policy.readEnabled) PrismMotionPlaybackReuse.WARM_POOL else PrismMotionPlaybackReuse.NEW, loaded.playbackReuse)
            val raw = loaded.rawResource as Resource
            loaded.closeAndAwait()
            if (!policy.writeEnabled) assertEquals(1, raw.releases.get())
            loader.shutdown()
            assertTrue(engine.resources.all { it.releases.get() == 1 })
            assertTrue(engine.assets.all { it.releases.get() == 1 })
        }
    }

    @Test
    fun disabledRequestsDoNotJoinCacheBackedSingleFlight() = test {
        val engine = Engine()
        engine.prepareGate = CompletableDeferred()
        val loader = loader(engine)
        val cached = async { success(loader) }
        engine.started.await()
        val disabled = async { success(loader, request.copy(memoryCachePolicy = PrismMotionCachePolicy.DISABLED)) }
        engine.twoPrepares.await()
        engine.prepareGate!!.complete(Unit)
        val first = cached.await()
        val second = disabled.await()
        assertEquals(2, engine.prepares.get())
        assertNotSame(first.rawResource, second.rawResource)
        first.closeAndAwait()
        second.closeAndAwait()
        loader.shutdown()
        assertTrue(engine.assets.all { it.releases.get() == 1 })
    }

    @Test
    fun evictionDoesNotDestroyAnActiveLeaseOrItsPreparedOwner() = test {
        val engine = Engine()
        val loader = loader(engine, entries = 1)
        val first = success(loader)
        val second = success(loader, request.copy(source = PrismMotionSource.Asset("second.prism")))
        assertEquals(0, (first.rawResource as Resource).releases.get())
        assertEquals(0, engine.assets.first().releases.get())
        first.resource.play()
        assertTrue(first.resource.isPlaying)
        first.closeAndAwait()
        assertEquals(1, engine.assets.first().releases.get())
        second.closeAndAwait()
        loader.shutdown()
    }

    @Test
    fun oversizedPreparationIsUsedButNotRetained() = test {
        val engine = Engine(cost = 100)
        val loader = PrismMotionLoader(registry(engine), maxMemoryBytes = 10)
        val preload = assertIs<PrismMotionPreloadResult.Success>(loader.preload(request))
        assertFalse(preload.retained)
        assertFalse(preload.warmResourceRetained)
        assertEquals(1, engine.assets.single().releases.get())
        val next = success(loader)
        assertEquals(PrismMotionDataSource.SOURCE, next.dataSource)
        assertEquals(2, engine.prepares.get())
        next.closeAndAwait()
        loader.shutdown()
    }

    @Test
    fun separatelyReportedWarmBytesAreBoundedWithoutEvictingPreparedData() = test {
        val engine = Engine(cost = 8L, warmCost = 16L)
        val loader = PrismMotionLoader(registry(engine), maxMemoryBytes = 32L)
        val other = request.copy(source = PrismMotionSource.Asset("second.prism"))
        assertTrue(assertIs<PrismMotionPreloadResult.Success>(loader.preload(request)).warmResourceRetained)
        val original = engine.resources.single()
        assertTrue(assertIs<PrismMotionPreloadResult.Success>(loader.preload(other)).warmResourceRetained)
        assertEquals(1, original.releases.get())
        val firstAgain = success(loader)
        assertEquals(PrismMotionDataSource.MEMORY_CACHE, firstAgain.dataSource)
        assertEquals(PrismMotionPlaybackReuse.NEW, firstAgain.playbackReuse)
        assertEquals(2, engine.prepares.get())
        firstAgain.closeAndAwait()
        loader.shutdown()
        assertTrue(engine.resources.all { it.releases.get() == 1 })
    }

    @Test
    fun oversizedWarmAllocationKeepsOnlyPreparedAssetAndAwaitsRelease() = test {
        val engine = Engine(cost = 8L, warmCost = 64L)
        val loader = PrismMotionLoader(registry(engine), maxMemoryBytes = 32L)
        val releaseGate = CompletableDeferred<Unit>()
        engine.releaseGate = releaseGate
        val preparing = async { assertIs<PrismMotionPreloadResult.Success>(loader.preload(request)) }
        engine.releaseStarted.await()
        assertFalse(preparing.isCompleted)
        releaseGate.complete(Unit)
        val prepared = preparing.await()
        assertTrue(prepared.retained)
        assertFalse(prepared.warmResourceRetained)
        assertEquals(1, engine.resources.single().releases.get())
        assertEquals(0, engine.assets.single().releases.get())
        loader.shutdown()
        assertEquals(1, engine.assets.single().releases.get())
    }

    @Test
    fun filesRequireExplicitVersionAndVersionsDoNotAlias() = test {
        val engine = Engine()
        val loader = loader(engine)
        val file = request.copy(source = PrismMotionSource.File("example.prism"))
        repeat(2) { success(loader, file).closeAndAwait() }
        assertEquals(2, engine.prepares.get())
        success(loader, file.copy(sourceVersion = "v1")).closeAndAwait()
        val hit = success(loader, file.copy(sourceVersion = "v1"))
        assertEquals(PrismMotionDataSource.MEMORY_CACHE, hit.dataSource)
        hit.closeAndAwait()
        success(loader, file.copy(sourceVersion = "v2")).closeAndAwait()
        assertEquals(4, engine.prepares.get())
        loader.shutdown()
    }

    @Test
    fun mutableByteInputIsSnapshottedBeforePreparation() = test {
        val engine = Engine()
        engine.prepareGate = CompletableDeferred()
        val loader = loader(engine)
        val bytes = byteArrayOf(1, 2, 3)
        val running = async { success(loader, request.copy(source = PrismMotionSource.Bytes(bytes))) }
        engine.started.await()
        bytes[0] = 99
        engine.prepareGate!!.complete(Unit)
        val loaded = running.await()
        assertEquals(1, (engine.assets.single().source as PrismMotionSource.Bytes).bytes[0].toInt())
        loaded.closeAndAwait()
        val hit = success(loader, request.copy(source = PrismMotionSource.Bytes(byteArrayOf(1, 2, 3))))
        assertEquals(PrismMotionDataSource.MEMORY_CACHE, hit.dataSource)
        hit.closeAndAwait()
        loader.shutdown()
    }

    @Test
    fun releaseIsIdempotentAndOldFacadeCannotControlNextBorrower() = test {
        val engine = Engine()
        val loader = loader(engine)
        val first = success(loader)
        first.closeAndAwait()
        val second = success(loader)
        assertSame(first.rawResource, second.rawResource)
        second.resource.play()
        first.resource.pause()
        first.resource.seekTo(0.9f)
        first.resource.release()
        first.closeAndAwait()
        assertTrue(second.resource.isPlaying)
        assertEquals(0f, second.resource.progress)
        assertFalse(first.resource.hasOutput)
        second.closeAndAwait()
        loader.shutdown()
        assertEquals(1, engine.resources.single().releases.get())
    }

    @Test
    fun closeDrainsAnEnteredOldCommandBeforeWarmPlayerCanBeReused() = test {
        val engine = Engine()
        val loader = loader(engine)
        val first = success(loader)
        val raw = first.rawResource as Resource
        val entered = CompletableDeferred<Unit>()
        val unblock = CountDownLatch(1)
        raw.beforePlay = { entered.complete(Unit); check(unblock.await(5, TimeUnit.SECONDS)) }
        val command = launch(Dispatchers.Default) { first.resource.play() }
        entered.await()
        first.close()
        assertTrue(first.isClosed)
        val second = success(loader)
        assertNotSame(first.rawResource, second.rawResource)
        assertEquals(0, raw.parks.get())
        unblock.countDown()
        command.join()
        first.closeAndAwait()
        raw.beforePlay = null
        val third = success(loader)
        assertSame(first.rawResource, third.rawResource)
        second.closeAndAwait()
        third.closeAndAwait()
        loader.shutdown()
    }

    @Test
    fun oldObserverCallbackCannotCrossLeaseBoundary() = test {
        val engine = Engine()
        val loader = loader(engine)
        val first = success(loader)
        var callbacks = 0
        (first.resource as PrismMotionFrameObservable).setFrameObserver(PrismMotionFrameObserver { callbacks++ })
        val stale = (first.rawResource as Resource).observer!!
        first.closeAndAwait()
        val second = success(loader)
        stale.onFramePresented(1)
        assertEquals(0, callbacks)
        second.closeAndAwait()
        loader.shutdown()
    }

    @Test
    fun preloadDoesNotStartPlaybackAndExecuteAppliesPlaybackOptions() = test {
        val engine = Engine()
        val loader = loader(engine)
        loader.preload(request.copy(autoPlay = true, repeatCount = -1))
        assertEquals(0, engine.resources.single().plays.get())
        val loaded = success(loader, request.copy(autoPlay = true, repeatCount = 3))
        assertTrue(loaded.resource.isPlaying)
        assertEquals(3, (loaded.rawResource as Resource).repeats)
        loaded.closeAndAwait()
        loader.shutdown()
    }

    @Test
    fun failureNeverPoisonsCacheAndOwnedResourceIsReleased() = test {
        val engine = Engine()
        engine.failWarmOnce.set(true)
        val loader = loader(engine)
        assertIs<PrismMotionResult.Error>(loader.execute(request))
        assertEquals(1, engine.resources.single().releases.get())
        assertEquals(1, engine.assets.single().releases.get())
        val recovered = success(loader)
        assertEquals(PrismMotionDataSource.SOURCE, recovered.dataSource)
        assertEquals(2, engine.prepares.get())
        recovered.closeAndAwait()
        loader.shutdown()
    }

    @Test
    fun clearMemoryPreventsLateProducerFromRepopulatingButDoesNotRevokeRequest() = test {
        val engine = Engine()
        engine.prepareGate = CompletableDeferred()
        val loader = loader(engine)
        val pending = async { success(loader) }
        engine.started.await()
        loader.clearMemory()
        engine.prepareGate!!.complete(Unit)
        pending.await().closeAndAwait()
        assertEquals(1, engine.assets.single().releases.get())
        val next = success(loader)
        assertEquals(PrismMotionDataSource.SOURCE, next.dataSource)
        next.closeAndAwait()
        loader.shutdown()
    }

    @Test
    fun invalidationRevokesPendingProducerAndReleasesItsLateAsset() = test {
        val engine = Engine()
        engine.prepareGate = CompletableDeferred()
        engine.nonCancellablePrepare = true
        val loader = loader(engine)
        val pending = async { loader.execute(request) }
        engine.started.await()
        loader.invalidate(request)
        engine.prepareGate!!.complete(Unit)
        try { pending.await(); error("invalidated load must cancel") } catch (_: CancellationException) { }
        withTimeout(5_000) { engine.releasedAsset.await() }
        assertEquals(1, engine.assets.single().releases.get())
        assertTrue(engine.resources.isEmpty())
        val next = success(loader)
        next.closeAndAwait()
        loader.shutdown()
    }

    @Test
    fun invalidationDuringPlayerPreparationFencesPublication() = test {
        val engine = Engine()
        engine.resourceGate = CompletableDeferred()
        val loader = loader(engine)
        val pending = async { loader.execute(request) }
        engine.resourceStarted.await()
        loader.invalidate(request)
        engine.resourceGate!!.complete(Unit)
        try { pending.await(); error("invalidated load must cancel") } catch (_: CancellationException) { }
        assertEquals(1, engine.resources.single().releases.get())
        assertEquals(1, engine.assets.single().releases.get())
        loader.shutdown()
    }

    @Test
    fun cancellingWaiterReleasesLateNonCancellablePreparation() = test {
        val engine = Engine()
        engine.prepareGate = CompletableDeferred()
        engine.nonCancellablePrepare = true
        val loader = loader(engine)
        val pending = launch { loader.execute(request) }
        engine.started.await()
        pending.cancelAndJoin()
        engine.prepareGate!!.complete(Unit)
        withTimeout(5_000) { engine.releasedAsset.await() }
        assertEquals(1, engine.assets.single().releases.get())
        assertTrue(engine.resources.isEmpty())
        loader.shutdown()
    }

    @Test
    fun shutdownKeepsActiveLeaseValidUntilCloseAndRejectsNewRequests() = test {
        val engine = Engine()
        val loader = loader(engine)
        val active = success(loader)
        loader.shutdown()
        assertIs<PrismMotionResult.Error>(loader.execute(request))
        assertEquals(0, engine.assets.single().releases.get())
        active.resource.play()
        assertTrue(active.resource.isPlaying)
        active.closeAndAwait()
        assertEquals(1, engine.resources.single().releases.get())
        assertEquals(1, engine.assets.single().releases.get())
    }

    @Test
    fun warmPoolHasHardGlobalLimitAndEachResourceClosesExactlyOnce() = test {
        val engine = Engine()
        val loader = PrismMotionLoader(registry(engine), maxIdlePlayers = 1)
        loader.preload(request)
        loader.preload(request.copy(source = PrismMotionSource.Asset("second.prism")))
        assertEquals(1, engine.resources.first().releases.get())
        assertEquals(0, engine.resources.last().releases.get())
        loader.shutdown()
        assertTrue(engine.resources.all { it.releases.get() == 1 })
        assertTrue(engine.assets.all { it.releases.get() == 1 })
    }

    @Test
    fun byteBudgetEvictsLeastRecentlyUsedPreparedAsset() = test {
        val engine = Engine(cost = 8)
        val loader = PrismMotionLoader(registry(engine), maxMemoryBytes = 16)
        val a = request.copy(source = PrismMotionSource.Asset("a.prism"))
        val b = request.copy(source = PrismMotionSource.Asset("b.prism"))
        val c = request.copy(source = PrismMotionSource.Asset("c.prism"))
        loader.preload(a)
        loader.preload(b)
        success(loader, a).closeAndAwait()
        loader.preload(c)
        assertEquals(0, engine.assets[0].releases.get())
        assertEquals(1, engine.assets[1].releases.get())
        val aAgain = success(loader, a)
        assertEquals(PrismMotionDataSource.MEMORY_CACHE, aAgain.dataSource)
        aAgain.closeAndAwait()
        val bAgain = success(loader, b)
        assertEquals(PrismMotionDataSource.SOURCE, bAgain.dataSource)
        bAgain.closeAndAwait()
        loader.shutdown()
        assertTrue(engine.assets.all { it.releases.get() == 1 })
    }

    @Test
    fun cancellingOneConsumerDoesNotCancelAnotherConsumer() = test {
        val engine = Engine()
        engine.prepareGate = CompletableDeferred()
        val loader = loader(engine)
        val first = launch { loader.execute(request) }
        engine.started.await()
        val second = async { success(loader) }
        first.cancelAndJoin()
        engine.prepareGate!!.complete(Unit)
        val loaded = second.await()
        loaded.closeAndAwait()
        loader.shutdown()
        assertTrue(engine.assets.all { it.releases.get() == 1 })
    }

    @Test
    fun lateNonCancellablePlayerCreationIsClosedInsteadOfPublished() = test {
        val engine = Engine()
        engine.createGate = CompletableDeferred()
        val loader = loader(engine)
        val pending = launch { loader.execute(request); error("cancelled resource must not publish") }
        engine.createStarted.await()
        pending.cancel()
        engine.createGate!!.complete(Unit)
        pending.join()
        engine.releasedAsset.await()
        assertEquals(1, engine.resources.single().releases.get())
        assertEquals(1, engine.assets.single().releases.get())
        loader.shutdown()
    }

    @Test
    fun cancelledAwaitCannotDropRawAllocatedInsideCancellableIoFactory() = test {
        val engine = Engine()
        engine.createInIo = true
        engine.createReturnGate = CompletableDeferred()
        val loader = loader(engine)
        val pending = launch { loader.execute(request); error("cancelled factory must not publish") }
        val allocated = engine.allocatedInIo.await()
        pending.cancelAndJoin()
        // awaiter 已取消，但 raw 尚未移交：资产必须由 producer 继续持有。
        // The waiter is cancelled before handoff; its producer must still pin the prepared asset.
        assertEquals(0, allocated.releases.get())
        assertEquals(0, engine.assets.single().releases.get())
        engine.createReturnGate!!.complete(Unit)
        engine.releasedAsset.await()
        assertEquals(1, allocated.releases.get())
        assertEquals(1, engine.assets.single().releases.get())
        loader.shutdown()
    }

    private fun test(block: suspend CoroutineScope.() -> Unit): Unit = runBlocking { withTimeout(10_000, block) }
    private fun registry(engine: Engine) = PrismMotionRegistry(listOf(engine), emptyMap())
    private fun loader(engine: Engine, entries: Int = 16) = PrismMotionLoader(registry(engine), maxMemoryEntries = entries)
    private suspend fun success(loader: PrismMotionLoader, req: PrismMotionRequest = request) =
        assertIs<PrismMotionResult.Success>(loader.execute(req))

    private class Engine(private val cost: Long = 8L, val warmCost: Long? = null) : PrismMotionPreparingEngine {
        override val id = PrismEngineId("kap")
        val prepares = AtomicInteger()
        val assets = CopyOnWriteArrayList<Asset>()
        val resources = CopyOnWriteArrayList<Resource>()
        val started = CompletableDeferred<Unit>()
        val twoPrepares = CompletableDeferred<Unit>()
        val releasedAsset = CompletableDeferred<Unit>()
        val resourceStarted = CompletableDeferred<Unit>()
        val createStarted = CompletableDeferred<Unit>()
        var createGate: CompletableDeferred<Unit>? = null
        var createInIo = false
        var createReturnGate: CompletableDeferred<Unit>? = null
        val allocatedInIo = CompletableDeferred<Resource>()
        val failWarmOnce = AtomicBoolean()
        val releaseStarted = CompletableDeferred<Unit>()
        var releaseGate: CompletableDeferred<Unit>? = null
        var prepareGate: CompletableDeferred<Unit>? = null
        var resourceGate: CompletableDeferred<Unit>? = null
        var nonCancellablePrepare = false
        override suspend fun supports(source: PrismMotionSource) = true
        override suspend fun open(source: PrismMotionSource): PrismMotionResource = prepare(source).createResource()
        override suspend fun prepare(source: PrismMotionSource): PrismMotionPreparedAsset {
            val count = prepares.incrementAndGet()
            started.complete(Unit)
            if (count >= 2) twoPrepares.complete(Unit)
            if (nonCancellablePrepare) withContext(NonCancellable) { prepareGate?.await() } else prepareGate?.await()
            return Asset(this, source, cost).also(assets::add)
        }
    }

    private class Asset(val engine: Engine, val source: PrismMotionSource, override val memorySizeBytes: Long) : PrismMotionPreparedAsset {
        val releases = AtomicInteger()
        override val engineId = engine.id
        override val width = 16
        override val height = 16
        override val durationMs = 1000L
        override val preparation = PrismMotionPreparation.DATA
        override suspend fun createResource(): PrismMotionResource {
            engine.createStarted.complete(Unit)
            if (engine.createInIo) return withContext(Dispatchers.IO) {
                val raw = Resource(engine).also(engine.resources::add)
                engine.allocatedInIo.complete(raw)
                engine.createReturnGate?.await()
                raw
            }
            withContext(NonCancellable) { engine.createGate?.await() }
            return Resource(engine).also(engine.resources::add)
        }
        override fun release() {
            releases.incrementAndGet()
            engine.releasedAsset.complete(Unit)
        }
    }

    private class Resource(private val engine: Engine) : PrismMotionWarmResource, PrismMotionFrameObservable {
        val releases = AtomicInteger()
        val parks = AtomicInteger()
        val plays = AtomicInteger()
        private val playing = AtomicBoolean()
        var repeats = 0
        var position = 0f
        var output = false
        @Volatile var observer: PrismMotionFrameObserver? = null
        @Volatile var beforePlay: (() -> Unit)? = null
        override val width = 16
        override val height = 16
        override val durationMs = 1000L
        override val hasOutput get() = output
        override val progress get() = position
        override val isPlaying get() = playing.get()
        override suspend fun prepare(): PrismMotionPreparation {
            engine.resourceStarted.complete(Unit)
            engine.resourceGate?.await()
            check(!engine.failWarmOnce.getAndSet(false)) { "synthetic warmup failure" }
            return PrismMotionPreparation.GPU_RESIDENT
        }
        override suspend fun parkAndReset(): Boolean {
            parks.incrementAndGet()
            playing.set(false)
            position = 0f
            output = false
            observer = null
            return true
        }
        override fun setRepeatCount(repeatCount: Int) { repeats = repeatCount }
        override fun attach(surface: PrismMotionSurface, width: Int, height: Int) = Unit
        override fun resize(width: Int, height: Int) = Unit
        override fun detach() = Unit
        override fun play() { beforePlay?.invoke(); plays.incrementAndGet(); playing.set(true) }
        override fun pause() { playing.set(false) }
        override fun seekTo(progress: Float) { position = progress }
        override val retainedMemoryBytes: Long? get() = engine.warmCost
        override suspend fun releaseAndAwait() {
            release()
            engine.releaseStarted.complete(Unit)
            engine.releaseGate?.await()
        }
        override fun release() { releases.incrementAndGet(); playing.set(false) }
        override fun setFrameObserver(observer: PrismMotionFrameObserver?) { this.observer = observer }
    }
}
