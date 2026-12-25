package com.zxhhyj.prism.motion.engine.kap

import android.content.Context
import com.zxhhyj.prism.motion.PrismEngineId
import com.zxhhyj.prism.motion.PrismMotionEngine
import com.zxhhyj.prism.motion.PrismMotionEngineContext
import com.zxhhyj.prism.motion.PrismMotionEngineFactory
import com.zxhhyj.prism.motion.compose.PrismMotionRenderer
import com.zxhhyj.prism.motion.compose.PrismMotionRendererFactory

public actual object KapEngineFactory : PrismMotionEngineFactory {
    override val id: PrismEngineId = PrismEngineId("kap")
    override fun create(context: PrismMotionEngineContext): PrismMotionEngine {
        val androidContext = context.platformContext as? Context
            ?: error("Kap engine requires an Android application Context")
        return PrismMotionKapEngine(androidContext)
    }
}

public actual object KapRendererFactory : PrismMotionRendererFactory {
    override val id: PrismEngineId = PrismEngineId("kap")
    override fun create(): PrismMotionRenderer = PrismMotionKapRenderer
}

/** ServiceLoader 需要公开无参构造；Kotlin object 不满足。 / ServiceLoader needs a public no-arg constructor; Kotlin objects do not qualify. */
public class KapEngineFactoryProvider : PrismMotionEngineFactory {
    override val id: PrismEngineId get() = KapEngineFactory.id
    override fun create(context: PrismMotionEngineContext): PrismMotionEngine = KapEngineFactory.create(context)
}

public class KapRendererFactoryProvider : PrismMotionRendererFactory {
    override val id: PrismEngineId get() = KapRendererFactory.id
    override fun create(): PrismMotionRenderer = KapRendererFactory.create()
}
