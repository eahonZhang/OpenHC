package io.github.gcbond.openhc.floating

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.connection.ConnectionUiState
import io.github.gcbond.openhc.connection.DeviceInfo
import io.github.gcbond.openhc.connection.Phase
import io.github.gcbond.openhc.connection.ScreenSpec
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.projection.ProjectionView
import io.github.gcbond.openhc.wireless.WirelessPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * 悬浮投屏：把投屏画面放进一个系统悬浮窗（TYPE_APPLICATION_OVERLAY），悬浮在车机桌面或其他应用之上，
 * 触摸直接回控手机。需要「显示在其他应用上层」（SYSTEM_ALERT_WINDOW）权限，入口在投屏页右上角。
 *
 * 为什么用 Service 而不是 Activity：
 * - 连接本身跑在 ConnectionService / WirelessService 的前台服务里，进程在投屏期间不会被杀；
 *   悬浮窗只是多加一个窗口，不需要自己进前台（进了前台反而会在状态栏多挂一个通知）。
 * - 窗口挂在 Service 的 Context 上不依赖任何 Activity，MainActivity 退到后台、被桌面盖住都不影响。
 *
 * 画面来源和投屏页同一套调度（进程内唯一的 ConnectionController / WirelessController）：
 * 解码器是同一个 VideoDecoder，SurfaceView 的 Surface 谁后挂谁拿到输出（见 ProjectionView.replaceSurfaceListener），
 * 所以打开悬浮窗时窗口自动接管画面，关掉后投屏页重新挂上即可恢复，不需要重连。
 *
 * 窗口尺寸按手机画面的宽高比算（画布 = 车机整屏比例，见 DisplayPlan），铺满窗口就没有内部黑边；
 * 视频尺寸变化（如清晰度协商）时窗口高度跟着调。拖动、换大小都在顶部那条小控制条上。
 *
 * 已知限制：窗口不取焦点（FLAG_NOT_FOCUSABLE），音量键等按键事件留给车机系统，不回控手机——
 * 悬浮时方向盘/媒体键的转发只在 MainActivity 在前台时有效。
 */
class FloatingProjectionService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var windowManager: WindowManager? = null
    private var root: FrameLayout? = null
    private var projectionView: ProjectionView? = null
    private var waitingText: TextView? = null
    private var params: WindowManager.LayoutParams? = null
    private var windowAdded = false
    private var sizeRatioIndex = DEFAULT_SIZE_INDEX

    /** 缓存的屏幕参数：拖动、换大小、贴边都要用，旋转时刷新。 */
    private var screen: ScreenSpec? = null

    /** 当前悬浮的是哪种连接。无线的优先，和首页投屏页的选择一致（见 MainActivity.AppRoot）。 */
    private enum class Source { WIRED, WIRELESS }

    private var source: Source? = null
    private var wiredState = ConnectionUiState()
    private var wirelessState: io.github.gcbond.openhc.wireless.WirelessUiState? = null
    private var wiredDecoder: io.github.gcbond.openhc.platform.media.VideoDecoder? = null
    private var wirelessDecoder: io.github.gcbond.openhc.platform.media.VideoDecoder? = null
    private var wiredTouchResets = 0
    private var wirelessTouchResets = 0

    /** 已经处理过的 touchResets 计数：换一次连接清空，新连接的第一次也照常对齐。 */
    private var appliedReset: Int? = null

    /** 当前视频尺寸（声明给手机的画布）：换窗口大小时按它保持宽高比。 */
    private var currentVideo: Pair<Int, Int>? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var reassert: Runnable? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        runningFlow.value = true
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        screen = DeviceInfo.screen(this)
        setupWindow()
        observe()
    }

    override fun onDestroy() {
        scope.cancel()
        reassert?.let { mainHandler.removeCallbacks(it) }
        reassert = null
        projectionView?.attachDecoder(null)
        if (windowAdded) {
            try {
                windowManager?.removeView(root)
            } catch (e: RuntimeException) {
                Log.w(TAG, "移除悬浮窗失败：${e.message}")
            }
        }
        windowAdded = false
        root = null
        projectionView = null
        waitingText = null
        source = null
        runningFlow.value = false
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // 旋转、DPI 变化：刷新缓存的屏幕参数，把窗口拉回屏幕内。
        screen = DeviceInfo.screen(this)
        params?.let { clamp(it); applyLayout() }
    }

    // ---- 观察：连接状态、解码器、触摸复位 ----

    private fun observe() {
        val app = application as OpenHcApp
        scope.launch { app.connection.state.collect { wiredState = it; refresh() } }
        scope.launch { app.connection.decoder.collect { wiredDecoder = it; refresh() } }
        scope.launch { app.connection.touchResets.collect { wiredTouchResets = it; applyTouchResets() } }
        // 无线调度在这里第一次被摸到就会建出来（MainActivity 平时也这么用），建它的代价就是几个对象，放心直接读。
        val wireless = app.wireless
        scope.launch { wireless.state.collect { wirelessState = it; refresh() } }
        scope.launch { wireless.decoder.collect { wirelessDecoder = it; refresh() } }
        scope.launch { wireless.touchResets.collect { wirelessTouchResets = it; applyTouchResets() } }
    }

    /** 状态变了重算：谁在投屏就显示谁的画面；都不投了就自动收掉。主线程调用。 */
    private fun refresh() {
        if (root == null) return
        val wireless = wirelessState
        val newSource: Source
        val ui: ConnectionUiState
        val decoder: io.github.gcbond.openhc.platform.media.VideoDecoder?
        if (wireless != null && wireless.phase == WirelessPhase.PROJECTING) {
            newSource = Source.WIRELESS
            ui = wireless.projection
            decoder = wirelessDecoder
        } else if (wiredState.phase == Phase.PROJECTING) {
            newSource = Source.WIRED
            ui = wiredState
            decoder = wiredDecoder
        } else {
            // 没有连接在投屏（投完了、断了、被停了）：悬浮窗没有存在的意义，自动收掉。
            stopSelf()
            return
        }
        if (newSource != source) {
            source = newSource
            appliedReset = null
        }
        bindDecoder(decoder)
        updateVideoSize(ui.videoWidth, ui.videoHeight)
        waitingText?.visibility = if (ui.firstFrame) View.GONE else View.VISIBLE
    }

    /**
     * 把 [decoder] 绑到悬浮窗的 [ProjectionView] 上，再把当前 Surface 重新声明一遍所有权。
     *
     * 为什么要多发一次：投屏页和这里共用同一个解码器，投屏页的视图离开组合、Surface 被销毁时都会给解码器发
     * 「Surface 没了」（见 ProjectionView.replaceSurfaceListener / surfaceDestroyed）。打开悬浮窗时投屏页刚好
     * 换成占位页，两边的事件时序在主线程上交错，谁后发谁顶掉前面的。绑定后再发一次 pushSurface，
     * 只要悬浮窗自己的 Surface 还在，解码器的输出一定落回这里；延迟 600ms 再补一次，兜住慢车机上
     * 投屏页销毁事件晚到的情况。没有 Surface 时发 null 无妨，surfaceCreated 之后会自然接上。
     */
    private fun bindDecoder(decoder: io.github.gcbond.openhc.platform.media.VideoDecoder?) {
        val view = projectionView ?: return
        view.attachDecoder(decoder)
        view.pushSurface()
        reassert?.let { mainHandler.removeCallbacks(it) }
        val run = Runnable { projectionView?.pushSurface() }
        reassert = run
        mainHandler.postDelayed(run, REASSERT_DELAY_MS)
    }

    private fun applyTouchResets() {
        val value = when (source) {
            Source.WIRED -> wiredTouchResets
            Source.WIRELESS -> wirelessTouchResets
            null -> return
        }
        if (appliedReset == value) return
        appliedReset = value
        projectionView?.resetTouches()
    }

    // ---- 窗口：尺寸、拖动、换大小 ----

    private fun setupWindow() {
        val screen = this.screen ?: DeviceInfo.screen(this)
        val width = (screen.width * SIZE_RATIOS[sizeRatioIndex]).toInt()
        val type = overlayType()
        params = WindowManager.LayoutParams(
            width,
            width * 9 / 16, // 视频尺寸没来之前的占位（16:9），来了以后按真实宽高比调。
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(MARGIN_DP)
            y = dp(MARGIN_DP)
        }
        root = buildContent()
        try {
            windowManager?.addView(root, params)
            windowAdded = true
        } catch (e: RuntimeException) {
            // 权限被系统在运行时撤掉、车机 ROM 拦截等。报日志并退出，投屏页还在，画面不受影响。
            Log.e(TAG, "加不上悬浮窗", e)
            stopSelf()
        }
    }

    private fun buildContent(): FrameLayout {
        val barHeight = dp(BAR_HEIGHT_DP)

        // 顶部控制条：拖动移动窗口；右边「换大小」和「关闭」两个按钮自己消费点击，不影响拖动。
        val bar = FrameLayout(this).apply { setBackgroundColor(0xDD101418.toInt()) }
        val label = TextView(this).apply {
            text = getString(R.string.floating_overlay_label)
            setTextColor(0xFFF0F3F7.toInt())
            textSize = 12f
        }
        bar.addView(
            label,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.START or Gravity.CENTER_VERTICAL,
            ).apply { marginStart = dp(12) },
        )
        val sizeButton = TextView(this).apply {
            text = "▭"
            setTextColor(0xFFF0F3F7.toInt())
            textSize = 14f
            gravity = Gravity.CENTER
            contentDescription = getString(R.string.floating_size_toggle)
        }
        sizeButton.setOnClickListener { cycleSize() }
        bar.addView(
            sizeButton,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.END,
            ).apply { marginEnd = dp(44) },
        )
        val closeButton = TextView(this).apply {
            text = "✕"
            setTextColor(0xFFF0F3F7.toInt())
            textSize = 14f
            gravity = Gravity.CENTER
            contentDescription = getString(R.string.floating_stop)
        }
        closeButton.setOnClickListener { stopSelf() }
        bar.addView(
            closeButton,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.END,
            ).apply { marginEnd = dp(4) },
        )
        bar.setOnTouchListener(dragListener())

        val projection = ProjectionView(this).apply {
            // 悬浮窗没有 Activity 的 Window，藏系统栏那套用不上；触摸照常工作。
            immersive = false
        }
        projectionView = projection

        val waiting = TextView(this).apply {
            text = getString(R.string.floating_waiting)
            setTextColor(Color.WHITE)
            textSize = 14f
            setBackgroundColor(0x99000000.toInt())
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        waitingText = waiting

        val view = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.BLACK)
                cornerRadius = dp(14).toFloat()
            }
            clipToOutline = true
        }
        view.addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, barHeight))
        view.addView(
            projection,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                .apply { topMargin = barHeight },
        )
        view.addView(waiting, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        return view
    }

    private fun dragListener() = object : View.OnTouchListener {
        private var downRawX = 0f
        private var downRawY = 0f
        private var startX = 0
        private var startY = 0

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            val p = params ?: return false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = p.x
                    startY = p.y
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    p.x = startX + (event.rawX - downRawX).toInt()
                    p.y = startY + (event.rawY - downRawY).toInt()
                    clamp(p)
                    applyLayout()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> return true
            }
            return false
        }
    }

    /** 「▭」按钮：三档大小循环。宽变了按当前视频比例重算高，位置拉回屏幕内。 */
    private fun cycleSize() {
        val p = params ?: return
        sizeRatioIndex = (sizeRatioIndex + 1) % SIZE_RATIOS.size
        val screen = this.screen ?: DeviceInfo.screen(this)
        p.width = (screen.width * SIZE_RATIOS[sizeRatioIndex]).toInt()
        val video = currentVideo
        p.height = if (video != null && video.first > 0) {
            (p.width * video.second.toDouble() / video.first).toInt().coerceAtLeast(1)
        } else {
            p.width * 9 / 16
        }
        clamp(p)
        applyLayout()
    }

    /** 视频尺寸变化：视图内部同步一份（触摸换算用），窗口高度也按宽高比跟着调，避免窗口里出黑边。 */
    private fun updateVideoSize(width: Int, height: Int) {
        projectionView?.setVideoSize(width, height)
        if (width <= 0 || height <= 0) return
        currentVideo = width to height
        val p = params ?: return
        val newHeight = (p.width * height.toDouble() / width).toInt().coerceAtLeast(1)
        if (newHeight != p.height) {
            p.height = newHeight
            clamp(p)
            applyLayout()
        }
    }

    /** 把窗口位置钳回屏幕内，免得拖到看不见的地方找不回来。 */
    private fun clamp(p: WindowManager.LayoutParams) {
        val screen = this.screen ?: DeviceInfo.screen(this)
        p.x = p.x.coerceIn(0, (screen.width - p.width).coerceAtLeast(0))
        p.y = p.y.coerceIn(0, (screen.height - p.height).coerceAtLeast(0))
    }

    private fun applyLayout() {
        val root = this.root ?: return
        val p = this.params ?: return
        try {
            windowManager?.updateViewLayout(root, p)
        } catch (e: RuntimeException) {
            Log.w(TAG, "更新悬浮窗失败：${e.message}")
        }
    }

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    companion object {
        private const val TAG = "OpenHC-Floating"

        /** 三档宽度（相对车机屏宽）：小、中（默认）、大。 */
        private val SIZE_RATIOS = floatArrayOf(0.50f, 0.62f, 0.75f)
        private const val DEFAULT_SIZE_INDEX = 1
        private const val MARGIN_DP = 16
        private const val BAR_HEIGHT_DP = 32

        /** 绑定解码器后重新声明 Surface 所有权兜底的延迟：盖过投屏页销毁事件的迟到时序（见 [bindDecoder]）。 */
        private const val REASSERT_DELAY_MS = 600L

        private val runningFlow = MutableStateFlow(false)

        /** 悬浮窗开着没有：界面用它决定显示占位页还是投屏页。 */
        val running: StateFlow<Boolean> get() = runningFlow

        /**
         * 悬浮投屏入口：有权限直接起服务；没权限提示并引导到系统设置页。返回有没有真的开始。
         * 界面线程调用。
         */
        fun startOrGuide(context: Context): Boolean {
            if (runningFlow.value) return true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) {
                Toast.makeText(context, R.string.floating_no_permission, Toast.LENGTH_LONG).show()
                try {
                    context.startActivity(
                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                } catch (e: RuntimeException) {
                    Log.w(TAG, "打不开悬浮窗设置页：${e.message}")
                }
                return false
            }
            return try {
                // 界面在前台时起普通服务没有被限制；投屏期间 ConnectionService/WirelessService 已把进程保活，
                // 悬浮窗服务自己不进前台、不挂通知。
                context.startService(Intent(context, FloatingProjectionService::class.java))
                true
            } catch (e: RuntimeException) {
                Log.e(TAG, "起不了悬浮投屏", e)
                false
            }
        }

        /** 收回悬浮画面：停掉服务，投屏页自动重新拿到画面。 */
        fun stop(context: Context) {
            context.stopService(Intent(context, FloatingProjectionService::class.java))
        }
    }
}
