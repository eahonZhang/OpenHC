package io.github.gcbond.openhc.floating

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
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
import io.github.gcbond.openhc.platform.media.VideoDecoder
import io.github.gcbond.openhc.projection.ProjectionView
import io.github.gcbond.openhc.wireless.WirelessPhase
import io.github.gcbond.openhc.wireless.WirelessUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * 悬浮投屏：把投屏画面放进一个**没有任何边框、标题条或按钮**的系统悬浮窗（TYPE_APPLICATION_OVERLAY），
 * 触摸直接回控手机。需要「显示在其他应用上层」（SYSTEM_ALERT_WINDOW）权限。
 *
 * 位置和大小：
 * - 外部命令（迪粉桌面/魔改高德的 `com.autonavi.plus.showmap` 广播）带了 x/y/w/h 时，窗口就摆在那个矩形里——
 *   把迪粉桌面「悬浮【高德地图】包名」设成 `io.github.gcbond.openhc`，桌面就会把留好的固定位置发过来，
 *   和悬浮版高德一样自动停靠，并记住这个矩形；`closemap` 时收起。
 * - 没收到过矩形时（应用内按钮直接开）默认贴右侧停靠（屏宽 62%，按画面比例算高，垂直居中）。
 *
 * 为什么是前台服务：悬浮窗要长期盖在桌面/别的应用上，此时 OpenHC 已经退到后台，普通后台服务在安卓 8+
 * 很快会被系统收掉。和 ConnectionService 一样进前台（connectedDevice 类型），通知栏挂一条「正在悬浮投屏」，
 * 通知里的「收回画面」可以直接收起（悬浮窗本身没有按钮，收起还能走通知、应用内占位页「收回画面」、
 * 断连自动收起，或外部 closemap 广播）。
 *
 * 画面来源和投屏页同一套调度（进程内唯一的 ConnectionController / WirelessController）：
 * 解码器是同一个 VideoDecoder，SurfaceView 的 Surface 谁后挂谁拿到输出，所以打开悬浮窗时窗口自动接管画面，
 * 关掉后投屏页重新挂上即可恢复，不需要重连。
 *
 * 已知限制：窗口不取焦点（FLAG_NOT_FOCUSABLE），音量键等按键事件留给车机系统，不回控手机。
 */
class FloatingProjectionService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var windowManager: WindowManager? = null
    private var root: FrameLayout? = null
    private var projectionView: ProjectionView? = null
    private var waitingText: TextView? = null
    private var params: WindowManager.LayoutParams? = null
    private var windowAdded = false
    private var inForeground = false

    /** 缓存的屏幕参数：算位置、贴边、旋转时刷新。 */
    private var screen: ScreenSpec? = null

    /** 外部指定的固定矩形（迪粉桌面/高德协议传来的，或上次记住的）。null 时用右侧默认停靠。 */
    private var fixedRect: Rect? = null

    /** 当前悬浮的是哪种连接。无线的优先，和首页投屏页的选择一致（见 MainActivity.AppRoot）。 */
    private enum class Source { WIRED, WIRELESS }

    private var source: Source? = null
    private var wiredState = ConnectionUiState()
    private var wirelessState: WirelessUiState? = null
    private var wiredDecoder: VideoDecoder? = null
    private var wirelessDecoder: VideoDecoder? = null
    private var wiredTouchResets = 0
    private var wirelessTouchResets = 0

    /** 已经绑在悬浮窗视图上的解码器：只有换了才重新 attach / 重声明 Surface。 */
    private var boundDecoder: VideoDecoder? = null

    /** 已经处理过的 touchResets 计数：换一次连接清空，新连接的第一次也照常对齐。 */
    private var appliedReset: Int? = null

    /** 当前视频尺寸：默认停靠时按它算窗口高度。 */
    private var currentVideo: Pair<Int, Int>? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val reasserts = ArrayList<Runnable>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        current = this
        runningFlow.value = true
        createChannel()
        // 用 startForegroundService 起的服务必须先尽快进前台，后面加窗口失败也来得及收尾。
        if (!enterForeground()) {
            stopSelf()
            return
        }
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        screen = DeviceInfo.screen(this)
        val pending = pendingRect
        pendingRect = null
        // 旧版本或异常广播可能留下整屏矩形（会变成全屏盖住桌面），丢掉它，按默认停靠或等外部重新发。
        val saved = if (pending == null) loadSavedRect(this) else null
        fixedRect = (pending ?: saved)?.let { sanitizeRect(Rect(it)) }
        setupWindow()
        if (windowAdded) {
            // 外部 showmap 带来的矩形，等窗口真的加上并夹进屏幕后才记为固定位置（加不上就不污染下次）。
            if (pending != null) fixedRect?.let { saveRect(this, it) }
            observe()
        } else {
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        // 已经在跑了：外部命令带来的新位置在 requestShow 里实时改；重复启动不重复建窗口。
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        Log.i(TAG, "悬浮投屏结束：${if (windowAdded) "有窗口" else "没有窗口"}，当前来源 $source")
        if (current === this) current = null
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

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 旋转、DPI 变化：刷新缓存的屏幕参数，把窗口拉回屏幕内。
        screen = DeviceInfo.screen(this)
        fixedRect = fixedRect?.let { clampRect(it) }
        params?.let { applyRect(it) }
    }

    // ---- 外部命令（迪粉桌面 / 高德悬浮协议） ----

    /** 收到 showmap：有窗口就当场挪过去，没窗口就起服务。 */
    private fun showFromCommand(rect: Rect?) {
        if (rect != null) {
            val sanitized = sanitizeRect(Rect(rect))
            if (sanitized != null) {
                fixedRect = sanitized
                saveRect(this, sanitized)
            } else {
                Log.w(TAG, "外部矩形 ${rect.left},${rect.top} ${rect.width()}x${rect.height()} 接近整屏，忽略，按默认停靠")
            }
        }
        val p = params ?: return
        val target = fixedRect ?: dockRect(currentVideo)
        Log.i(TAG, "外部命令定位悬浮窗：${target.left},${target.top} ${target.width()}x${target.height()}")
        applyRect(p)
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

    private fun stopPendingIntent(): PendingIntent {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        return PendingIntent.getService(
            this,
            1,
            Intent(this, FloatingProjectionService::class.java).setAction(ACTION_STOP),
            flags,
        )
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.floating_notification_title))
            .setContentText(getString(R.string.floating_notification_text))
            .setContentIntent(AppIntents.openApp(this))
            .addAction(0, getString(R.string.floating_notification_stop), stopPendingIntent())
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
        val wireless = app.wireless
        // 先把当前状态同步读出来再统一 refresh：收集协程按顺序启动时，有线第一条（IDLE）先到而无线还没到，
        // 曾把「没有任何连接在投屏」误判成没人投屏、刚建好的窗口马上被 stopSelf（一闪就消失）。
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
        val decoder: VideoDecoder?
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
     * 投屏页和这里共用同一个解码器，投屏页的 Surface 销毁事件可能晚一步才发「Surface 没了」，
     * 绑定后再补声明几次，确保输出落在悬浮窗这边（见 ProjectionView.pushSurface）。
     */
    private fun bindDecoder(decoder: VideoDecoder?) {
        val view = projectionView ?: return
        boundDecoder = decoder
        view.attachDecoder(decoder)
        view.pushSurface()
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

    // ---- 窗口：无边框无按钮，直接画画面 ----

    private fun setupWindow() {
        val screen = this.screen ?: DeviceInfo.screen(this)
        val rect = fixedRect ?: dockRect(currentVideo)
        params = WindowManager.LayoutParams(
            rect.width(),
            rect.height(),
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = rect.left
            y = rect.top
        }
        root = buildContent()
        try {
            windowManager?.addView(root, params)
            windowAdded = true
            Log.i(TAG, "悬浮窗已添加：${rect.left},${rect.top} ${rect.width()}x${rect.height()}，屏幕 ${screen.width}x${screen.height}，固定矩形=${fixedRect != null}")
        } catch (e: RuntimeException) {
            // 权限被系统在运行时撤掉、车机 ROM 拦截等。报日志并退出，投屏页还在，画面不受影响。
            Log.e(TAG, "加不上悬浮窗", e)
            windowAdded = false
            Toast.makeText(this, R.string.floating_add_failed, Toast.LENGTH_LONG).show()
        }
    }

    /** 悬浮窗内容只有画面（和首帧前的等待提示）：没有边框、圆角、标题条、按钮。 */
    private fun buildContent(): FrameLayout {
        val projection = ProjectionView(this).apply {
            // 悬浮窗没有 Activity 的 Window，藏系统栏那套用不上；触摸照常工作。
            // 不按视频比例留黑边，直接铺满迪粉桌面留出的固定矩形（宽高比未必和手机画面一致）。
            // 也不启用 hideDock：悬浮窗本身没有展开按钮，且负坐标的 SurfaceView 依赖窗口边界裁剪，不在这里冒险。
            immersive = false
            fillVideo = true
            onInput = { input -> deliverInput(input) }
        }
        projectionView = projection

        val waiting = TextView(this).apply {
            text = getString(R.string.floating_waiting)
            setTextColor(Color.WHITE)
            textSize = 14f
            setBackgroundColor(0x66000000.toInt())
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        waitingText = waiting

        return FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(projection, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(
                waiting,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER,
                ),
            )
        }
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

    /** 视频尺寸变化：视图内部同步一份（触摸换算用）；没有外部固定矩形时按比例重算默认停靠窗口高度。 */
    private fun updateVideoSize(width: Int, height: Int) {
        projectionView?.setVideoSize(width, height)
        if (width <= 0 || height <= 0) return
        currentVideo = width to height
        if (fixedRect != null) return
        val p = params ?: return
        applyRect(p)
    }

    /** 默认停靠：贴右侧，宽 = 屏宽 62%，高按画面比例（不知道视频时按 16:9），垂直居中。 */
    private fun dockRect(video: Pair<Int, Int>?): Rect {
        val screen = this.screen ?: DeviceInfo.screen(this)
        val width = (screen.width * DOCK_WIDTH_RATIO).toInt().coerceAtLeast(1)
        val height = if (video != null && video.first > 0 && video.second > 0) {
            (width.toDouble() * video.second / video.first).toInt().coerceAtLeast(1)
        } else {
            width * 9 / 16
        }.coerceAtMost(screen.height)
        val margin = dp(MARGIN_DP)
        val left = (screen.width - width - margin).coerceAtLeast(0)
        val top = ((screen.height - height) / 2).coerceAtLeast(0)
        return Rect(left, top, left + width, top + height)
    }

    /** 外部矩形是否几乎占满整屏（多半是占位/错误值，不是桌面留的悬浮区域）。 */
    private fun coversScreen(rect: Rect): Boolean {
        val screen = this.screen ?: DeviceInfo.screen(this)
        return rect.width() >= (screen.width * FULL_SCREEN_RATIO).toInt() &&
            rect.height() >= (screen.height * FULL_SCREEN_RATIO).toInt()
    }

    /** 外部矩形先排除接近整屏的值，再钳进屏幕；接近整屏返回 null（改用默认停靠）。 */
    private fun sanitizeRect(rect: Rect): Rect? {
        if (coversScreen(rect)) return null
        return clampRect(rect)
    }

    /** 把外部矩形钳进屏幕。 */
    private fun clampRect(rect: Rect): Rect {
        val screen = this.screen ?: DeviceInfo.screen(this)
        val width = rect.width().coerceIn(1, screen.width)
        val height = rect.height().coerceIn(1, screen.height)
        val left = rect.left.coerceIn(0, (screen.width - width).coerceAtLeast(0))
        val top = rect.top.coerceIn(0, (screen.height - height).coerceAtLeast(0))
        return Rect(left, top, left + width, top + height)
    }

    /** 按当前 fixedRect / 默认停靠重算并应用窗口参数；和当前参数一样就不重复 updateViewLayout。 */
    private fun applyRect(p: WindowManager.LayoutParams) {
        val target = fixedRect ?: dockRect(currentVideo)
        if (p.x == target.left && p.y == target.top &&
            p.width == target.width() && p.height == target.height()
        ) {
            return
        }
        p.x = target.left
        p.y = target.top
        p.width = target.width()
        p.height = target.height()
        Log.i(TAG, "应用窗口矩形：${target.left},${target.top} ${target.width()}x${target.height()}")
        applyLayout()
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
        private const val ACTION_STOP = "io.github.gcbond.openhc.action.STOP_FLOAT_SERVICE"

        /** 默认停靠宽度（相对车机屏宽）。 */
        private const val DOCK_WIDTH_RATIO = 0.62f
        private const val MARGIN_DP = 12

        /** 外部矩形宽高都达到屏幕这个比例就当成整屏占位值丢掉。 */
        private const val FULL_SCREEN_RATIO = 0.95f

        /** 绑定解码器后重新声明 Surface 所有权兜底的延迟：盖过投屏页销毁事件的迟到时序（见 [bindDecoder]）。 */
        private val REASSERT_DELAYS_MS = longArrayOf(120L, 650L)

        private const val PREFS = "openhc_floating"
        private const val KEY_X = "x"
        private const val KEY_Y = "y"
        private const val KEY_W = "w"
        private const val KEY_H = "h"

        private val runningFlow = MutableStateFlow(false)

        /** 悬浮窗开着没有：界面用它决定显示占位页还是投屏页。 */
        val running: StateFlow<Boolean> get() = runningFlow

        @Volatile
        private var current: FloatingProjectionService? = null

        /** 服务还没起时先记下要用的外部矩形，服务 onCreate 时消费。 */
        @Volatile
        private var pendingRect: Rect? = null

        /**
         * 悬浮投屏入口（应用内按钮）：有权限就直接起服务；没权限提示并引导到系统设置页。返回有没有真的开始。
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
            // 应用内入口按默认右侧停靠启动：清掉上次外部（迪粉桌面）留下的固定矩形；
            // 回到桌面后迪粉桌面再发 showmap 时会重新定位并记住。
            clearSavedRect(context)
            pendingRect = null
            return try {
                Log.i(TAG, "启动悬浮投屏服务")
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

        /** 外部 showmap：解析矩形并让悬浮窗按它停靠（服务没跑就起服务）。 */
        fun onShowCommand(context: Context, intent: Intent) {
            val extras = intent.extras
            val detail = extras?.keySet()?.joinToString(", ") { key ->
                val value = extras.get(key)
                "$key=${value?.javaClass?.simpleName}:$value"
            } ?: "无 extras"
            val rect = parseBounds(intent)
            Log.i(TAG, "收到 showmap 参数[$detail] → 矩形 ${rect?.let { "${it.left},${it.top} ${it.width()}x${it.height()}" } ?: "无"}")
            requestShow(context.applicationContext, rect)
        }

        private fun requestShow(context: Context, rect: Rect?) {
            val service = current
            if (service != null) {
                service.showFromCommand(rect)
                return
            }
            val app = context.applicationContext as? OpenHcApp ?: return
            // 迪粉桌面可能在没投屏时也发 showmap：没连接在投屏就别保存位置、别硬起前台服务
            // （安卓 12+ 后台启动会被拒，短暂挂一条通知又立刻 stopSelf 也没意义）。
            if (!hasProjecting(app)) {
                Log.i(TAG, "收到 showmap 但当前没有连接在投屏，忽略")
                return
            }
            pendingRect = rect ?: loadSavedRect(app)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(app)) {
                Log.w(TAG, "收到 showmap 但没有悬浮窗权限，忽略")
                return
            }
            try {
                ContextCompat.startForegroundService(app, Intent(app, FloatingProjectionService::class.java))
            } catch (e: RuntimeException) {
                // 安卓 12+ 后台启动前台服务受限；连接期间已有 ConnectionService/WirelessService 在前台，通常允许。
                Log.e(TAG, "收到 showmap 但起不了悬浮服务", e)
            }
        }

        /** 有线或无线有一路正在投屏。无线控制器还没建时不可能在无线投屏，不去触发它的懒初始化。 */
        private fun hasProjecting(app: OpenHcApp): Boolean =
            app.connection.state.value.phase == Phase.PROJECTING ||
                app.wirelessIfCreated?.state?.value?.phase == WirelessPhase.PROJECTING

        /** 外部 closemap：收起悬浮窗。 */
        fun onCloseCommand(context: Context) {
            Log.i(TAG, "收到 closemap")
            if (runningFlow.value) stop(context)
        }

        /**
         * 从 showmap 广播里读矩形：支持 x/y/w/h、left/top/width/height、x/y/right/bottom、left/top/right/bottom 几种写法。
         * 多套别名同时存在且值不同时取面积最小的一套：有的发送方会把整屏占位值塞进其中一组，真实固定区在另一组。
         */
        private fun parseBounds(intent: Intent): Rect? {
            fun extra(key: String): Int? {
                val raw = intent.extras?.get(key) ?: return null
                return when (raw) {
                    is Int -> raw
                    is Long -> raw.toInt()
                    is Float -> raw.toInt()
                    is Double -> raw.toInt()
                    is String -> raw.toIntOrNull()
                    else -> null
                }
            }
            fun rect(left: Int?, top: Int?, width: Int?, height: Int?): Rect? =
                if (left != null && top != null && width != null && height != null && width > 0 && height > 0) {
                    Rect(left, top, left + width, top + height)
                } else {
                    null
                }
            val x = extra("x")
            val y = extra("y")
            val left = extra("left")
            val top = extra("top")
            val right = extra("right")
            val bottom = extra("bottom")
            val candidates = listOfNotNull(
                rect(x, y, extra("w"), extra("h")),
                rect(left, top, extra("width"), extra("height")),
                if (x != null && y != null && right != null && bottom != null) rect(x, y, right - x, bottom - y) else null,
                if (left != null && top != null && right != null && bottom != null) rect(left, top, right - left, bottom - top) else null,
            )
            return candidates.minByOrNull { it.width().toLong() * it.height().toLong() }
        }

        private fun saveRect(context: Context, rect: Rect) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt(KEY_X, rect.left)
                .putInt(KEY_Y, rect.top)
                .putInt(KEY_W, rect.width())
                .putInt(KEY_H, rect.height())
                .apply()
        }

        private fun clearSavedRect(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove(KEY_X).remove(KEY_Y).remove(KEY_W).remove(KEY_H)
                .apply()
        }

        private fun loadSavedRect(context: Context): Rect? {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val w = p.getInt(KEY_W, 0)
            val h = p.getInt(KEY_H, 0)
            if (w <= 0 || h <= 0) return null
            val x = p.getInt(KEY_X, 0)
            val y = p.getInt(KEY_Y, 0)
            return Rect(x, y, x + w, y + h)
        }
    }
}
