package com.zxhhyj.prism.motion.engine.kap

import com.zxhhyj.prism.motion.PrismEngineId
import com.zxhhyj.prism.motion.PrismMotionEngine
import com.zxhhyj.prism.motion.PrismMotionEngineContext
import com.zxhhyj.prism.motion.PrismMotionEngineRef

/** KAP 引擎 token；显式指定时用 `engine = Kap`。 / KAP engine token for explicit selection. */
public object Kap : PrismMotionEngineRef {
    override val id: PrismEngineId = PrismEngineId("kap")

    override fun create(context: PrismMotionEngineContext): PrismMotionEngine =
        KapEngineFactory.create(context)
}
