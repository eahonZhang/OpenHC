package io.github.gcbond.openhc.floating

import io.github.gcbond.openhc.floating.FullCanvasRestore.Decision
import kotlin.test.Test
import kotlin.test.assertEquals

/** 全屏投屏页恢复默认画布的判定：尺寸未知不重连、已是全屏不重连、同尺寸只发起一次。 */
class FullCanvasRestoreTest {

    private fun decide(
        videoWidth: Int,
        videoHeight: Int,
        fullWidth: Int = 1920,
        fullHeight: Int = 1080,
        restoredFor: String? = null,
    ) = FullCanvasRestore.decide(videoWidth, videoHeight, fullWidth, fullHeight, restoredFor)

    @Test
    fun unknownVideoSizeWaitsInsteadOfRestarting() {
        // 刚进全屏页时解码器还没报 SPS：不能拿 0x0 和全屏画布比较后立刻重连一次。
        assertEquals(Decision.WaitForVideo, decide(0, 0))
        assertEquals(Decision.WaitForVideo, decide(0, 1080))
        assertEquals(Decision.WaitForVideo, decide(1920, 0))
        // 就算之前记录过 "0x0" 也不能拿它当理由去重连。
        assertEquals(Decision.WaitForVideo, decide(0, 0, restoredFor = "0x0"))
    }

    @Test
    fun fullCanvasNeedsNoRestart() {
        assertEquals(Decision.AlreadyFull, decide(1920, 1080))
        assertEquals(Decision.AlreadyFull, decide(1920, 1080, restoredFor = "1718x1080"))
    }

    @Test
    fun floatingCanvasRestartsOnlyOncePerVideoSize() {
        // 悬浮窗画布 1718x1080 回到全屏页：按全屏 1920x1080 重连一次。
        assertEquals(Decision.Restart, decide(1718, 1080))
        // 目标画布还没达成时会反复进页面：同一组视频尺寸只发起一次，别无限重连。
        assertEquals(Decision.AlreadyRestored, decide(1718, 1080, restoredFor = "1718x1080"))
        // 视频尺寸变了（换了一次画布/连接）才再判断是否重连。
        assertEquals(Decision.Restart, decide(1064, 744, restoredFor = "1718x1080"))
    }
}
