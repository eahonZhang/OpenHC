package io.github.gcbond.openhc.projection

import io.github.gcbond.openhc.platform.media.VideoViewport

/**
 * 占位快照在悬浮视图里的摆放：普通情况按 [VideoViewport] 把内容区（视频去掉左侧 Dock）等比放进视图；
 * 画布重连过渡期旧画布比例和悬浮框对不上时，等比放大到填满视图（[fill] = true）；
 * 显示 Dock 浮层时左上对齐、只裁右侧/底部，保证 Dock 完整可见；不显示 Dock 时居中裁剪。
 * Dock 浮层始终贴着内容区左边缘，与内容区同一缩放、同一高度。
 *
 * 纯逻辑、不引用安卓类（[DockOverlayProjectionView] 的 SnapshotView 按这里的结果往 Canvas 上画），方便单测。
 */
object SnapshotLayout {

    /** 矩形（视图坐标或位图像素，浮点；超出视图时由视图边界裁掉）。 */
    data class Box(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
    }

    /** 快照的源区域（位图像素）和目标区域（视图坐标）。 */
    data class Placement(
        /** 内容区（去掉左侧 Dock）的源区域。 */
        val contentSource: Box,
        /** 内容区在视图里的位置。 */
        val contentDest: Box,
        /** Dock 浮层的源区域；不显示浮层、没裁 Dock 时为 null。 */
        val dockSource: Box?,
        /** Dock 浮层在视图里的位置；始终贴着内容区左边缘。 */
        val dockDest: Box?,
    )

    /**
     * 算出一帧快照怎么摆。尺寸非法返回 null。
     *
     * [cropLeftFraction]：左侧 Dock 占比（按位图宽算）；[showDock]：是否叠 Dock 浮层；
     * [fill]：true 时填满视图；显示 Dock 浮层时左上对齐（只裁右侧/底部），否则居中裁剪；
     * false 时按 [VideoViewport] 等比居中留黑边。
     */
    fun place(
        viewWidth: Int,
        viewHeight: Int,
        bitmapWidth: Int,
        bitmapHeight: Int,
        cropLeftFraction: Float,
        showDock: Boolean = false,
        fill: Boolean = false,
    ): Placement? {
        if (viewWidth <= 0 || viewHeight <= 0 || bitmapWidth <= 0 || bitmapHeight <= 0) return null
        val viewport = VideoViewport(
            viewWidth = viewWidth,
            viewHeight = viewHeight,
            videoWidth = bitmapWidth,
            videoHeight = bitmapHeight,
            cropLeftFraction = cropLeftFraction,
            stretch = false,
            dockOverlay = showDock,
        )
        val sourceLeft = viewport.sourceLeft
        val sourceWidth = bitmapWidth - sourceLeft
        if (sourceWidth <= 0) return null
        val contentSource = Box(sourceLeft.toFloat(), 0f, bitmapWidth.toFloat(), bitmapHeight.toFloat())
        val contentDest: Box
        val dockDest: Box?
        if (fill) {
            // 重连过渡期：旧画布比例和悬浮框不一致，等比放大到填满框，不留黑边。
            // 显示 Dock 浮层时不能居中裁剪：内容区左移会把贴在它左边缘的 Dock 推出视图外，只露出半截；
            // 改为左上对齐，把多出来的一截裁在右侧/底部，Dock 就能完整显示。不显示 Dock 时才居中裁剪。
            val scale = maxOf(viewWidth.toFloat() / sourceWidth, viewHeight.toFloat() / bitmapHeight)
            val drawnWidth = sourceWidth * scale
            val drawnHeight = bitmapHeight * scale
            val keepDockWhole = showDock && sourceLeft > 0
            val left = if (keepDockWhole) 0f else (viewWidth - drawnWidth) / 2f
            val top = if (keepDockWhole) 0f else (viewHeight - drawnHeight) / 2f
            contentDest = Box(left, top, left + drawnWidth, top + drawnHeight)
            dockDest = if (showDock && sourceLeft > 0) {
                Box(left, top, left + sourceLeft * scale, top + bitmapHeight * scale)
            } else {
                null
            }
        } else {
            contentDest = Box(
                viewport.left.toFloat(),
                viewport.top.toFloat(),
                viewport.right.toFloat(),
                viewport.bottom.toFloat(),
            )
            dockDest = if (showDock && sourceLeft > 0 && viewport.dockOverlayWidth > 0f) {
                Box(
                    viewport.left.toFloat(),
                    viewport.top.toFloat(),
                    viewport.left + viewport.dockOverlayWidth,
                    viewport.bottom.toFloat(),
                )
            } else {
                null
            }
        }
        val dockSource = if (dockDest != null) {
            Box(0f, 0f, sourceLeft.toFloat(), bitmapHeight.toFloat())
        } else {
            null
        }
        return Placement(contentSource, contentDest, dockSource, dockDest)
    }
}
