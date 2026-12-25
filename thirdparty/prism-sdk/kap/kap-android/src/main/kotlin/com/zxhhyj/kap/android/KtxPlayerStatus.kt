package com.zxhhyj.kap.android

/** 播放器生命周期，对齐 Coil painter。 / Player lifecycle, modeled on Coil's painter state. */
public sealed interface KtxPlayerStatus {
    public data object Idle : KtxPlayerStatus

    public data object Preparing : KtxPlayerStatus

    public data object Ready : KtxPlayerStatus

    public data class Failed(public val error: Throwable) : KtxPlayerStatus
}
