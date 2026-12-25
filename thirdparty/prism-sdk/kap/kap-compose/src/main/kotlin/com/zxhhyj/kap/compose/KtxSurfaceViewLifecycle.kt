package com.zxhhyj.kap.compose

/** 一个 holder 生命周期只能在其原始几何尺寸下证明缓冲是新的。 / A holder lifetime can prove a fresh buffer only at its original geometry. */
internal class KtxSurfaceViewLifecycle {
    enum class Change { Ignore, Attach, Replace }

    private var created = false
    private var replacementRequested = false
    private var width = 0
    private var height = 0

    fun onCreated() {
        if (replacementRequested) return
        created = true
        width = 0
        height = 0
    }

    fun onChanged(width: Int, height: Int): Change {
        if (!created || replacementRequested) return Change.Ignore
        if (this.width == 0) {
            if (width <= 0 || height <= 0) return Change.Ignore
            this.width = width
            this.height = height
            return Change.Attach
        }
        if (this.width == width && this.height == height) return Change.Ignore
        replacementRequested = true
        return Change.Replace
    }

    fun onDestroyed() {
        created = false
        width = 0
        height = 0
    }
}
