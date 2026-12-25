package com.zxhhyj.vap.decode

/**
 * 直接创建 JVM 解码器实现，无需全局注册。
 *
 * Creates the JVM decoder implementation without global registration.
 */
public fun createJvmVapFrameDecoder(): VapFrameDecoder = JvmVapFrameDecoder()
