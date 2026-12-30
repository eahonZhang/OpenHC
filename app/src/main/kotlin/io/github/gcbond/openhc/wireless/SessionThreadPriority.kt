package io.github.gcbond.openhc.wireless

import android.os.Process
import io.github.gcbond.openhc.core.session.SessionChannel

/**
 * 无线会话执行器各线程的优先级（[io.github.gcbond.openhc.core.session.SocketRunner.Options.onThreadStart]）。
 * 车机上别的应用一忙，默认优先级的线程会被晚调度几十毫秒，画面出帧和声音入队跟着抖：
 * - 协议线程：视频帧、声音、触摸、保活都经过它，按画面级（紧急）；
 * - 视频读线程同样按画面级（紧急）；声音读线程按音频级；其余连接按画面级。
 */
internal object SessionThreadPriority {
    fun apply(channel: SessionChannel?) {
        Process.setThreadPriority(priorityFor(channel))
    }

    fun priorityFor(channel: SessionChannel?): Int = when (channel) {
        null, SessionChannel.VIDEO -> Process.THREAD_PRIORITY_URGENT_DISPLAY
        SessionChannel.AUDIO -> Process.THREAD_PRIORITY_AUDIO
        else -> Process.THREAD_PRIORITY_DISPLAY
    }
}
