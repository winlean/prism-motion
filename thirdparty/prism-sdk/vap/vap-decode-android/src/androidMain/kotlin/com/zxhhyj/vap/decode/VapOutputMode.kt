package com.zxhhyj.vap.decode

/**
 * 选择解码管线如何将合成后的帧呈现出去。
 *
 * Strategy for getting composited frames out of the decode pipeline.
 *
 * - 输出离屏位图。 / [HardwareBuffer]: produce an [android.graphics.Bitmap] per frame for callers
 *   that render offscreen (e.g. Compose drawing into an ImageBitmap).
 * - 投递到用户 Surface，由 SF 在 vsync 合成。 / [WindowSurface]: present frames directly into a user-supplied [android.view.Surface]
 *   (e.g. SurfaceView / TextureView) so SurfaceFlinger composites on vsync.
 */
public enum class VapOutputMode {
    HardwareBuffer,
    WindowSurface,
}
