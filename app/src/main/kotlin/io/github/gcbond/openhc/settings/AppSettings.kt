package io.github.gcbond.openhc.settings

import android.content.Context
import androidx.core.content.edit
import io.github.gcbond.openhc.connection.DisplayPlan

/** 悬浮窗左侧 Dock 浮层透明度的取值范围（百分比，0 不透明，越大越透）。 */
internal object DockOverlayOpacity {
    /** 最透明只到 80%：再高左边栏就几乎看不见轮廓了，触摸区还在但不好找。 */
    const val MAX_PERCENT = 80
    const val STEP_PERCENT = 5
    const val DEFAULT_PERCENT = 25
}

/**
 * 应用设置（SharedPreferences）。连接相关的几项在下一次连接开始时读。任意线程可读写。
 */
class AppSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private val appContext = context.applicationContext

    /** 外置 USB 蓝牙开关：与设置页的「蓝牙适配器」共用 [WirelessPreferences.usbBluetooth]。 */
    var externalBluetooth: Boolean
        get() = WirelessPreferences(appContext).usbBluetooth
        set(value) {
            WirelessPreferences(appContext).usbBluetooth = value
        }

    /** 外置 dongle 的蓝牙名称（二维码/广播里用）。 */
    var usbBluetoothName: String
        get() = prefs.getString(KEY_USB_BT_NAME, "OpenHC") ?: "OpenHC"
        set(value) = prefs.edit { putString(KEY_USB_BT_NAME, value) }

    /** 外置 dongle 是否可被发现/可连接。 */
    var usbBluetoothDiscoverable: Boolean
        get() = prefs.getBoolean(KEY_USB_BT_DISCOVERABLE, true)
        set(value) = prefs.edit { putBoolean(KEY_USB_BT_DISCOVERABLE, value) }

    /** 声明给手机的帧率；0 表示按屏幕刷新率。 */
    var fps: Int
        get() = prefs.getInt(KEY_FPS, 0).coerceAtLeast(0)
        set(value) = prefs.edit { putInt(KEY_FPS, value.coerceAtLeast(0)) }

    /** 「界面大小」：声明给手机的 DPI 按这个百分比缩小，只认设置页列出的档位，别的值按默认。下次连接生效。 */
    var uiScalePercent: Int
        get() = prefs.getInt(KEY_UI_SCALE, DisplayPlan.DEFAULT_UI_SCALE).takeIf { it in DisplayPlan.UI_SCALE_CHOICES }
            ?: DisplayPlan.DEFAULT_UI_SCALE
        set(value) = prefs.edit { putInt(KEY_UI_SCALE, value) }

    /** 用户手填的车机蓝牙地址（原样保存，用的时候再校验）；没填为 null。 */
    var manualBluetoothAddress: String?
        get() = prefs.getString(KEY_MANUAL_BT, null)?.takeIf { it.isNotBlank() }
        set(value) = prefs.edit {
            if (value.isNullOrBlank()) remove(KEY_MANUAL_BT) else putString(KEY_MANUAL_BT, value.trim())
        }

    /**
     * 「全屏显示」：开（默认）时投屏藏起状态栏和底部导航栏、铺满整屏；关时保留底部导航栏，画面让出它的位置，
     * 声明给手机的尺寸也随之变小。下次连接生效。
     */
    var fullScreen: Boolean
        get() = prefs.getBoolean(KEY_FULL_SCREEN, true)
        set(value) = prefs.edit { putBoolean(KEY_FULL_SCREEN, value) }

    /**
     * 投屏时是否隐藏 HiCar 左侧 Dock 栏（投屏页/悬浮窗左侧按钮切换）。
     * 全屏投屏页：裁掉画面最左边那一截并拉伸剩下的画面；
     * 悬浮窗：页面始终是裁掉 Dock 后的内容、不裁剪不拉伸，Dock 只作为半透明浮层显隐。
     * 只影响显示，不改手机画面和解码分辨率；默认关（显示 Dock）。
     */
    var hideDock: Boolean
        get() = prefs.getBoolean(KEY_HIDE_DOCK, false)
        set(value) = prefs.edit { putBoolean(KEY_HIDE_DOCK, value) }

    /**
     * 悬浮窗左侧 Dock 浮层的透明度（百分比）：0 不透明，越大越能透出下面的页面。
     * 只影响悬浮窗里的 Dock 浮层（全屏投屏页不变），下次打开悬浮窗时读取；默认 25（不透明 75%）。
     */
    var dockOverlayTransparency: Int
        get() = prefs.getInt(KEY_DOCK_OVERLAY_TRANSPARENCY, DockOverlayOpacity.DEFAULT_PERCENT)
            .coerceIn(0, DockOverlayOpacity.MAX_PERCENT)
        set(value) = prefs.edit {
            putInt(KEY_DOCK_OVERLAY_TRANSPARENCY, value.coerceIn(0, DockOverlayOpacity.MAX_PERCENT))
        }

    /** 界面用深色（默认）还是浅色：页面顶上的太阳 / 月亮切换。 */
    var darkTheme: Boolean
        get() = prefs.getBoolean(KEY_DARK_THEME, true)
        set(value) = prefs.edit { putBoolean(KEY_DARK_THEME, value) }

    /** 安卓 13 起的通知权限问过一次了（拒绝了也不再追问）。 */
    var notificationPermissionAsked: Boolean
        get() = prefs.getBoolean(KEY_NOTIFICATION_ASKED, false)
        set(value) = prefs.edit { putBoolean(KEY_NOTIFICATION_ASKED, value) }

    private companion object {
        const val FILE = "openhc-settings"
        const val KEY_FPS = "fps"
        const val KEY_UI_SCALE = "ui_scale_percent"
        const val KEY_MANUAL_BT = "manual_bluetooth_address"
        const val KEY_NOTIFICATION_ASKED = "notification_permission_asked"
        const val KEY_FULL_SCREEN = "full_screen"
        const val KEY_DARK_THEME = "dark_theme"
        const val KEY_HIDE_DOCK = "hide_dock"
        const val KEY_DOCK_OVERLAY_TRANSPARENCY = "dock_overlay_transparency"
        const val KEY_USB_BT_NAME = "usb_bluetooth_name"
        const val KEY_USB_BT_DISCOVERABLE = "usb_bluetooth_discoverable"
    }
}
