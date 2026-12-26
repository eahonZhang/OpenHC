package io.github.gcbond.openhc

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import io.github.gcbond.openhc.connection.CarHome
import io.github.gcbond.openhc.connection.DeviceInfo
import io.github.gcbond.openhc.floating.FloatingProjectionService
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.settings.PendingSetting
import io.github.gcbond.openhc.settings.ReconnectReminder
import io.github.gcbond.openhc.settings.WirelessPreferences
import io.github.gcbond.openhc.startup.BootStart
import io.github.gcbond.openhc.startup.BootStartPolicy
import io.github.gcbond.openhc.ui.FloatingProjectionScreen
import io.github.gcbond.openhc.ui.HomeScreen
import io.github.gcbond.openhc.ui.OpenHcTheme
import io.github.gcbond.openhc.ui.Palette
import io.github.gcbond.openhc.ui.ProjectionScreen
import io.github.gcbond.openhc.ui.ReconnectReminderDialog
import io.github.gcbond.openhc.ui.SettingsScreen
import io.github.gcbond.openhc.ui.WirelessActions
import io.github.gcbond.openhc.ui.pendingSettingsSnapshot
import io.github.gcbond.openhc.wireless.PhoneLabel
import io.github.gcbond.openhc.wireless.WirelessController
import io.github.gcbond.openhc.wireless.WirelessPhase
import io.github.gcbond.openhc.wireless.WirelessStartFlow

/**
 * 唯一的界面：首页、设置、全屏投屏页。无线连接本身在 [WirelessController] 和前台服务里，界面关掉不影响。
 *
 * 开机自动打开：设置打开后，开机广播接收器打开本界面（见 [BootStart]），界面回到前台时按设置自动连接；
 * 「开机静默连接」开着时开机不打开本界面，在后台等待，手机连上时用 SHOW_PROJECTION 把本界面带到前台，
 * 这时不开始任何连接，投屏页、连接码由下面按连接状态自己切过去。
 *
 * 首页只有一张「连接手机」卡片（[HomeScreen]）：点「开始连接」走无线扫码，开始前的运行时权限由
 * [WirelessStartFlow] 申请。界面回到前台时自动连接无线（[WirelessController.onAppForeground]）。
 */
class MainActivity : ComponentActivity() {

    private lateinit var settings: AppSettings

    private val wireless: WirelessController get() = (application as OpenHcApp).wireless

    /** 无线连接开始前申请权限；结果回调要在 onCreate 之前注册，所以在构造时创建。 */
    private val wirelessStart = WirelessStartFlow(this) { wireless }

    override fun onResume() {
        super.onResume()
        CarHome.attach(this)
        // 外置 USB 蓝牙：应用回到前台时如果开着但还没起来，自动初始化（首次会弹 USB 权限框）。
        // 参考安卓4：车主不用每次进设置页点「初始化」。
        if (AppSettings(this).externalBluetooth && !io.github.gcbond.openhc.usb.UsbBluetooth.isReady() &&
            !io.github.gcbond.openhc.usb.UsbBluetooth.busy
        ) {
            io.github.gcbond.openhc.usb.UsbBluetooth.enable(this)
        }
        // 记下底部导航栏的实际高度（不管此刻显不显示），「全屏显示」关时按它让出画面、算声明尺寸。
        window.decorView.post {
            val insets = androidx.core.view.ViewCompat.getRootWindowInsets(window.decorView) ?: return@post
            val bar = insets.getInsetsIgnoringVisibility(androidx.core.view.WindowInsetsCompat.Type.navigationBars()).bottom
            if (bar > 0) io.github.gcbond.openhc.connection.DisplayArea.measuredNavigationBarHeight = bar
        }
    }

    override fun onPause() {
        CarHome.detach(this)
        super.onPause()
    }

    /**
     * 界面没处理的方向盘、媒体键交给 [io.github.gcbond.openhc.input.MediaKeys]：有能发键的连接时转给手机并吃掉，
     * 系统就不再把它派给别的媒体应用；没有连接时照常交给系统。
     */
    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean {
        if (handleVolumeKey(event)) return true
        return io.github.gcbond.openhc.input.MediaKeys.onWindowKey(event) || super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: android.view.KeyEvent): Boolean {
        // 音量键按下时已经调过（见 handleVolumeKey），抬起也吃掉，免得系统再调一次。
        if (io.github.gcbond.openhc.platform.media.CallVolumeKeys.isVolumeKey(keyCode) &&
            io.github.gcbond.openhc.platform.media.CallVolumeGate.active()
        ) {
            return true
        }
        return io.github.gcbond.openhc.input.MediaKeys.onWindowKey(event) || super.onKeyUp(keyCode, event)
    }

    /**
     * 通话声音在响时，车机音量键改成调通话音量。
     *
     * 为什么要在界面里接住：通话那一路的音轨在 `STREAM_VOICE_CALL` 上，而我们没走通话模式，车机的音量键
     * 只调 `STREAM_MUSIC`，通话中按音量键完全没反应（rk3399 实测）。车机音量键是物理按键，只会派给前台窗口，
     * 所以只能在前台窗口这一层拦。
     *
     * 只在按下（且不是自动重复）时调一次，抬起直接吃掉；不接住时返回 false，交还系统照常调媒体音量。
     */
    private fun handleVolumeKey(event: android.view.KeyEvent): Boolean {
        if (!io.github.gcbond.openhc.platform.media.CallVolumeKeys.isVolumeKey(event.keyCode)) return false
        if (event.action != android.view.KeyEvent.ACTION_DOWN || event.repeatCount > 0) return false
        val adjust = io.github.gcbond.openhc.platform.media.CallVolumeKeys.adjust(
            inCall = io.github.gcbond.openhc.platform.media.CallVolumeGate.active(),
            keyCode = event.keyCode,
        ) ?: return false
        val manager = getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager
            ?: return false
        return try {
            manager.adjustStreamVolume(
                android.media.AudioManager.STREAM_VOICE_CALL,
                adjust,
                android.media.AudioManager.FLAG_SHOW_UI,
            )
            Log.i(TAG, "通话中按音量键：调到通话音量 ${if (adjust > 0) "加" else "减"}，现在 " +
                "${manager.getStreamVolume(android.media.AudioManager.STREAM_VOICE_CALL)}/" +
                "${manager.getStreamMaxVolume(android.media.AudioManager.STREAM_VOICE_CALL)}")
            true
        } catch (e: RuntimeException) {
            Log.w(TAG, "通话中按音量键没调成（${e.javaClass.simpleName}：${e.message}），交还系统")
            false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = AppSettings(this)
        Palette.dark = settings.darkTheme
        val identity = IdentityLoader.load(this)
        setContent {
            OpenHcTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = Palette.Background) {
                    AppRoot(settings, identity, wireless, wirelessStart)
                }
            }
        }
        if (savedInstanceState == null) handleLaunch(intent)
    }

    override fun onStart() {
        super.onStart()
        wireless.onAppForeground()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunch(intent)
    }

    private fun handleLaunch(intent: Intent?) {
        when {
            BootStart.isBootLaunch(intent) ->
                Log.i(TAG, "开机自动打开：界面已打开，回到前台时按设置自动连接无线")
            intent?.action == BootStartPolicy.ACTION_SHOW_PROJECTION ->
                Log.i(TAG, "开机静默连接：手机连上了，界面带到前台")
        }
    }

    private companion object {
        const val TAG = "OpenHC-App"
    }
}

private enum class Screen { HOME, SETTINGS, PROJECTION }

@Composable
private fun AppRoot(
    settings: AppSettings,
    identity: IdentityLoader.Result,
    wireless: WirelessController,
    wirelessStart: WirelessStartFlow,
) {
    val wState by wireless.state.collectAsState()
    val wDecoder by wireless.decoder.collectAsState()
    val wTouchResets by wireless.touchResets.collectAsState()
    val wirelessProjecting = wState.phase == WirelessPhase.PROJECTING
    // 悬浮投屏开着没有（FloatingProjectionService 的进程级状态）：开着时投屏页换成占位页。
    val floatingActive by FloatingProjectionService.running.collectAsState()
    var screen by rememberSaveable { mutableStateOf(Screen.HOME) }
    // 已经自动切到投屏页的那次连接：用户按返回回到首页后，同一次连接不再强拉回去。
    var autoShownWireless by remember { mutableIntStateOf(0) }
    val context = LocalContext.current
    // 恢复默认全屏画布只在「显示应用内全屏投屏页 + 界面真的在前台 + 悬浮窗已收起 + 正在投屏」时触发：
    // 悬浮窗收起（running 从 true → false）、回到前台、换到投屏页、视频尺寸/连接阶段变化都会重新判断。
    // 不依赖投屏页是否刚好重建，也不在停在桌面（Activity 只 STARTED 未 RESUMED）时提前重连打断手机画面。
    val lifecycleOwner = LocalLifecycleOwner.current
    val lifecycleState = remember(lifecycleOwner) { mutableStateOf(lifecycleOwner.lifecycle.currentState) }
    DisposableEffect(lifecycleOwner) {
        val lifecycle = lifecycleOwner.lifecycle
        val observer = LifecycleEventObserver { _, _ -> lifecycleState.value = lifecycle.currentState }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(
        screen,
        floatingActive,
        lifecycleState.value,
        wState.phase,
        wState.projection.videoWidth,
        wState.projection.videoHeight,
    ) {
        if (screen == Screen.PROJECTION && !floatingActive &&
            lifecycleState.value.isAtLeast(Lifecycle.State.RESUMED) &&
            wState.phase == WirelessPhase.PROJECTING
        ) {
            FloatingProjectionService.ensureFullScreenCanvas(context)
        }
    }
    // 进设置页时「下次连接才生效」各项的值；回首页时对比，正在进行的连接用不上的改动弹框提醒。
    var settingsOnEntry by remember { mutableStateOf<Map<PendingSetting, String>?>(null) }
    var reconnectReminder by remember { mutableStateOf<List<PendingSetting>>(emptyList()) }
    var reminderWhileProjecting by remember { mutableStateOf(false) }
    val openSettings = {
        settingsOnEntry = pendingSettingsSnapshot(context, settings)
        screen = Screen.SETTINGS
    }
    // 首页「快速回连」：和设置页「车机主动连接」走同一套（[WirelessController.reconnectPhone]），
    // 区别只是不用车主手选——直接拨上次连成功的那台手机。还没连成功过任何手机时不拨，只提示先扫码连一次。
    val quickConnect = {
        val last = WirelessPreferences(context).lastPhone
        if (last == null) {
            Toast.makeText(context, R.string.home_quick_connect_none, Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(context, context.getString(R.string.home_quick_connect_toast, PhoneLabel.of(context, last)), Toast.LENGTH_LONG).show()
            // 走 WirelessStartFlow：它先补权限（缺权限时申请完再拨），直接调 controller 会绕过这一步。
            wirelessStart.reconnect(last, "首页快速回连")
        }
    }

    LaunchedEffect(wState.phase, wState.attempt) {
        when {
            wirelessProjecting && autoShownWireless != wState.attempt -> {
                autoShownWireless = wState.attempt
                screen = Screen.PROJECTION
            }
            // 投屏结束回首页（首页写着结束原因）。
            screen == Screen.PROJECTION && !wirelessProjecting -> screen = Screen.HOME
        }
    }
    // 设置可能改了：空闲时照回到前台一样看要不要自动连接；正在进行的连接（含还在等手机的）不重开，改动要重新连接才生效，提醒一下。
    val closeSettings = {
        val before = settingsOnEntry
        settingsOnEntry = null
        if (before != null) {
            reconnectReminder = ReconnectReminder.changed(
                before,
                pendingSettingsSnapshot(context, settings),
                wirelessActive = ReconnectReminder.wirelessUsesOldSettings(wState.phase),
            )
            reminderWhileProjecting = wirelessProjecting
        }
        wireless.onSettingsClosed()
        screen = Screen.HOME
    }
    // 返回键：设置页、投屏页都回首页；投屏时连接保持，可以再回到投屏画面。
    BackHandler(enabled = screen != Screen.HOME) {
        if (screen == Screen.SETTINGS) closeSettings() else screen = Screen.HOME
    }

    when (screen) {
        Screen.HOME -> HomeScreen(
            wireless = wState,
            identity = identity,
            wirelessActions = WirelessActions(
                onStart = wirelessStart::start,
                onStop = wireless::stop,
                onShowProjection = {
                    if (wirelessProjecting) screen = Screen.PROJECTION
                },
                onOpenSettings = openSettings,
                onOpenAppSettings = wirelessStart::openAppSettings,
                onOpenWriteSettings = wirelessStart::openWriteSettings,
                onEnableBluetooth = wirelessStart::requestEnableBluetooth,
                onResetTrustStore = wireless::resetTrustStoreAndStart,
                onQuickConnect = quickConnect,
            ),
            onOpenSettings = openSettings,
        )
        Screen.SETTINGS -> {
            val screenSpec = remember { io.github.gcbond.openhc.connection.DisplayArea.screenFor(context, settings.fullScreen) }
            val systemBluetooth = remember { DeviceInfo.systemBluetoothAddress(context) }
            SettingsScreen(
                settings,
                screenSpec,
                systemBluetooth,
                // 「自动读取」按钮：用户手动触发，把所有来源的候选值都列出来让车主挑（首次打开时车机可能还没初始化好）。
                onReadCandidates = { DeviceInfo.bluetoothAddressCandidates(context) },
                // 「让车机连这台手机」：先回首页（连接码、进度都在首页显示），再让车机主动拨这台手机。
                onReconnectPhone = { address ->
                    screen = Screen.HOME
                    // 走 WirelessStartFlow：它先补运行时权限，缺权限时申请完再拨。
                    wirelessStart.reconnect(address, "设置页手动选手机")
                },
                onBack = closeSettings,
            )
        }
        Screen.PROJECTION -> if (floatingActive) {
            // 悬浮投屏中：应用内不显示第二份画面（同一个解码器的输出谁后挂谁拿到），只放占位页和收回按钮。
            FloatingProjectionScreen(onStop = { FloatingProjectionService.stop(context) })
        } else {
            ProjectionScreen(wState.projection, wDecoder, wTouchResets, onInput = wireless::sendInput)
        }
    }
    if (reconnectReminder.isNotEmpty() && screen == Screen.HOME) {
        ReconnectReminderDialog(reconnectReminder, reminderWhileProjecting) { reconnectReminder = emptyList() }
    }
}
