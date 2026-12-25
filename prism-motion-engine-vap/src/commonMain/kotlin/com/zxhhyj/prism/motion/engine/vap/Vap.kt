package com.zxhhyj.prism.motion.engine.vap

import com.zxhhyj.prism.motion.PrismEngineId
import com.zxhhyj.prism.motion.PrismMotionEngine
import com.zxhhyj.prism.motion.PrismMotionEngineContext
import com.zxhhyj.prism.motion.PrismMotionEngineRef

/** VAP 引擎 token；显式指定时用 `engine = Vap`。 / VAP engine token for explicit selection. */
public object Vap : PrismMotionEngineRef {
    override val id: PrismEngineId = PrismEngineId("vap")

    override fun create(context: PrismMotionEngineContext): PrismMotionEngine =
        VapEngineFactory.create(context)
}
