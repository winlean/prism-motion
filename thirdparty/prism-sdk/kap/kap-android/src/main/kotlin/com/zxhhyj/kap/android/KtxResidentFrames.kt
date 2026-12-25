package com.zxhhyj.kap.android

/** 归播放器所有；输出 detach 不会驱逐纹理。 / Player-owned; output detach does not evict the texture. */
internal class KtxResidentFrames(size: Int) {
    @PublishedApi internal val frames = IntArray(size) { it }

    inline fun present(frame: Int, resident: (Int) -> Boolean, upload: (Int) -> Boolean): Boolean {
        val slot = frame % frames.size
        // 仅渲染失败时不得替换纹理层。
        // Render-only failure cannot replace the texture layer.
        if (frames[slot] == frame) return resident(slot)
        // 即使 WSI present 失败，队列提交也可能已经覆盖该槽位。
        // Queue submit may have overwritten the slot even when WSI present failed.
        frames[slot] = -1
        return upload(slot).also { if (it) frames[slot] = frame }
    }
}
