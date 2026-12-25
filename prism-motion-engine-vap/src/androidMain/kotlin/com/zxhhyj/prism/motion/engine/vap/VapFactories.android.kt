package com.zxhhyj.prism.motion.engine.vap

import android.content.Context
import com.zxhhyj.prism.motion.PrismEngineId
import com.zxhhyj.prism.motion.PrismMotionEngine
import com.zxhhyj.prism.motion.PrismMotionEngineContext
import com.zxhhyj.prism.motion.PrismMotionEngineFactory
import com.zxhhyj.prism.motion.compose.PrismMotionRenderer
import com.zxhhyj.prism.motion.compose.PrismMotionRendererFactory

public actual object VapEngineFactory : PrismMotionEngineFactory {
    override val id: PrismEngineId = PrismEngineId("vap")
    override fun create(context: PrismMotionEngineContext): PrismMotionEngine {
        val androidContext = context.platformContext as? Context
            ?: error("Vap engine requires an Android application Context")
        return PrismMotionVapEngine(androidContext)
    }
}

public actual object VapRendererFactory : PrismMotionRendererFactory {
    override val id: PrismEngineId = PrismEngineId("vap")
    override fun create(): PrismMotionRenderer = PrismMotionVapRenderer
}

/** ServiceLoader 需要公开无参构造；Kotlin object 不满足。 / ServiceLoader needs a public no-arg constructor; Kotlin objects do not qualify. */
public class VapEngineFactoryProvider : PrismMotionEngineFactory {
    override val id: PrismEngineId get() = VapEngineFactory.id
    override fun create(context: PrismMotionEngineContext): PrismMotionEngine = VapEngineFactory.create(context)
}

public class VapRendererFactoryProvider : PrismMotionRendererFactory {
    override val id: PrismEngineId get() = VapRendererFactory.id
    override fun create(): PrismMotionRenderer = VapRendererFactory.create()
}
