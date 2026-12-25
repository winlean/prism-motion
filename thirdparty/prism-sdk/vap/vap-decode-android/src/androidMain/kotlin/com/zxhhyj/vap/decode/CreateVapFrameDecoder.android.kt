package com.zxhhyj.vap.decode

/**
 * 直接创建 Android 解码器实现，无需全局注册。
 *
 * Creates the Android decoder implementation without global registration.
 */
public fun createAndroidVapFrameDecoder(): VapSurfaceFrameDecoder = AndroidVapFrameDecoder()
