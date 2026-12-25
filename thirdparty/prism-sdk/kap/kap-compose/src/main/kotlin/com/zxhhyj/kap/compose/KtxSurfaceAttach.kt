package com.zxhhyj.kap.compose

internal enum class KtxSurfaceAttachResult { Stale, Failed, Attached }

/** 原生 attach 可能比 Surface 活得更久；调用前后都要校验所有权。 / Native attach can outlive its Surface; check ownership on both sides of the call. */
internal inline fun attachKtxSurfaceIfCurrent(
    isCurrent: () -> Boolean,
    attach: () -> Boolean,
): KtxSurfaceAttachResult {
    if (!isCurrent()) return KtxSurfaceAttachResult.Stale
    val attached = attach()
    return when {
        !isCurrent() -> KtxSurfaceAttachResult.Stale
        attached -> KtxSurfaceAttachResult.Attached
        else -> KtxSurfaceAttachResult.Failed
    }
}
