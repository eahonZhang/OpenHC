package io.github.gcbond.openhc.platform.media

import io.github.gcbond.openhc.core.hisight.HiSightInput

/** 触摸、按键输入给日志看的简短说明（坐标是手机画面里的像素）。 */
fun HiSightInput.describe(): String = when (this) {
    is HiSightInput.Touch -> {
        val actionLabel = when (action) {
            HiSightInput.Touch.Action.DOWN -> "按下"
            HiSightInput.Touch.Action.MOVE -> "移动"
            HiSightInput.Touch.Action.UP -> "抬起"
        }
        "$actionLabel " + points.joinToString("、") { "(${it.id}:${it.x},${it.y})" }
    }
    is HiSightInput.Key -> "${if (action == HiSightInput.Key.Action.DOWN) "按键按下" else "按键抬起"} ${keyCode}"
    is HiSightInput.Text -> "文字输入（${text.length} 字符）"
}
