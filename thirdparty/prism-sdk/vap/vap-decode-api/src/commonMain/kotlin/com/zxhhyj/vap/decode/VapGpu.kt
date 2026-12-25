package com.zxhhyj.vap.decode

/**
 * 进程级 GPU 后端偏好。
 *
 * 平台实现在解码会话打开时验证后端可用性，因此无需启动注册或安装 Context。
 *
 * Process-wide GPU backend preference.
 *
 * Platform implementations validate backend availability when a decode session opens,
 * so no startup registration or context installation is required.
 */
public object VapGpu {
    /** 会话未覆盖时使用的进程默认值。 / Process default used when a session does not override. */
    public var defaultBackend: VapGpuBackend = VapGpuBackend.Vulkan

    /** 根据 [defaultBackend] 解析会话偏好。 / Resolves a per-session preference against [defaultBackend]. */
    public fun resolve(preferred: VapGpuBackend? = null): VapGpuBackend =
        preferred ?: defaultBackend

    public fun isOpenGl(backend: VapGpuBackend): Boolean = false
}
