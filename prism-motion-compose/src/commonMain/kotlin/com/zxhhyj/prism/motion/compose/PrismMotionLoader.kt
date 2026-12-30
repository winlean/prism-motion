@file:Suppress("level:noCatchThrowable", "level:noSwallowCancellation", "level:nonCancellableCleanup")

// 动画加载器需要在取消和失败时完成资源回收与状态收口，统一捕获清理异常并保证取消语义不被吞掉，故局部豁免这三条规则。
// The loader must complete resource cleanup and state finalization on cancellation/failure, aggregating cleanup failures while preserving cancellation semantics; these rules are locally suppressed.

package com.zxhhyj.prism.motion.compose

import com.zxhhyj.prism.motion.PrismMotionCachePolicy
import com.zxhhyj.prism.motion.PrismMotionEngine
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
import com.zxhhyj.prism.motion.PrismMotionSurface
import com.zxhhyj.prism.motion.PrismMotionWarmResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

public enum class PrismMotionDataSource { SOURCE, MEMORY_CACHE }
public enum class PrismMotionPlaybackReuse { NEW, WARM_POOL }

/** 一次独占播放租约；close 先撤销门面，再异步等待解绑/归还。 / An exclusive playback lease, revoked before asynchronous parking. */
public sealed interface PrismMotionResult {
    public val request: PrismMotionRequest

    public class Success internal constructor(
        override val request: PrismMotionRequest,
        public val engine: PrismMotionEngine,
        internal val rawResource: PrismMotionResource,
        public val dataSource: PrismMotionDataSource,
        public val playbackReuse: PrismMotionPlaybackReuse,
        public val preparation: PrismMotionPreparation,
        public val cacheKey: String?,
        internal val renderer: PrismMotionRenderer?,
        internal val retention: suspend () -> Pair<Boolean, Boolean>,
        private val rememberedPlayback: (() -> Unit)?,
        private val onClose: (Success) -> Unit,
    ) : PrismMotionResult {
        private val gate = LeaseGate()
        private val rememberedPlaybackFailed = MutableStateFlow(false)
        internal val canRecycle: Boolean get() = !rememberedPlaybackFailed.value
        internal val completion = CompletableDeferred<Unit>()
        public val isClosed: Boolean get() = gate.isClosed
        public val resource: PrismMotionResource = GuardedResource(rawResource, gate, { close() })
        internal suspend fun awaitCommands() { gate.awaitIdle() }

        /** 预留期间不播放；提交命令仍受同一个租约门保护。 / Reservations do not play; commit uses the same lease command gate. */
        internal fun commitRememberedPlayback() {
            val apply = rememberedPlayback ?: return
            if (!gate.enter()) return
            try {
                apply()
            } catch (error: Throwable) {
                rememberedPlaybackFailed.value = true
                throw error
            } finally {
                gate.leave()
            }
        }

        public fun close() {
            if (gate.revoke()) onClose(this)
        }

        public suspend fun closeAndAwait() {
            close()
            completion.await()
        }
    }

    public data class Error(override val request: PrismMotionRequest, public val error: Throwable) : PrismMotionResult
}

/** 只报告准备级别与当前缓存保留情况，不把预加载伪装成上屏。 / Reports preparation and retention, never a live or consumed output. */
public sealed interface PrismMotionPreloadResult {
    public val request: PrismMotionRequest
    public data class Success(
        override val request: PrismMotionRequest,
        public val preparation: PrismMotionPreparation,
        public val retained: Boolean,
        public val warmResourceRetained: Boolean,
        public val dataSource: PrismMotionDataSource,
        public val playbackReuse: PrismMotionPlaybackReuse,
    ) : PrismMotionPreloadResult
    public data class Error(override val request: PrismMotionRequest, public val error: Throwable) : PrismMotionPreloadResult
}

/**
 * 应用级共享加载器：有界准备数据 LRU、同键 single-flight、独占热实例池。
 * Application-scoped loader with a bounded preparation LRU, single-flight loads and exclusive warm players.
 *
 * 只对缓存成本计费，活动租约另计；驱逐不销毁仍在播放的实例。File 需显式键或版本。
 * The budget covers retained cache entries, not active leases; eviction never destroys active playback.
 */
public class PrismMotionLoader(
    public val registry: PrismMotionRegistry,
    public val maxMemoryBytes: Long = 64L * 1024 * 1024,
    public val maxMemoryEntries: Int = 16,
    public val maxIdlePlayers: Int = 4,
    public val maxConcurrentPrepares: Int = 2,
) {
    init {
        require(maxMemoryBytes >= 0 && maxMemoryEntries >= 0 && maxIdlePlayers >= 0 && maxConcurrentPrepares > 0)
    }

    internal fun rendererFor(id: PrismEngineId): PrismMotionRenderer? = registry.rendererFor(id)

    private data class Key(val engine: PrismEngineId, val identity: String, val version: String?)
    private class Entry(val key: Key?, val engine: PrismMotionEngine, val asset: PrismMotionPreparedAsset) {
        val cost = maxOf(1L, asset.memorySizeBytes)
        var references = 0
        var cached = false
        var released = false
        var revoked = false
        val idle = mutableListOf<Idle>()
    }
    private data class AssetAlias(
        val source: PrismMotionSource.Asset,
        val requestedEngine: PrismMotionEngineRef?,
        val explicitKey: String?,
        val version: String?,
    )
    private class Idle(
        val entry: Entry,
        val resource: PrismMotionResource,
        val alias: AssetAlias? = null,
        val preparation: PrismMotionPreparation? = null,
        val immediate: PrismMotionImmediateWarmResource? = null,
        val renderer: PrismMotionRenderer? = null,
        val cost: Long = 0L,
    )
    private data class FlightKey(val key: Key, val policy: PrismMotionCachePolicy)
    private class Flight(val key: Key?, val engine: PrismMotionEngine, val policy: PrismMotionCachePolicy) {
        val writes = policy.writeEnabled
        val flightKey = key?.takeUnless { policy == PrismMotionCachePolicy.DISABLED }?.let { FlightKey(it, policy) }
        lateinit var task: Deferred<Entry>
        var waiters = 0
        var claimed = 0
        var invalidated = false
        var revoked = false
        var entry: Entry? = null
    }
    private data class Acquisition(val entry: Entry, val dataSource: PrismMotionDataSource)
    private class Disposal {
        val resources = mutableListOf<Idle>()
        val assets = mutableListOf<PrismMotionPreparedAsset>()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    private val prepareSlots = Semaphore(maxConcurrentPrepares)
    private val entries = linkedMapOf<Key, Entry>()
    private val flights = mutableMapOf<FlightKey, Flight>()
    private val allFlights = mutableSetOf<Flight>()
    private val allEntries = mutableSetOf<Entry>()
    private val idle = mutableListOf<Idle>()
    private var cacheBytes = 0L
    private var stopped = false

    /**
     * 仅预留已认证的同源 APK Asset 热实例；不解析来源、不调用资源 getter、不等待锁或开始播放。
     * Reserves only a certified same-source APK asset: no source resolution, resource getters, lock waits or playback.
     */
    internal fun tryClaimMemory(request: PrismMotionRequest): PrismMotionResult.Success? {
        if (!request.memoryCachePolicy.readEnabled || request.repeatCount < -1) return null
        val alias = assetAlias(request) ?: return null
        if (!mutex.tryLock()) return null
        try {
            if (stopped) return null
            // alias 随 idle 存亡，实际 key 来自已完成的 resolve；没有无界/过期的旁路索引。
            // Aliases live with idle entries, using their resolved key; there is no unbounded or stale side index.
            val parked = idle.firstOrNull { item ->
                val entry = item.entry
                item.alias == alias && item.preparation == PrismMotionPreparation.GPU_RESIDENT && item.immediate != null &&
                    entry.cached && !entry.revoked && !entry.released && entry.key != null && entries[entry.key] === entry
            } ?: return null
            val entry = parked.entry
            val immediate = checkNotNull(parked.immediate)
            val result = successLocked(
                request, entry, parked.resource, PrismMotionDataSource.MEMORY_CACHE,
                PrismMotionPlaybackReuse.WARM_POOL, checkNotNull(parked.preparation), alias,
                rememberedPlayback = { immediate.applyRememberedPlayback(request.repeatCount, request.autoPlay) },
                renderer = parked.renderer,
            )
            removeIdleLocked(parked)
            val key = checkNotNull(entry.key)
            entries.remove(key)
            entries[key] = entry
            // 直接移交 idle 原有引用；没有 acquire 的临时引用，不能再增减引用数。
            // Transfer the idle reference directly: there is no acquire reservation to increment or decrement.
            return result
        } finally {
            mutex.unlock()
        }
    }

    /** 加载并创建独立播放租约；取消始终传播，普通加载错误成为 Error。 / Creates an exclusive lease; cancellation propagates, load failures become Error. */
    public suspend fun execute(request: PrismMotionRequest): PrismMotionResult {
        var entry: Entry? = null
        var resource: PrismMotionResource? = null
        try {
            mutex.withLock { check(!stopped) { "PrismMotionLoader is shut down" } }
            require(request.repeatCount >= -1) { "repeatCount must be -1 or nonnegative" }
            val snapshot = withContext(Dispatchers.Default) { snapshot(request) }
            val acquired = acquire(snapshot)
            val ownedEntry = acquired.entry
            entry = ownedEntry
            var reuse = PrismMotionPlaybackReuse.NEW
            val discarded = Disposal()
            resource = mutex.withLock {
                if (request.memoryCachePolicy.readEnabled) {
                    ownedEntry.idle.firstOrNull()?.let { parked ->
                        removeIdleLocked(parked)
                        if (parked.resource.playbackError == null) {
                            // 活动保留与 idle 所有权合并，不能重复计数。 / Consume the reservation while transferring the existing idle reference.
                            ownedEntry.references--
                            reuse = PrismMotionPlaybackReuse.WARM_POOL
                            parked.resource
                        } else {
                            discarded.resources += parked
                            null
                        }
                    }
                } else null
            }
            dispose(discarded)
            if (resource == null) {
                // 创建期间由独立 producer 保留资产；取消 await 不会丢掉迟到的返回值。
                // An independent producer pins the asset until claim, so cancelled awaits cannot lose late resources.
                entry = null
                resource = createOwnedResource(ownedEntry)
                entry = ownedEntry
            }
            mutex.withLock {
                if (stopped || ownedEntry.revoked) throw CancellationException("PrismMotion request was invalidated or shut down")
            }
            val actualPreparation = prepareSlots.withPermit {
                currentCoroutineContext().ensureActive()
                (resource as? PrismMotionWarmResource)?.prepare() ?: ownedEntry.asset.preparation
            }
            currentCoroutineContext().ensureActive()
            mutex.withLock {
                if (stopped) throw CancellationException("PrismMotionLoader is shut down")
                if (ownedEntry.revoked) throw CancellationException("PrismMotion request was invalidated")
            }
            val ownedResource = checkNotNull(resource)
            ownedResource.setRepeatCount(request.repeatCount)
            if (request.autoPlay) ownedResource.play() else ownedResource.pause()
            return mutex.withLock {
                if (stopped || ownedEntry.revoked) throw CancellationException("PrismMotion request was invalidated or shut down")
                successLocked(
                    request, ownedEntry, ownedResource, acquired.dataSource, reuse, actualPreparation,
                    assetAlias(request),
                ).also {
                    // 发布与 invalidate 共用一个线性化点；接管后才撤销本地所有权。
                    // Publication shares a linearization point with invalidation before transferring local ownership.
                    entry = null
                    resource = null
                }
            }
        } catch (cancelled: CancellationException) {
            try { cleanupFailed(entry, resource) } catch (cleanup: Throwable) {
                if (cleanup !== cancelled) cancelled.addSuppressed(cleanup)
            }
            throw cancelled
        } catch (error: Throwable) {
            try { cleanupFailed(entry, resource) } catch (cancelled: CancellationException) {
                cancelled.addSuppressed(error)
                throw cancelled
            } catch (cleanup: Throwable) {
                if (cleanup !== error) error.addSuppressed(cleanup)
            }
            return PrismMotionResult.Error(request, error)
        }
    }

    /** 等待准备和安全 park 完成；不创建真实输出，不启动后台循环播放。 / Awaits preparation and safe parking without a live output or playback loop. */
    public suspend fun preload(request: PrismMotionRequest): PrismMotionPreloadResult {
        return when (val loaded = execute(request.copy(autoPlay = false))) {
            is PrismMotionResult.Error -> PrismMotionPreloadResult.Error(request, loaded.error)
            is PrismMotionResult.Success -> {
                try {
                    loaded.closeAndAwait()
                    val retention = loaded.retention()
                    PrismMotionPreloadResult.Success(request, loaded.preparation, retention.first, retention.second,
                        loaded.dataSource, loaded.playbackReuse)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    PrismMotionPreloadResult.Error(request, error)
                }
            }
        }
    }

    /** 后台预加载；返回 Job，可取消/等待。 / Background preload with a cancellable, joinable Job. */
    public fun enqueuePreload(request: PrismMotionRequest): Job = scope.launch { preload(request) }

    /** 清理缓存，不破坏活动租约；已有 producer 不得在清理后重新填回旧条目。 / Clears idle retention without destroying active leases or allowing late producers to repopulate it. */
    public suspend fun clearMemory() {
        val disposal = mutex.withLock {
            allFlights.forEach { it.invalidated = true }
            flights.clear()
            Disposal().also { plan -> entries.values.toList().forEach { evictLocked(it, plan) } }
        }
        dispose(disposal)
    }

    public suspend fun invalidate(request: PrismMotionRequest) {
        val snapshot = withContext(Dispatchers.Default) { snapshot(request) }
        val engine = registry.engines.engineFor(snapshot) ?: return
        val key = key(engine, snapshot) ?: return
        val disposal = mutex.withLock {
            allFlights.filter { it.key == key }.forEach { flight ->
                flight.invalidated = true
                flight.revoked = true
                flight.flightKey?.let { if (flights[it] === flight) flights.remove(it) }
                flight.task.cancel(CancellationException("PrismMotion request was invalidated"))
            }
            Disposal().also { plan ->
                allEntries.filter { it.key == key }.forEach { entry ->
                    entry.revoked = true
                    evictLocked(entry, plan)
                }
            }
        }
        dispose(disposal)
    }

    /** 停止新请求并清理闲置资源；活动租约在各自 close 后最终销毁。 / Stops new work and clears idle retention; active leases are destroyed when they close. */
    public suspend fun shutdown() {
        val disposal = mutex.withLock {
            stopped = true
            allFlights.forEach { it.invalidated = true; it.task.cancel() }
            flights.clear()
            Disposal().also { plan -> entries.values.toList().forEach { evictLocked(it, plan) } }
        }
        dispose(disposal)
    }

    /** 不依赖宿主已取消作用域的关闭入口。 / Shutdown independent of an already-cancelled host scope. */
    public fun shutdownAsync(): Job = scope.async { shutdown() }

    private suspend fun acquire(request: PrismMotionRequest): Acquisition {
        val engine = registry.engines.engineFor(request) ?: error("No engine supports this Prism payload")
        val key = key(engine, request)
        var hit: Entry? = null
        lateinit var flight: Flight
        mutex.withLock {
            check(!stopped) { "PrismMotionLoader is shut down" }
            if (request.memoryCachePolicy.readEnabled && key != null) {
                entries.remove(key)?.let { entry ->
                    entries[key] = entry
                    entry.references++
                    hit = entry
                }
            }
            if (hit == null) {
                val flightKey = key?.takeUnless { request.memoryCachePolicy == PrismMotionCachePolicy.DISABLED }
                    ?.let { FlightKey(it, request.memoryCachePolicy) }
                flight = flightKey?.let(flights::get) ?: Flight(key, engine, request.memoryCachePolicy).also { created ->
                    created.task = scope.async(start = CoroutineStart.LAZY) { produce(created, request.source) }
                    if (flightKey != null) flights[flightKey] = created
                    allFlights += created
                }
                flight.waiters++
                // 已完成 flight 尚有其他 waiter 时，新加入者也必须拥有一个保留引用。
                // A late joiner must retain an already-published entry before leaving the lock.
                flight.entry?.let { published ->
                    check(!published.released && !published.revoked) { "Prepared entry is no longer valid" }
                    published.references++
                }
            }
        }
        hit?.let { return Acquisition(it, PrismMotionDataSource.MEMORY_CACHE) }
        var claimed = false
        var acquisitionFailure: Throwable? = null
        try {
            val result = flight.task.await()
            currentCoroutineContext().ensureActive()
            mutex.withLock {
                if (flight.revoked || result.revoked) throw CancellationException("PrismMotion request was invalidated")
            }
            claimed = true
            return Acquisition(result, PrismMotionDataSource.SOURCE)
        } catch (cancelled: CancellationException) {
            acquisitionFailure = cancelled
            throw cancelled
        } catch (error: Throwable) {
            acquisitionFailure = error
            throw error
        } finally {
            try {
                withContext(NonCancellable) {
                    val disposal = mutex.withLock {
                        flight.waiters--
                        if (claimed) flight.claimed++ else flight.entry?.let { it.references-- }
                        val plan = Disposal()
                        if (flight.waiters == 0) {
                            allFlights -= flight
                            flight.flightKey?.let { if (flights[it] === flight) flights.remove(it) }
                            if (flight.claimed == 0) {
                                flight.invalidated = true
                                flight.task.cancel()
                                flight.entry?.let { evictLocked(it, plan) }
                            }
                        }
                        flight.entry?.let { releaseAssetLocked(it, plan) }
                        plan
                    }
                    dispose(disposal)
                }
            } catch (cleanup: Throwable) {
                val original = acquisitionFailure
                if (original == null) throw cleanup
                val preferred = recordFailure(original, cleanup)
                if (preferred !== original) throw preferred
            }
        }
    }

    private suspend fun produce(flight: Flight, source: PrismMotionSource): Entry {
        var asset: PrismMotionPreparedAsset? = null
        var adopted = false
        try {
            val prepared = prepareSlots.withPermit {
                (flight.engine as? PrismMotionPreparingEngine)?.prepare(source) ?: LegacyAsset(flight.engine, source)
            }
            asset = prepared
            require(prepared.engineId == flight.engine.id) { "Prepared asset belongs to a different engine" }
            require(prepared.memorySizeBytes >= 0) { "Prepared memory size must be nonnegative" }
            currentCoroutineContext().ensureActive()
            val entry = Entry(flight.key, flight.engine, prepared)
            val disposal = mutex.withLock {
                entry.references = flight.waiters
                entry.revoked = flight.revoked
                flight.entry = entry
                allEntries += entry
                adopted = true
                val plan = Disposal()
                if (!stopped && !flight.invalidated && flight.writes && flight.waiters > 0 &&
                    flight.key != null && flight.flightKey != null && flights[flight.flightKey] === flight &&
                    entry.cost <= maxMemoryBytes && maxMemoryEntries > 0
                ) {
                    entries[flight.key]?.let { evictLocked(it, plan) }
                    trimIdleLocked(entry.cost, maxIdlePlayers, plan)
                    while (entries.isNotEmpty() && (entries.size >= maxMemoryEntries || cacheBytes > maxMemoryBytes - entry.cost)) {
                        evictLocked(entries.values.first(), plan)
                    }
                    entries[flight.key] = entry
                    entry.cached = true
                    cacheBytes += entry.cost
                }
                releaseAssetLocked(entry, plan)
                plan
            }
            dispose(disposal)
            return entry
        } finally {
            if (!adopted) withContext(NonCancellable + Dispatchers.Default) { asset?.release() }
        }
    }

    /** producer 的 Job 不随 awaiter 取消：跨 dispatcher 的 factory 自然返回后再确定资源归属。
     * The producer is not cancelled with its waiter: let cross-dispatcher factories return before settling ownership. */
    private suspend fun createOwnedResource(entry: Entry): PrismMotionResource {
        var started = false
        try {
            val handoff = ResourceHandoff { orphan -> scope.async { cleanupFailed(entry, orphan) } }
            scope.async {
                var created: PrismMotionResource? = null
                var settled = false
                try {
                    val produced = prepareSlots.withPermit { entry.asset.createResource() }
                    created = produced
                    settled = true
                    if (!handoff.offer(produced)) cleanupFailed(entry, produced)
                } catch (cancelled: CancellationException) {
                    var failure: Throwable = cancelled
                    if (!settled) {
                        try { cleanupFailed(entry, created) } catch (cleanup: Throwable) {
                            failure = recordFailure(failure, cleanup)
                        }
                    }
                    handoff.fail(failure)
                } catch (error: Throwable) {
                    var failure: Throwable = error
                    if (!settled) {
                        try { cleanupFailed(entry, created) } catch (cleanup: Throwable) {
                            failure = recordFailure(failure, cleanup)
                        }
                    }
                    handoff.fail(failure)
                }
            }
            started = true
            return handoff.claim()
        } catch (cancelled: CancellationException) {
            if (!started) cleanupFailed(entry, null)
            throw cancelled
        } catch (error: Throwable) {
            if (!started) cleanupFailed(entry, null)
            throw error
        }
    }

    /** 所有发布入口共享同一 close/gate/回收路径；调用方持有 mutex。 / All publication paths share close/gate/recycling; caller holds mutex. */
    private fun successLocked(
        request: PrismMotionRequest,
        entry: Entry,
        resource: PrismMotionResource,
        dataSource: PrismMotionDataSource,
        reuse: PrismMotionPlaybackReuse,
        preparation: PrismMotionPreparation,
        alias: AssetAlias?,
        rememberedPlayback: (() -> Unit)? = null,
        renderer: PrismMotionRenderer? = rendererFor(entry.key?.engine ?: entry.engine.id),
    ): PrismMotionResult.Success = PrismMotionResult.Success(
        request, entry.engine, resource, dataSource, reuse, preparation, entry.key?.toString(),
        renderer,
        retention = { mutex.withLock { entry.cached to entry.idle.any { it.resource === resource } } },
        rememberedPlayback = rememberedPlayback,
    ) { success ->
        scope.launch {
            try {
                success.awaitCommands()
                if (success.canRecycle) recycle(entry, resource, request.memoryCachePolicy, alias)
                else cleanupFailed(entry, resource)
                success.completion.complete(Unit)
            } catch (cancelled: CancellationException) {
                success.completion.completeExceptionally(cancelled)
                throw cancelled
            } catch (error: Throwable) {
                success.completion.completeExceptionally(error)
            }
        }
    }

    private fun assetAlias(request: PrismMotionRequest): AssetAlias? {
        val source = request.source as? PrismMotionSource.Asset ?: return null
        return AssetAlias(source, request.engine, request.memoryCacheKey, request.sourceVersion)
    }

    private suspend fun recycle(entry: Entry, resource: PrismMotionResource, policy: PrismMotionCachePolicy, alias: AssetAlias?) {
        withContext(NonCancellable + Dispatchers.Default) {
            var retained = false
            var failure: Throwable? = null
            try {
                (resource as? PrismMotionFrameObservable)?.setFrameObserver(null)
                resource.pause()
                val parked = (resource as? PrismMotionWarmResource)?.parkAndReset() == true
                val healthy = parked && resource.playbackError == null
                // 认证 getter 只在后台 park 完成后读取；同步 claim 仅看 Loader 自有快照。
                // Certification is read only here, on the worker after park; synchronous claims read loader-owned snapshots only.
                val immediate = (resource as? PrismMotionImmediateWarmResource)?.takeIf { healthy && alias != null }
                val preparation = immediate?.retainedPreparation?.takeIf { it == PrismMotionPreparation.GPU_RESIDENT }
                val renderer = if (preparation != null) rendererFor(entry.key?.engine ?: entry.engine.id) else null
                val cost = if (healthy) (resource as PrismMotionWarmResource).retainedMemoryBytes ?: 0L else 0L
                require(cost >= 0) { "Retained player memory size must be nonnegative" }
                val disposal = mutex.withLock {
                    val plan = Disposal()
                    if (healthy && policy.writeEnabled && !stopped && !entry.revoked && entry.cached &&
                        maxIdlePlayers > 0 && entry.idle.isEmpty() && cost <= maxMemoryBytes - entry.cost
                    ) {
                        trimIdleLocked(cost, maxIdlePlayers - 1, plan)
                        if (cacheBytes <= maxMemoryBytes - cost) {
                            val item = Idle(entry, resource, alias, preparation, immediate, renderer, cost)
                            idle += item
                            entry.idle += item
                            cacheBytes += cost
                            retained = true
                        }
                    }
                    plan
                }
                dispose(disposal)
            } catch (cancelled: CancellationException) {
                failure = cancelled
            } catch (error: Throwable) {
                failure = error
            } finally {
                if (!retained) {
                    try { disposeResource(Idle(entry, resource)) } catch (cancelled: CancellationException) {
                        failure = recordFailure(failure, cancelled)
                    } catch (error: Throwable) {
                        failure = recordFailure(failure, error)
                    }
                }
            }
            failure?.let { throw it }
        }
    }

    private suspend fun cleanupFailed(entry: Entry?, resource: PrismMotionResource?) {
        if (entry == null) return
        withContext(NonCancellable + Dispatchers.Default) {
            val disposal = mutex.withLock { Disposal().also { evictLocked(entry, it) } }
            var failure: Throwable? = null
            try { dispose(disposal) } catch (cancelled: CancellationException) {
                failure = cancelled
            } catch (error: Throwable) { failure = error }
            try {
                if (resource != null) disposeResource(Idle(entry, resource)) else {
                    val plan = mutex.withLock {
                        entry.references--
                        Disposal().also { releaseAssetLocked(entry, it) }
                    }
                    dispose(plan)
                }
            } catch (cancelled: CancellationException) {
                failure = recordFailure(failure, cancelled)
            } catch (error: Throwable) { failure = recordFailure(failure, error) }
            failure?.let { throw it }
        }
    }

    private fun trimIdleLocked(additionalBytes: Long, limit: Int, disposal: Disposal) {
        while (idle.size > limit || cacheBytes > maxMemoryBytes - additionalBytes) {
            val old = if (idle.size > limit) idle.first() else idle.firstOrNull { it.cost > 0 } ?: break
            removeIdleLocked(old)
            disposal.resources += old
        }
    }

    private fun removeIdleLocked(item: Idle) {
        check(idle.remove(item) && item.entry.idle.remove(item))
        cacheBytes -= item.cost
    }

    private fun evictLocked(entry: Entry, disposal: Disposal) {
        if (entry.cached) {
            entries.entries.firstOrNull { it.value === entry }?.let { entries.remove(it.key) }
            entry.cached = false
            cacheBytes -= entry.cost
        }
        entry.idle.toList().forEach { item -> removeIdleLocked(item); disposal.resources += item }
        releaseAssetLocked(entry, disposal)
    }

    private fun releaseAssetLocked(entry: Entry, disposal: Disposal) {
        if (!entry.cached && entry.references == 0 && !entry.released) {
            entry.released = true
            allEntries -= entry
            disposal.assets += entry.asset
        }
    }

    private suspend fun dispose(disposal: Disposal) {
        withContext(NonCancellable + Dispatchers.Default) {
            var failure: Throwable? = null
            disposal.resources.forEach { item ->
                try { disposeResource(item) } catch (cancelled: CancellationException) {
                    failure = recordFailure(failure, cancelled)
                } catch (error: Throwable) { failure = recordFailure(failure, error) }
            }
            disposal.assets.forEach { asset ->
                try { asset.release() } catch (error: Throwable) { failure = recordFailure(failure, error) }
            }
            failure?.let { throw it }
        }
    }

    private suspend fun disposeResource(item: Idle) {
        var failure: Throwable? = null
        try {
            val warm = item.resource as? PrismMotionWarmResource
            if (warm != null) warm.releaseAndAwait() else item.resource.release()
        } catch (error: Throwable) { failure = error }
        val disposal = mutex.withLock {
            item.entry.references--
            Disposal().also { releaseAssetLocked(item.entry, it) }
        }
        try { dispose(disposal) } catch (cancelled: CancellationException) {
            failure = recordFailure(failure, cancelled)
        } catch (error: Throwable) { failure = recordFailure(failure, error) }
        failure?.let { throw it }
    }

    private fun recordFailure(current: Throwable?, next: Throwable): Throwable {
        if (current == null || current === next) return next
        return if (next is CancellationException && current !is CancellationException) {
            next.addSuppressed(current)
            next
        } else {
            current.addSuppressed(next)
            current
        }
    }

    private suspend fun key(engine: PrismMotionEngine, request: PrismMotionRequest): Key? {
        if (engine !is PrismMotionPreparingEngine) return null
        val source = request.source
        val identity = request.memoryCacheKey ?: when {
            source is PrismMotionSource.File && request.sourceVersion != null -> "file:${source.path}"
            else -> withContext(Dispatchers.Default) { engine.cacheKey(source) }
        } ?: return null
        return Key(engine.id, identity, request.sourceVersion)
    }

    private fun snapshot(request: PrismMotionRequest): PrismMotionRequest = when (val source = request.source) {
        is PrismMotionSource.Bytes -> request.copy(source = PrismMotionSource.Bytes(source.bytes.copyOf()))
        else -> request
    }

    private class LegacyAsset(private val engine: PrismMotionEngine, private val source: PrismMotionSource) : PrismMotionPreparedAsset {
        override val engineId = engine.id
        override val width = 0
        override val height = 0
        override val durationMs = 0L
        override val memorySizeBytes = 0L
        override val preparation = PrismMotionPreparation.METADATA
        override suspend fun createResource(): PrismMotionResource = engine.open(source)
    }
}

/** 取消的 awaiter 不拥有 producer；迟到资源只由 offer/claim/abandon 三方中的唯一赢家接管。
 * A cancelled waiter does not cancel its producer; offer/claim/abandon settle each resource exactly once. */
private class ResourceHandoff(private val onOrphan: (PrismMotionResource) -> Unit) {
    private sealed interface State {
        data object Waiting : State
        data class Offered(val resource: PrismMotionResource) : State
        data object Claimed : State
        data object Abandoned : State
        data object Failed : State
    }
    private val state = MutableStateFlow<State>(State.Waiting)
    private val ready = CompletableDeferred<Unit>()

    fun offer(resource: PrismMotionResource): Boolean {
        if (!state.compareAndSet(State.Waiting, State.Offered(resource))) return false
        ready.complete(Unit)
        return true
    }

    fun fail(error: Throwable) {
        if (state.compareAndSet(State.Waiting, State.Failed)) ready.completeExceptionally(error)
    }

    suspend fun claim(): PrismMotionResource {
        try {
            ready.await()
            currentCoroutineContext().ensureActive()
            while (true) {
                when (val old = state.value) {
                    is State.Offered -> if (state.compareAndSet(old, State.Claimed)) return old.resource
                    State.Abandoned -> throw CancellationException("Resource waiter was cancelled")
                    else -> error("Resource handoff is not available")
                }
            }
        } catch (cancelled: CancellationException) {
            abandon()
            throw cancelled
        } catch (error: Throwable) {
            abandon()
            throw error
        }
    }

    private fun abandon() {
        while (true) {
            when (val old = state.value) {
                State.Waiting -> if (state.compareAndSet(old, State.Abandoned)) {
                    ready.cancel()
                    return
                }
                is State.Offered -> if (state.compareAndSet(old, State.Abandoned)) {
                    onOrphan(old.resource)
                    return
                }
                else -> return
            }
        }
    }
}

/** CAS 租约门：关闭后拒绝新操作，并在归池前排空已经进入的同步命令/回调。 / CAS lease gate rejects new operations and drains entered commands before pooling. */
private class LeaseGate {
    private data class State(val revoked: Boolean = false, val readers: Int = 0)
    private val state = MutableStateFlow(State())
    val isClosed: Boolean get() = state.value.revoked

    fun enter(): Boolean {
        while (true) {
            val old = state.value
            if (old.revoked) return false
            if (state.compareAndSet(old, old.copy(readers = old.readers + 1))) return true
        }
    }

    fun leave() {
        while (true) {
            val old = state.value
            check(old.readers > 0)
            if (state.compareAndSet(old, old.copy(readers = old.readers - 1))) return
        }
    }

    fun revoke(): Boolean {
        while (true) {
            val old = state.value
            if (old.revoked) return false
            if (state.compareAndSet(old, old.copy(revoked = true))) return true
        }
    }

    suspend fun awaitIdle() { state.first { it.readers == 0 } }
}

/** 旧租约的命令、输出状态和晚到 observer 在复用后全部失效。 / Revokes commands, output acknowledgements and late observers from an old lease. */
private class GuardedResource(
    private val delegate: PrismMotionResource,
    private val gate: LeaseGate,
    private val close: () -> Unit,
) : PrismMotionResource, PrismMotionFrameObservable {
    private inline fun <T> read(fallback: T, action: () -> T): T {
        if (!gate.enter()) return fallback
        return try { action().let { if (gate.isClosed) fallback else it } } finally { gate.leave() }
    }
    private inline fun command(action: () -> Unit) {
        if (!gate.enter()) return
        try { action() } finally { gate.leave() }
    }
    override val width: Int get() = read(0) { delegate.width }
    override val height: Int get() = read(0) { delegate.height }
    override val durationMs: Long get() = read(0L) { delegate.durationMs }
    override val hasOutput: Boolean get() = read(false) { delegate.hasOutput }
    override val progress: Float get() = read(0f) { delegate.progress }
    override val isPlaying: Boolean get() = read(false) { delegate.isPlaying }
    override val presentedFrameCount: Long? get() = read<Long?>(null) { delegate.presentedFrameCount }
    override val playbackError: Throwable? get() = read<Throwable?>(null) { delegate.playbackError }
    override fun setRepeatCount(repeatCount: Int) = command { delegate.setRepeatCount(repeatCount) }
    override fun attach(surface: PrismMotionSurface, width: Int, height: Int) = command { delegate.attach(surface, width, height) }
    override fun resize(width: Int, height: Int) = command { delegate.resize(width, height) }
    override fun detach() = command { delegate.detach() }
    override fun play() = command { delegate.play() }
    override fun pause() = command { delegate.pause() }
    override fun seekTo(progress: Float) = command { delegate.seekTo(progress) }
    override fun release() = close()
    override fun setFrameObserver(observer: PrismMotionFrameObserver?) = command {
        (delegate as? PrismMotionFrameObservable)?.setFrameObserver(observer?.let { target ->
            PrismMotionFrameObserver { timestamp -> command { target.onFramePresented(timestamp) } }
        })
    }
}
