package com.zxhhyj.prism.motion

import com.zxhhyj.prism.motion.compose.PrismMotionLoader

/** 两个平台共享的同步初始化门；不保留 get 的上下文参数。 / Shared initialization gate that never retains the get argument. */
internal class SingletonPrismMotionLoaderHolder<P>(
    private val defaultFactory: (P) -> PrismMotionLoader,
    private val onCreate: (P, PrismMotionLoader) -> Unit = { _, _ -> },
) {
    private var instance: PrismMotionLoader? = null
    private var factory: ((P) -> PrismMotionLoader)? = null
    private var creating = false

    fun get(parameter: P): PrismMotionLoader = synchronized(this) {
        instance?.let { return@synchronized it }
        check(!creating) { "SingletonPrismMotionLoader factory must not call get() recursively" }
        creating = true
        try {
            val created = (factory ?: defaultFactory)(parameter)
            onCreate(parameter, created)
            instance = created
            factory = null
            created
        } finally {
            creating = false
        }
    }

    fun setSafe(factory: (P) -> PrismMotionLoader): Boolean = synchronized(this) {
        if (instance != null || creating || this.factory != null) {
            false
        } else {
            this.factory = factory
            true
        }
    }
}
