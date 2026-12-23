package io.github.gcbond.openhc.floating

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 悬浮投屏的外部命令入口，兼容魔改高德（高德迪粉版）的悬浮地图广播协议：
 *
 * - `com.autonavi.plus.showmap`：按 extra 里的 x/y/w/h（也认 left/top/width/height、right/bottom）把悬浮画面摆到指定矩形；
 * - `com.autonavi.plus.closemap`：收起悬浮画面。
 *
 * 迪粉桌面「悬浮【高德地图】包名」设成 `io.github.gcbond.openhc` 后，回到桌面时就会按它自己的悬浮地图区域发这套广播，
 * OpenHC 的画面就落在桌面留好的固定位置，和悬浮版高德一样；不需要悬浮窗上有任何边框、标题条或按钮。
 * 另外也接受本应用自己的 SHOW_FLOAT / CLOSE_FLOAT（adb 调试或以后做快捷方式用）。
 *
 * 同时声明在 Manifest（收定向广播，进程没起也能收到）并在 OpenHcApp 里动态注册（收隐式广播，安卓 8+ 的 Manifest
 * 接收器收不到隐式广播）。重复收到同一个命令没有副作用：服务里按「已经在跑就直接改窗口位置」处理。
 */
class FloatingCommandReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        when (action) {
            ACTION_SHOW_MAP, ACTION_SHOW_FLOAT -> FloatingProjectionService.onShowCommand(context, intent)
            ACTION_CLOSE_MAP, ACTION_CLOSE_FLOAT -> FloatingProjectionService.onCloseCommand(context)
        }
    }

    companion object {
        /** 魔改高德/迪粉桌面的悬浮地图协议。 */
        const val ACTION_SHOW_MAP = "com.autonavi.plus.showmap"
        const val ACTION_CLOSE_MAP = "com.autonavi.plus.closemap"

        /** 本应用自己的命令（adb 调试、以后做快捷方式用）。 */
        const val ACTION_SHOW_FLOAT = "io.github.gcbond.openhc.action.SHOW_FLOAT"
        const val ACTION_CLOSE_FLOAT = "io.github.gcbond.openhc.action.CLOSE_FLOAT"

        val ACTIONS = arrayOf(ACTION_SHOW_MAP, ACTION_CLOSE_MAP, ACTION_SHOW_FLOAT, ACTION_CLOSE_FLOAT)
    }
}
