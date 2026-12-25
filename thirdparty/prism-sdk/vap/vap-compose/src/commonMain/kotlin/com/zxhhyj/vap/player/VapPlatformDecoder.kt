package com.zxhhyj.vap.player

import com.zxhhyj.vap.decode.VapFrameDecoder

/**
 * 创建当前平台 source set 提供的解码器。
 *
 * Creates the decoder supplied by the current platform source set.
 */
internal expect fun createPlatformVapFrameDecoder(): VapFrameDecoder
