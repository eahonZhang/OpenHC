package io.github.gcbond.openhc.floating

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log

/**
 * 悬浮投屏的外部命令入口，兼容魔改高德（高德迪粉版）的悬浮地图广播协议：
 *
 * - `com.autonavi.plus.showmap`：按 extra 里的矩形把悬浮画面摆过去。原始协议 x/y 是左上角、w/h 是右下角**边界**
 *   （不是宽高）；也认 left/top/width/height、right/bottom 等写法，解析规则见 [FloatingBounds]；
 * - `com.autonavi.plus.closemap`：收起悬浮画面。
 *
 * 迪粉桌面「悬浮【高德地图】包名」设成 `io.github.gcbond.openhc` 后，回到桌面时就会按它自己的悬浮地图区域发这套广播，
 * OpenHC 的画面就落在桌面留好的固定位置，和悬浮版高德一样；不需要悬浮窗上有任何边框、标题条或按钮。
 *
 * 接收器必须导出才能收到外部应用的广播，所以只暴露兼容高德协议必需的两个 action，不再暴露本应用自己的调试广播
 * （减少任意应用控制悬浮窗的入口）。Manifest 里声明一份收定向/拉起进程的广播；安卓 8+ 的隐式广播
 * Manifest 接收器收不到，由 OpenHcApp 在 8+ 上再动态注册一份（8 以下只靠 Manifest，避免同一条命令处理两次）。
 *
 * 日志里每条命令常成对到达（间隔几毫秒到一两百毫秒，可能是发送方连发，也可能是定向广播同时命中两个接收器），
 * 同一 action、同一参数在 [DEDUP_WINDOW_MS] 内只处理一次，避免重复起服务/重复停止。
 */
class FloatingCommandReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (isDuplicate(action, intent)) return
        when (action) {
            ACTION_SHOW_MAP -> FloatingProjectionService.onShowCommand(context, intent)
            ACTION_CLOSE_MAP -> FloatingProjectionService.onCloseCommand(context)
        }
    }

    companion object {
        /** 魔改高德/迪粉桌面的悬浮地图协议。 */
        const val ACTION_SHOW_MAP = "com.autonavi.plus.showmap"
        const val ACTION_CLOSE_MAP = "com.autonavi.plus.closemap"

        val ACTIONS = arrayOf(ACTION_SHOW_MAP, ACTION_CLOSE_MAP)

        /** 同一条命令（同 action、同参数）多久内重复到达算重复。 */
        private const val DEDUP_WINDOW_MS = 350L
        private const val TAG = "OpenHC-Floating"

        private var lastAction: String? = null
        private var lastPayload: String? = null
        private var lastAtMs = 0L

        @Synchronized
        private fun isDuplicate(action: String, intent: Intent): Boolean {
            val payload = payloadOf(intent)
            val now = SystemClock.elapsedRealtime()
            val elapsed = now - lastAtMs
            if (action == lastAction && payload == lastPayload && elapsed in 0..DEDUP_WINDOW_MS) {
                Log.i(TAG, "忽略 ${elapsed}ms 内重复的同一命令：$action（${payload.ifEmpty { "无参数" }}）")
                return true
            }
            lastAction = action
            lastPayload = payload
            lastAtMs = now
            return false
        }

        private fun payloadOf(intent: Intent): String {
            val extras = intent.extras ?: return ""
            return extras.keySet().sorted().joinToString(";") { key -> "$key=${extras.get(key)}" }
        }
    }
}
