package io.github.gcbond.openhc.projection

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.AttributeSet
import android.view.Choreographer
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.View
import android.widget.FrameLayout
import io.github.gcbond.openhc.connection.DeviceInfo
import io.github.gcbond.openhc.core.hisight.HiSightInput
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.platform.media.DisplayRefreshRate
import io.github.gcbond.openhc.platform.media.TouchMapper
import io.github.gcbond.openhc.platform.media.VideoDecoder
import io.github.gcbond.openhc.platform.media.VideoViewport
import io.github.gcbond.openhc.platform.media.onMotionEvent
import io.github.gcbond.openhc.settings.AppSettings
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.roundToInt

/**
 * 悬浮窗的投屏视图：页面（去掉左侧 Dock 的内容）始终等比显示，不裁剪、不拉伸；Dock 栏以半透明浮层叠在页面左侧。
 *
 * 解码器出来的整帧先到 [SurfaceTexture]（不是直接显示到 SurfaceView），再由 OpenGL 画两遍：
 * 1. 内容区（视频 x≥Dock 宽度）按 [VideoViewport] 等比画到视图里，匹配悬浮框时正好铺满；比例不对时留黑边，不拉变形。
 * 2. Dock 浮层（视频最左边 Dock 宽度这一条）用同一个缩放比例画在内容左边缘，开混合、带透明度；收起时只是不画。
 *
 * 所以 Dock 展开/收起只重画一帧，不改画布、不重连、不动页面尺寸和位置。触摸按 [VideoViewport.dockOverlay] 分区换算：
 * 落在浮层里的点给 Dock 坐标，其余给内容坐标。
 *
 * 与 [ProjectionView] 的区别：那个用 SurfaceView 直接显示（全屏投屏页用，延迟低、不占 GPU），裁剪靠把 SurfaceView
 * 挪出视图边界；这个要多画一层半透明浮层，只能走 GPU 合成，代价是多一次纹理采样和一次合成。
 */
class DockOverlayProjectionView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    /** 换算好的触摸事件，在主线程上依次回调；没设置时触摸照常跟踪但不发出。 */
    var onInput: ((HiSightInput) -> Unit)? = null

    /** Dock 浮层是否显示（true=展开，false=收起）。只切浮层显隐，页面不变；任意线程（会转主线程）。 */
    @Volatile
    var showDock: Boolean = false
        set(value) {
            if (Looper.myLooper() != Looper.getMainLooper()) {
                post { showDock = value }
                return
            }
            if (field == value) return
            field = value
            Log.i(TAG, "Dock 浮层：${if (value) "展开（半透明叠在页面左侧）" else "收起（页面不变）"}")
            updateTouchViewport()
            snapshotView.invalidate()
            renderer.requestRedraw()
        }

    private val mainHandler = Handler(Looper.getMainLooper())
    // 帧回调放在独立线程：主线程忙（车机上偶尔会卡几百毫秒）时不要拖住送显。
    // 挂到窗口上才启动：窗口加不上的失败路径里视图从未 attach，不会有 onDetached 可以收线程。
    private var frameThread: HandlerThread? = null
    private var frameHandler: Handler? = null
    private val touchMapper = TouchMapper(edgeSlopPx = EDGE_SLOP_DP * resources.displayMetrics.density)
    private val renderer = Renderer()
    private val glView = object : GLSurfaceView(context) {
        override fun surfaceCreated(holder: SurfaceHolder) {
            // 新的 Surface 从这一刻开始才算「活着」；销毁状态由 surfaceDestroyed 置位，避免和
            // GL 线程上晚到的 onSurfaceCreated 交错。
            renderer.beginCreate()
            super.surfaceCreated(holder)
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            // GLSurfaceView 的 Renderer 没有 Surface 销毁回调，只能在这里拦：先把纹理和 Surface 收走，
            // 再交给父类销毁 EGL surface。
            val gone = renderer.beginDestroy()
            super.surfaceDestroyed(holder)
            if (gone != null) onGlSurfaceGone(gone.first, gone.second)
        }
    }.apply {
        setEGLContextClientVersion(2)
        setEGLConfigChooser(8, 8, 8, 8, 16, 0)
        setRenderer(renderer)
        renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
    }

    private var attachedDecoder: VideoDecoder? = null

    /** GL 线程建好的 Surface（由 SurfaceTexture 转出），主线程在 GL 回调里拿到后交给解码器。 */
    private var decoderSurface: Surface? = null

    @Volatile
    private var videoWidth = 0

    @Volatile
    private var videoHeight = 0

    @Volatile
    private var dockCropFraction = 0f

    /** Dock 浮层的不透明度（0 全透明，1 不透明），构造时按设置里的透明度换算（设置改动下次打开悬浮窗生效）。 */
    @Volatile
    private var dockOverlayAlpha = 1f - AppSettings(context).dockOverlayTransparency / 100f

    /** 切回投屏时顶上的占位最后一帧（点透明涂层，不消费触摸），有新画面上屏就撤掉。主线程读写。 */
    private var snapshotBitmap: Bitmap? = null

    /** 快照那一帧的 Dock 裁剪比例：跟位图自己的尺寸算，不随当前视频尺寸变化（重连时视频尺寸会先变 0）。 */
    private var snapshotCropFraction = 0f

    /** 当前快照是否按"填满悬浮框、居中裁剪"显示（画布重连过渡期，旧画布比例和框对不上时用，免得上下黑边）。 */
    @Volatile
    private var snapshotFill = false

    /** 期望的快照显示方式：绑定解码器时定，同一解码器重绑也会更新；取到快照或已有快照时同步到 [snapshotFill]。 */
    @Volatile
    private var snapshotFillRequest = false

    /** 快照是否正显示着，GL 线程据此决定要不要通知主线程撤。 */
    @Volatile
    private var snapshotActive = false

    /**
     * 快照代次：每次显示或撤掉快照加一。GL 线程画完新帧时记下当时那一代，主线程只撤同一代，
     * 避免晚到的通知误撤期间刚换上的新快照。主线程写，GL 线程读。
     */
    @Volatile
    private var snapshotGeneration = 0
    private val snapshotView = SnapshotView(context)

    init {
        setBackgroundColor(Color.BLACK)
        keepScreenOn = true
        addView(glView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(snapshotView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    /** 现在是否已经绑着解码器。 */
    val hasDecoder: Boolean get() = attachedDecoder != null

    /**
     * 把画面交给 [decoder]（null 解绑）。主线程调用，重复传同一个解码器没有影响。
     * [fillSnapshot]：取到占位快照时按"填满视图、居中裁剪"显示（画布重连过渡期旧画布比例和框对不上时用）。
     */
    fun attachDecoder(decoder: VideoDecoder?, fillSnapshot: Boolean = false) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { attachDecoder(decoder, fillSnapshot) }
            return
        }
        if (decoder === attachedDecoder) {
            // 同一个解码器重复绑定：不重取快照，但填满裁剪的要求可能变了（例如刚进入画布重连过渡期），
            // 记下新要求；已经有快照显示时就地换显示方式，不用等下次取帧。
            if (decoder != null) applySnapshotFillRequest(fillSnapshot)
            return
        }
        val old = attachedDecoder
        attachedDecoder = decoder
        snapshotFillRequest = fillSnapshot
        // 换解码器（按新画布重连后接上）就撤掉旧快照：旧画布的快照不留给新解码器，新解码器要是还在
        // 占位输出上就重新取一张，否则等它自己的第一帧上屏。
        if (old != null) clearSnapshot("换了解码器")
        if (decoder == null) {
            clearSnapshot("解绑解码器")
        } else {
            tryShowPlaceholderSnapshot(decoder)
        }
        // 已经给过 Surface 才需要解绑；还没建好 GL 画面时别去动别人的输出。
        if (old != null && decoderSurface != null) old.setSurface(null)
        val surface = decoderSurface
        if (decoder != null && surface != null && surface.isValid) {
            decoder.setDisplayTiming(DisplayRefreshRate.timingOf(display))
            setDecoderSurface(decoder, surface)
        }
    }

    /**
     * 把当前 Surface 再交给一次解码器（Surface 没变也发）。和 [ProjectionView.pushSurface] 一个作用：
     * 别的视图（全屏页）的 Surface 销毁事件可能晚一步才发「Surface 没了」，绑定后补声明几次把输出抢回来。
     * 还没有 Surface 时什么都不做，等 GL 回调里自然接上。
     */
    fun pushSurface() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { pushSurface() }
            return
        }
        val decoder = attachedDecoder ?: return
        val surface = decoderSurface ?: return
        if (!surface.isValid) return
        decoder.setDisplayTiming(DisplayRefreshRate.timingOf(display))
        setDecoderSurface(decoder, surface)
    }

    /** 视频画面尺寸（解码器 onVideoSizeChanged 给的）；0 表示还不知道。任意线程。 */
    fun setVideoSize(width: Int, height: Int) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { setVideoSize(width, height) }
            return
        }
        if (width == videoWidth && height == videoHeight) return
        videoWidth = width
        videoHeight = height
        dockCropFraction = if (width > 0 && height > 0) {
            DockCrop.fraction(width, height, DeviceInfo.screen(context), AppSettings(context).uiScalePercent)
        } else {
            0f
        }
        Log.i(TAG, "setVideoSize ${width}x$height：Dock 裁剪 $dockCropFraction（约 ${(dockCropFraction * width).toInt()}px），浮层 ${if (showDock) "展开" else "收起"}")
        updateTouchViewport()
        snapshotView.invalidate()
        renderer.requestRedraw()
    }

    /** 只清本地的触摸状态，不再发任何事件。主线程调用。 */
    fun resetTouches() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { resetTouches() }
            return
        }
        touchMapper.reset()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateTouchViewport()
        snapshotView.invalidate()
        renderer.requestRedraw()
    }

    // 触摸原样转给手机，本地没有点击动作，无障碍的 performClick 没有意义。
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        deliver(touchMapper.onMotionEvent(event))
        return true
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (frameThread == null) {
            val thread = HandlerThread("OpenHC-DockFrame").apply { start() }
            frameThread = thread
            frameHandler = Handler(thread.looper)
        }
    }

    override fun onDetachedFromWindow() {
        deliver(touchMapper.cancel())
        clearSnapshot("视图移除")
        frameHandler?.removeCallbacksAndMessages(null)
        frameThread?.quitSafely()
        frameHandler = null
        frameThread = null
        super.onDetachedFromWindow()
    }

    private fun updateTouchViewport() {
        val w = width
        val h = height
        val vw = videoWidth
        val vh = videoHeight
        val viewport = if (w > 0 && h > 0 && vw > 0 && vh > 0) {
            VideoViewport(
                w,
                h,
                vw,
                vh,
                cropLeftFraction = dockCropFraction,
                stretch = false,
                dockOverlay = showDock,
            )
        } else {
            null
        }
        deliver(touchMapper.setViewport(viewport))
    }

    private fun deliver(touches: List<HiSightInput.Touch>) {
        val listener = onInput ?: return
        for (touch in touches) listener(touch)
    }

    /**
     * 把视图 Surface 交给解码器。解码器还在占位 Surface 上解码时（切走又切回来），先把占位解出来的
     * 最后一帧取成快照盖在画面上，等新画面真的上屏（[Renderer.onDrawFrame] 收到帧）再撤，免得等重放那段时间黑屏。
     * 已经显示着快照就不重复抓帧（绑定解码器或推倒重来时会多次走到这里）。
     */
    private fun setDecoderSurface(decoder: VideoDecoder, surface: Surface) {
        tryShowPlaceholderSnapshot(decoder)
        decoder.setSurface(surface)
    }

    /** 还没有快照、且解码器正停在占位 Surface 上时，取占位最后一帧盖上；已有快照或取不到时返回 false。 */
    private fun tryShowPlaceholderSnapshot(decoder: VideoDecoder): Boolean {
        if (snapshotActive) return true
        // 走到这里说明视图上没显示快照（snapshotBitmap 已在撤快照时清空），上一次的位图可以复用。
        val snapshot = decoder.takePlaceholderSnapshot(reusePrevious = true) ?: return false
        snapshotFill = snapshotFillRequest
        showSnapshot(snapshot)
        return true
    }

    /** 同一个解码器重新绑定时更新快照显示方式；已经有快照正显示着就立刻按新方式重画。主线程。 */
    private fun applySnapshotFillRequest(fillSnapshot: Boolean) {
        if (snapshotFillRequest == fillSnapshot) return
        snapshotFillRequest = fillSnapshot
        if (!snapshotActive || snapshotBitmap == null) return
        snapshotFill = fillSnapshot
        snapshotView.invalidate()
        Log.i(TAG, "快照显示方式改为${if (fillSnapshot) "填满裁剪" else "等比"}（同一解码器重新绑定）")
    }

    private fun showSnapshot(bitmap: Bitmap) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { showSnapshot(bitmap) }
            return
        }
        snapshotBitmap = bitmap
        snapshotCropFraction = DockCrop.fraction(
            bitmap.width,
            bitmap.height,
            DeviceInfo.screen(context),
            AppSettings(context).uiScalePercent,
        )
        snapshotGeneration++
        snapshotActive = true
        snapshotView.visibility = View.VISIBLE
        snapshotView.invalidate()
        val how = if (snapshotFill) "（画布重连中，填满裁剪显示）" else ""
        Log.i(TAG, "切回前先顶上占位最后一帧快照：${bitmap.width}x${bitmap.height}$how")
    }

    private fun clearSnapshot(reason: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { clearSnapshot(reason) }
            return
        }
        if (!snapshotActive) return
        snapshotActive = false
        snapshotGeneration++
        snapshotFill = false
        snapshotBitmap = null
        snapshotCropFraction = 0f
        snapshotView.visibility = View.GONE
        Log.i(TAG, "撤掉快照（$reason）")
    }

    /** 撤掉 GL 线程画新帧时看到的那一代快照；期间已经换成新快照就不动。主线程。 */
    private fun clearSnapshotIfCurrent(generation: Int, reason: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { clearSnapshotIfCurrent(generation, reason) }
            return
        }
        if (!snapshotActive || snapshotGeneration != generation) return
        clearSnapshot(reason)
    }

    /** GL 线程建好 SurfaceTexture/Surface：转到主线程交给解码器。 */
    private fun onGlSurfaceReady(surface: Surface) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { onGlSurfaceReady(surface) }
            return
        }
        if (!surface.isValid) return
        // 这里不撤快照：绑定解码器时提前挂上的占位最后一帧要一直显示到新画面真的上屏。
        decoderSurface = surface
        val decoder = attachedDecoder ?: return
        decoder.setDisplayTiming(DisplayRefreshRate.timingOf(display))
        setDecoderSurface(decoder, surface)
        Log.i(TAG, "GL 画面就绪，交给解码器")
    }

    /**
     * GL Surface 销毁：先让解码器脱离（它会切到占位 Surface 或释放），再释放原生 Surface 和 SurfaceTexture。
     * 主线程执行，解码器 setSurface(null) 返回后才算安全，避免解码器还往已释放的 Surface 上写。
     */
    private fun onGlSurfaceGone(surface: Surface, surfaceTexture: android.graphics.SurfaceTexture) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { onGlSurfaceGone(surface, surfaceTexture) }
            return
        }
        clearSnapshot("GL Surface 已销毁")
        // 解码器 setSurface(null) 返回时已经不再往这个 Surface 上画，之后再释放。
        if (decoderSurface === surface) {
            decoderSurface = null
            attachedDecoder?.setSurface(null)
        }
        runCatching { surfaceTexture.setOnFrameAvailableListener(null) }
        runCatching { surface.release() }
        runCatching { surfaceTexture.release() }
    }

    /**
     * 切回时的占位快照：按 [SnapshotLayout] 算内容区和 Dock 浮层的位置——正常等比显示，画布重连过渡期按
     * 填满框、居中裁剪显示；Dock 收起时只是不画浮层，展开时按透明度叠在内容区左边缘。只负责显示，不消费触摸。
     */
    private inner class SnapshotView(context: Context) : View(context) {
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        private val src = Rect()
        private val dst = RectF()

        init {
            visibility = View.GONE
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        override fun onDraw(canvas: Canvas) {
            val bitmap = snapshotBitmap ?: return
            // 按快照自己那一帧的尺寸和裁剪算，不用视图当前的视频尺寸：画布重连时它会先变成 0 或换新尺寸。
            val placement = SnapshotLayout.place(
                viewWidth = width,
                viewHeight = height,
                bitmapWidth = bitmap.width,
                bitmapHeight = bitmap.height,
                cropLeftFraction = snapshotCropFraction,
                showDock = showDock && dockOverlayAlpha > 0f,
                fill = snapshotFill,
            ) ?: return
            paint.alpha = 255
            drawBox(canvas, bitmap, placement.contentSource, placement.contentDest)
            val dockSource = placement.dockSource ?: return
            val dockDest = placement.dockDest ?: return
            paint.alpha = (dockOverlayAlpha * 255f).roundToInt().coerceIn(0, 255)
            drawBox(canvas, bitmap, dockSource, dockDest)
        }

        private fun drawBox(canvas: Canvas, bitmap: Bitmap, source: SnapshotLayout.Box, dest: SnapshotLayout.Box) {
            src.set(source.left.toInt(), source.top.toInt(), source.right.toInt(), source.bottom.toInt())
            dst.set(dest.left, dest.top, dest.right, dest.bottom)
            canvas.drawBitmap(bitmap, src, dst, paint)
        }
    }

    private inner class Renderer : GLSurfaceView.Renderer {

        private val lock = Any()
        private var frameAvailable = false
        private var destroyed = false
        private var viewWidth = 0
        private var viewHeight = 0
        private var program = 0
        private var aPosition = -1
        private var aTexCoord = -1
        private var uTexMatrix = -1
        private var uAlpha = -1
        private var textureId = 0
        private var surfaceTexture: android.graphics.SurfaceTexture? = null
        private var glSurface: Surface? = null
        private var hasFrame = false
        private var cachedViewport: VideoViewport? = null
        private val stMatrix = FloatArray(16)
        private val vertices: FloatBuffer = ByteBuffer.allocateDirect(VERTEX_BYTES).order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer()

        fun requestRedraw() {
            glView.requestRender()
        }

        private fun markFrameAvailable() {
            synchronized(lock) { frameAvailable = true }
        }

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            val surface: Surface
            synchronized(lock) {
                // 销毁状态只由主线程的 surfaceCreated / surfaceDestroyed 改；这里为 true 说明
                // 这个 onSurfaceCreated 晚到了（GL 线程刚开始建就被销毁），不要建出没人收的资源。
                if (destroyed) return
                program = buildProgram()
                if (program != 0) {
                    aPosition = GLES20.glGetAttribLocation(program, "aPosition")
                    aTexCoord = GLES20.glGetAttribLocation(program, "aTexCoord")
                    uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix")
                    uAlpha = GLES20.glGetUniformLocation(program, "uAlpha")
                }
                val id = createExternalTexture()
                val texture = android.graphics.SurfaceTexture(id).apply {
                    setOnFrameAvailableListener({ markFrameAvailable(); glView.requestRender() }, frameHandler ?: mainHandler)
                }
                surface = Surface(texture)
                textureId = id
                surfaceTexture = texture
                glSurface = surface
                hasFrame = false
                frameAvailable = false
                cachedViewport = null
            }
            onGlSurfaceReady(surface)
        }

        /** 主线程在新的 Surface 创建时调用：重新允许 GL 线程建纹理（见 [beginDestroy]）。 */
        fun beginCreate() {
            synchronized(lock) { destroyed = false }
        }

        /**
         * 主线程在 GL Surface 销毁前调用：和绘制互斥地收走当前纹理/Surface，之后 [onDrawFrame] 不再碰它们。
         * 返回 null 说明还没有建过。
         */
        fun beginDestroy(): Pair<Surface, android.graphics.SurfaceTexture>? = synchronized(lock) {
            destroyed = true
            val texture = surfaceTexture
            val surface = glSurface
            surfaceTexture = null
            glSurface = null
            hasFrame = false
            if (texture != null) runCatching { texture.setOnFrameAvailableListener(null) }
            if (texture != null && surface != null) surface to texture else null
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            viewWidth = width
            viewHeight = height
            GLES20.glViewport(0, 0, width, height)
        }

        override fun onDrawFrame(gl: GL10?) {
            if (viewWidth <= 0 || viewHeight <= 0) return
            synchronized(lock) {
                if (destroyed) return
                val texture = surfaceTexture ?: return
                GLES20.glViewport(0, 0, viewWidth, viewHeight)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                val fresh = frameAvailable.also { frameAvailable = false }
                var drawnGeneration = -1
                if (fresh) {
                    try {
                        texture.updateTexImage()
                        texture.getTransformMatrix(stMatrix)
                        hasFrame = true
                        // 记下消费这一帧时快照是哪一代；此刻还不撤，等真正画到屏幕上再撤。
                        if (snapshotActive) drawnGeneration = snapshotGeneration
                    } catch (e: RuntimeException) {
                        Log.w(TAG, "更新视频纹理失败：${e.message}")
                    }
                }
                if (!hasFrame || program == 0) return
                val vw = videoWidth
                val vh = videoHeight
                if (vw <= 0 || vh <= 0) return
                val crop = dockCropFraction
                val viewport = cachedViewport?.takeIf {
                    it.viewWidth == viewWidth && it.viewHeight == viewHeight &&
                        it.videoWidth == vw && it.videoHeight == vh && it.cropLeftFraction == crop
                } ?: VideoViewport(
                    viewWidth,
                    viewHeight,
                    vw,
                    vh,
                    cropLeftFraction = crop,
                    stretch = false,
                    dockOverlay = true,
                ).also { cachedViewport = it }
                GLES20.glUseProgram(program)
                GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, stMatrix, 0)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
                val dockFraction = viewport.sourceLeft.toFloat() / vw
                // 页面：裁掉左侧 Dock 的内容，等比放进视图（不拉伸）。
                GLES20.glDisable(GLES20.GL_BLEND)
                drawQuad(
                    viewport.left.toFloat(),
                    viewport.top.toFloat(),
                    viewport.width.toFloat(),
                    viewport.height.toFloat(),
                    dockFraction,
                    1f,
                    1f,
                )
                // 浮层：左侧 Dock 那一截，用同一个缩放比例叠在页面左边缘，半透明（透明度读设置）。
                val overlayAlpha = dockOverlayAlpha
                if (showDock && overlayAlpha > 0f && viewport.sourceLeft > 0 && viewport.dockOverlayWidth > 0f) {
                    GLES20.glEnable(GLES20.GL_BLEND)
                    GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
                    drawQuad(
                        viewport.left.toFloat(),
                        viewport.top.toFloat(),
                        viewport.dockOverlayWidth,
                        viewport.height.toFloat(),
                        0f,
                        dockFraction,
                        overlayAlpha,
                    )
                    GLES20.glDisable(GLES20.GL_BLEND)
                }
                // 新帧真的画到屏幕上了才撤快照：上面因为着色器没建好、视频尺寸还是 0 提前返回时保留快照，免得又黑屏。
                if (drawnGeneration >= 0) {
                    val generation = drawnGeneration
                    // GLSurfaceView 在 onDrawFrame 返回之后才调 eglSwapBuffers：立刻撤可能比新帧先消失而闪一帧，
                    // 排到主线程下一帧再撤。
                    mainHandler.post {
                        Choreographer.getInstance().postFrameCallback(object : Choreographer.FrameCallback {
                            override fun doFrame(frameTimeNanos: Long) {
                                clearSnapshotIfCurrent(generation, "新画面已上屏")
                            }
                        })
                    }
                }
            }
        }

        private fun drawQuad(
            left: Float,
            top: Float,
            width: Float,
            height: Float,
            u0: Float,
            u1: Float,
            alpha: Float,
        ) {
            val w = viewWidth.toFloat()
            val h = viewHeight.toFloat()
            val xL = left / w * 2f - 1f
            val xR = (left + width) / w * 2f - 1f
            val yT = 1f - top / h * 2f
            val yB = 1f - (top + height) / h * 2f
            vertices.clear()
            vertices.put(xL).put(yB).put(u0).put(0f)
            vertices.put(xR).put(yB).put(u1).put(0f)
            vertices.put(xL).put(yT).put(u0).put(1f)
            vertices.put(xR).put(yT).put(u1).put(1f)
            vertices.position(0)
            GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, VERTEX_STRIDE_BYTES, vertices)
            vertices.position(2)
            GLES20.glVertexAttribPointer(aTexCoord, 2, GLES20.GL_FLOAT, false, VERTEX_STRIDE_BYTES, vertices)
            GLES20.glEnableVertexAttribArray(aPosition)
            GLES20.glEnableVertexAttribArray(aTexCoord)
            GLES20.glUniform1f(uAlpha, alpha)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(aPosition)
            GLES20.glDisableVertexAttribArray(aTexCoord)
        }

        private fun buildProgram(): Int {
            val vs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
            val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
            if (vs == 0 || fs == 0) {
                if (vs != 0) GLES20.glDeleteShader(vs)
                if (fs != 0) GLES20.glDeleteShader(fs)
                return 0
            }
            val program = GLES20.glCreateProgram()
            GLES20.glAttachShader(program, vs)
            GLES20.glAttachShader(program, fs)
            GLES20.glLinkProgram(program)
            val status = IntArray(1)
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
            if (status[0] == 0) {
                Log.w(TAG, "链接着色器失败：${GLES20.glGetProgramInfoLog(program)}")
                GLES20.glDeleteProgram(program)
                return 0
            }
            return program
        }

        private fun compileShader(type: Int, source: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            val status = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
            if (status[0] == 0) {
                Log.w(TAG, "编译着色器失败（type=$type）：${GLES20.glGetShaderInfoLog(shader)}")
                GLES20.glDeleteShader(shader)
                return 0
            }
            return shader
        }

        private fun createExternalTexture(): Int {
            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            val id = ids[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            return id
        }
    }

    private companion object {
        const val TAG = "OpenHC-Projection"

        /** 按下点在画面外、离画面边缘不超过这个距离时仍然接受（钳到边缘），方便从边缘滑入的手势。 */
        const val EDGE_SLOP_DP = 24f

        const val VERTEX_STRIDE_BYTES = 4 * 4
        const val VERTEX_BYTES = 4 * VERTEX_STRIDE_BYTES

        const val VERTEX_SHADER = """
            uniform mat4 uTexMatrix;
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
        """

        const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES sTexture;
            uniform float uAlpha;
            varying vec2 vTexCoord;
            void main() {
                vec4 color = texture2D(sTexture, vTexCoord);
                gl_FragColor = vec4(color.rgb, color.a * uAlpha);
            }
        """
    }
}
