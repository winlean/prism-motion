package com.zxhhyj.prism.motion

import com.zxhhyj.prism.motion.compose.PrismMotionLoader
import com.zxhhyj.prism.motion.compose.PrismMotionRegistry
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SingletonPrismMotionLoaderTest {
    @Test
    fun defaultFactoryConfiguresBoundedLoaderWithoutOpeningAnAsset() = runBlocking {
        val loader = createDefaultPrismMotionLoader()
        try {
            assertEquals(64L * 1024 * 1024, loader.maxMemoryBytes)
            assertEquals(16, loader.maxMemoryEntries)
            assertEquals(4, loader.maxIdlePlayers)
            assertEquals(2, loader.maxConcurrentPrepares)
        } finally {
            loader.shutdown()
        }
    }

    @Test
    fun concurrentSingletonGetsReturnTheSameInstanceWithoutOpeningAnAsset() {
        val results = concurrentGets { SingletonPrismMotionLoader.get() }
        results.forEach { assertSame(results.first(), it) }
    }

    @Test
    fun customFactoryIsLazyFirstWinsAndNeverReplacesTheLiveInstance() = runBlocking {
        val defaultCalls = AtomicInteger()
        val customCalls = AtomicInteger()
        val loader = emptyLoader()
        val holder = SingletonPrismMotionLoaderHolder<String>({
            defaultCalls.incrementAndGet()
            error("Default factory must not run")
        })
        try {
            assertTrue(holder.setSafe { parameter ->
                assertEquals("application", parameter)
                customCalls.incrementAndGet()
                loader
            })
            assertFalse(holder.setSafe { error("Second factory must not run") })
            assertEquals(0, customCalls.get())
            assertSame(loader, holder.get("application"))
            assertFalse(holder.setSafe { error("Live loader must not be replaced") })
            assertSame(loader, holder.get("another host"))
            assertEquals(1, customCalls.get())
            assertEquals(0, defaultCalls.get())
        } finally {
            loader.shutdown()
        }
    }

    @Test
    fun concurrentCustomHolderInitializesAndNotifiesExactlyOnce() = runBlocking {
        val creations = AtomicInteger()
        val registrations = AtomicInteger()
        val loader = emptyLoader()
        val holder = SingletonPrismMotionLoaderHolder<Unit>(
            defaultFactory = { error("Custom factory must win") },
            onCreate = { _, created ->
                assertSame(loader, created)
                registrations.incrementAndGet()
            },
        )
        try {
            assertTrue(holder.setSafe { creations.incrementAndGet(); loader })
            concurrentGets { holder.get(Unit) }.forEach { assertSame(loader, it) }
            assertEquals(1, creations.get())
            assertEquals(1, registrations.get())
            assertFalse(holder.setSafe { emptyLoader() })
        } finally {
            loader.shutdown()
        }
    }

    @Test
    fun failedFactoryDoesNotPublishAnInstanceAndCanBeRetried() = runBlocking {
        val attempts = AtomicInteger()
        val registrations = AtomicInteger()
        val loader = emptyLoader()
        val holder = SingletonPrismMotionLoaderHolder<Unit>(
            defaultFactory = {
                if (attempts.incrementAndGet() == 1) error("Expected initialization failure")
                loader
            },
            onCreate = { _, _ -> registrations.incrementAndGet() },
        )
        try {
            assertFailsWith<IllegalStateException> { holder.get(Unit) }
            assertSame(loader, holder.get(Unit))
            assertSame(loader, holder.get(Unit))
            assertEquals(2, attempts.get())
            assertEquals(1, registrations.get())
        } finally {
            loader.shutdown()
        }
    }

    @Test
    fun recursiveFactoryFailsClearlyAndCannotInstallAnotherFactoryWhileCreating() = runBlocking {
        val loader = emptyLoader()
        lateinit var holder: SingletonPrismMotionLoaderHolder<Unit>
        holder = SingletonPrismMotionLoaderHolder<Unit>({
            assertFalse(holder.setSafe { loader })
            holder.get(Unit)
        })
        try {
            val error = assertFailsWith<IllegalStateException> { holder.get(Unit) }
            assertTrue(error.message.orEmpty().contains("recursively"))
            assertTrue(holder.setSafe { loader })
            assertSame(loader, holder.get(Unit))
        } finally {
            loader.shutdown()
        }
    }

    private fun emptyLoader(): PrismMotionLoader = PrismMotionLoader(PrismMotionRegistry(emptyList(), emptyMap()))

    private fun concurrentGets(get: () -> PrismMotionLoader): List<PrismMotionLoader> {
        val executor = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        try {
            val futures = List(32) {
                executor.submit(Callable {
                    check(start.await(5, TimeUnit.SECONDS)) { "Timed out waiting to start concurrent gets" }
                    get()
                })
            }
            start.countDown()
            return futures.map { it.get(5, TimeUnit.SECONDS) }
        } finally {
            start.countDown()
            executor.shutdownNow()
            check(executor.awaitTermination(5, TimeUnit.SECONDS)) { "Concurrent get workers did not stop" }
        }
    }
}
