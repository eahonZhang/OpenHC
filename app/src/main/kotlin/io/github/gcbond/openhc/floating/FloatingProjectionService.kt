package io.github.gcbond.openhc.floating

import android.Manifest
import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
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
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.github.gcbond.openhc.AppIntents
import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.connection.ConnectionUiState
import io.github.gcbond.openhc.connection.DeviceInfo
import io.github.gcbond.openhc.connection.Phase
import io.github.gcbond.openhc.connection.ScreenSpec
import io.github.gcbond.openhc.core.hisight.HiSightInput
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.projection.ProjectionView
import io.github.gcbond.openhc.wireless.WirelessPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * 悬浮投屏：把投屏画面放进一个系统悬浮窗（TYPE_APPLICATION_OVERLAY），悬浮在车机桌面或其他应用之上，
 * 触摸直接回控手机。需要「显示在其他应用上层」（SYSTEM_ALERT_WINDOW）权限，入口在投屏页右上角 / 首页连接卡。
 *
 * 为什么是前台服务：悬浮窗的意义就是盖在别的应用上，这时 OpenHC 自己已经退到后台；普通后台服务在安卓 8+
 * 回到后台后很快会被系统收掉，窗口就跟着没了。所以和 ConnectionService 一样进前台（connectedDevice 类型），
 * 通知里显示「正在悬浮投屏」。连接期间本来就有连接的前台服务在，进程不会被杀。
 *
 * 窗口挂在 Service 的 Context 上，不依赖任何 Activity，MainActivity 退到后台、被桌面盖住都不影响。
 *
 * 画面来源和投屏页同一套调度（进程内唯一的 ConnectionController / WirelessController）：
 * 解码器是同一个 VideoDecoder，SurfaceView 的 Surface 谁后挂谁拿到输出（见 ProjectionView.replaceSurfaceListener），
 * 所以打开悬浮窗时窗口自动接管画面，关掉后投屏页重新挂上即可恢复，不需要重连。
 *
 * 窗口尺寸按手机画面的宽高比算（画布 = 车机整屏比例，见 DisplayPlan），画面区铺满窗口、没有内部黑边；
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
    private var inForeground = false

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

    /** 已经绑在悬浮窗视图上的解码器：只有换了才重新 attach / 重声明 Surface。 */
    private var boundDecoder: io.github.gcbond.openhc.platform.media.VideoDecoder? = null

    /** 已经处理过的 touchResets 计数：换一次连接清空，新连接的第一次也照常对齐。 */
    private var appliedReset: Int? = null

    /** 当前视频尺寸（声明给手机的画布）：换窗口大小时按它保持宽高比。 */
    private var currentVideo: Pair<Int, Int>? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val reasserts = ArrayList<Runnable>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        runningFlow.value = true
        createChannel()
        // 用 startForegroundService 起的服务必须先尽快进前台，后面加窗口失败也来得及收尾。
        if (!enterForeground()) {
            stopSelf()
            return
        }
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        screen = DeviceInfo.screen(this)
        setupWindow()
        if (windowAdded) {
            observe()
        } else {
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 已经在跑了：重复点入口不重复建窗口。
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        Log.i(TAG, "悬浮投屏结束：${if (windowAdded) "有窗口" else "没有窗口"}，当前来源 $source")
        scope.cancel()
        for (r in reasserts) mainHandler.removeCallbacks(r)
        reasserts.clear()
        projectionView?.attachDecoder(null)
        projectionView = null
        if (windowAdded) {
            try {
                windowManager?.removeView(root)
            } catch (e: RuntimeException) {
                Log.w(TAG, "移除悬浮窗失败：${e.message}")
            }
        }
        windowAdded = false
        root = null
        waitingText = null
        boundDecoder = null
        source = null
        if (inForeground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            inForeground = false
        }
        runningFlow.value = false
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // 旋转、DPI 变化：刷新缓存的屏幕参数，把窗口拉回屏幕内。
        screen = DeviceInfo.screen(this)
        params?.let { clamp(it); applyLayout() }
    }

    // ---- 前台服务与通知 ----

    private fun enterForeground(): Boolean = try {
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), foregroundType())
        inForeground = true
        true
    } catch (e: RuntimeException) {
        // 安卓 12 起后台启动被拒（ForegroundServiceStartNotAllowedException）、安卓 14 起前置条件不满足（SecurityException）。
        Log.e(TAG, "进不了前台", e)
        false
    }

    private fun createChannel() {
        val channel = NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName(getString(R.string.floating_notification_channel))
            .setShowBadge(false)
            .build()
        NotificationManagerCompat.from(this).createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.floating_notification_title))
            .setContentText(getString(R.string.floating_notification_text))
            .setContentIntent(AppIntents.openApp(this))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()

    private fun foregroundType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0

    // ---- 观察：连接状态、解码器、触摸复位 ----

    private fun observe() {
        val app = application as OpenHcApp
        // 无线调度在这里第一次被摸到就会建出来（MainActivity 平时也这么用），建它的代价就是几个对象，放心直接读。
        val wireless = app.wireless
        // 先把当前状态读出来，不要等收流的第一条：
        // 收集是按顺序启动的，有线状态（IDLE）先到、无线状态还没到的时候 refresh() 会以为「没有连接在投屏」，
        // 直接 stopSelf()，悬浮窗一闪就没了。所以先同步填好两边的当前值再统一 refresh 一次。
        wiredState = app.connection.state.value
        wiredDecoder = app.connection.decoder.value
        wiredTouchResets = app.connection.touchResets.value
        wirelessState = wireless.state.value
        wirelessDecoder = wireless.decoder.value
        wirelessTouchResets = wireless.touchResets.value
        Log.i(TAG, "开始观察：有线 ${wiredState.phase}，无线 ${wirelessState?.phase}，解码器 有线=${wiredDecoder != null} 无线=${wirelessDecoder != null}")
        refresh()
        scope.launch { app.connection.state.collect { wiredState = it; refresh() } }
        scope.launch { app.connection.decoder.collect { wiredDecoder = it; refresh() } }
        scope.launch { app.connection.touchResets.collect { wiredTouchResets = it; applyTouchResets() } }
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
            if (source != null) Log.i(TAG, "没有连接在投屏了（有线 ${wiredState.phase}，无线 $wireless），收起悬浮窗")
            stopSelf()
            return
        }
        if (newSource != source) {
            Log.i(TAG, "画面来源：$source -> $newSource，视频 ${ui.videoWidth}x${ui.videoHeight}，首帧=${ui.firstFrame}")
            source = newSource
            appliedReset = null
            applyTouchResets()
        }
        if (decoder !== boundDecoder || projectionView?.hasDecoder != true) {
            bindDecoder(decoder)
        }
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
     * 投屏页销毁事件晚到的情况。没有 Surface 时 pushSurface 什么都不做，等 surfaceCreated 自然接上。
     */
    private fun bindDecoder(decoder: io.github.gcbond.openhc.platform.media.VideoDecoder?) {
        val view = projectionView ?: return
        boundDecoder = decoder
        view.attachDecoder(decoder)
        view.pushSurface()
        // 投屏页的视图离开组合时可能晚一步才发「Surface 没了」：隔一小会儿再声明几次，确保回到悬浮窗这边。
        for (r in reasserts) mainHandler.removeCallbacks(r)
        reasserts.clear()
        for (delay in REASSERT_DELAYS_MS) {
            val run = Runnable { projectionView?.pushSurface() }
            reasserts += run
            mainHandler.postDelayed(run, delay)
        }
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

    private fun barHeightPx(): Int = dp(BAR_HEIGHT_DP)

    private fun setupWindow() {
        val screen = this.screen ?: DeviceInfo.screen(this)
        val width = (screen.width * SIZE_RATIOS[sizeRatioIndex]).toInt()
        val type = overlayType()
        params = WindowManager.LayoutParams(
            width,
            width * 9 / 16 + barHeightPx(), // 视频尺寸没来之前的占位（16:9），来了以后按真实宽高比调。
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
            Log.i(TAG, "悬浮窗已添加：${params?.width}x${params?.height}，屏幕 ${screen.width}x${screen.height}")
        } catch (e: RuntimeException) {
            // 权限被系统在运行时撤掉、车机 ROM 拦截等。报日志并退出，投屏页还在，画面不受影响。
            Log.e(TAG, "加不上悬浮窗", e)
            windowAdded = false
            Toast.makeText(this, R.string.floating_add_failed, Toast.LENGTH_LONG).show()
        }
    }

    private fun buildContent(): FrameLayout {
        val barHeight = barHeightPx()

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
            onInput = { input -> deliverInput(input) }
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
        // 画面在控制条下面铺满剩余区域（窗口高度 = 视频高度 + 控制条高度，画面区比例和视频一致，没有黑边）。
        view.addView(
            projection,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                .apply { topMargin = barHeight },
        )
        view.addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, barHeight))
        view.addView(
            waiting,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER),
        )
        return view
    }

    /** 悬浮窗里的触摸交给当前来源的调度，换算成回控事件发给手机。没有来源时丢弃。 */
    private fun deliverInput(input: HiSightInput) {
        val app = application as OpenHcApp
        when (source) {
            Source.WIRELESS -> app.wireless.sendInput(input)
            Source.WIRED -> app.connection.sendInput(input)
            null -> Unit
        }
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
            (p.width * video.second.toDouble() / video.first).toInt().coerceAtLeast(1) + barHeightPx()
        } else {
            p.width * 9 / 16 + barHeightPx()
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
        val newHeight = (p.width * height.toDouble() / width).toInt().coerceAtLeast(1) + barHeightPx()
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
        private const val CHANNEL_ID = "floating"
        private const val NOTIFICATION_ID = 3

        /** 三档宽度（相对车机屏宽）：小、中（默认）、大。 */
        private val SIZE_RATIOS = floatArrayOf(0.50f, 0.62f, 0.75f)
        private const val DEFAULT_SIZE_INDEX = 1
        private const val MARGIN_DP = 16
        private const val BAR_HEIGHT_DP = 32

        /** 绑定解码器后重新声明 Surface 所有权兜底的延迟：盖过投屏页销毁事件的迟到时序（见 [bindDecoder]）。 */
        private val REASSERT_DELAYS_MS = longArrayOf(120L, 650L)

        private val runningFlow = MutableStateFlow(false)

        /** 悬浮窗开着没有：界面用它决定显示占位页还是投屏页。 */
        val running: StateFlow<Boolean> get() = runningFlow

        /**
         * 悬浮投屏入口：有权限就直接起服务；没权限提示并引导到系统设置页。返回有没有真的开始。
         * 界面线程调用。
         */
        fun startOrGuide(context: Context): Boolean {
            if (runningFlow.value) {
                Log.i(TAG, "悬浮投屏已经在跑了，忽略重复点击")
                return true
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) {
                Log.i(TAG, "没有悬浮窗权限，引导去系统设置")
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
                Log.i(TAG, "启动悬浮投屏服务")
                // 前台服务：悬浮窗要长期盖在别的应用上，普通后台服务回后台后会被系统收掉。
                // 这里从界面按钮发起，应用在前台，不受安卓 12+ 后台启动前台服务的限制。
                ContextCompat.startForegroundService(context, Intent(context, FloatingProjectionService::class.java))
                true
            } catch (e: RuntimeException) {
                Log.e(TAG, "起不了悬浮投屏", e)
                Toast.makeText(context, R.string.floating_start_failed, Toast.LENGTH_LONG).show()
                false
            }
        }

        /** 收回悬浮画面：停掉服务，投屏页自动重新拿到画面。 */
        fun stop(context: Context) {
            Log.i(TAG, "请求收回悬浮画面")
            context.stopService(Intent(context, FloatingProjectionService::class.java))
        }
    }
}
