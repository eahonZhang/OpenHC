package io.github.gcbond.openhc.floating

import io.github.gcbond.openhc.floating.CanvasRestart.Decision
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * 画布变更收尾后的重开判定：默认全屏画布（current == null）是回到全屏页恢复画布时的正常目标，
 * 不能当成“已取消”；只有明确取消（pending 已清）或不是按画布重连时才不重开。
 */
class CanvasRestartTest {

    private val floating = FloatingCanvas.Spec(1766, 1080, 0.098527744f)

    @Test
    fun nullCanvasMeansDefaultFullScreenCanvasAndStillRestarts() {
        // 17:22:19 的回归：恢复默认画布先把 FloatingCanvas.current 清成 null，再收尾重启，
        // 收尾后不能因为 null 就跳过重连。
        assertEquals(Decision.Restart(null), CanvasRestart.afterAttempt(true, true, null))
    }

    @Test
    fun floatingCanvasRestartsWithThatCanvas() {
        val decision = assertIs<Decision.Restart>(CanvasRestart.afterAttempt(true, true, floating))
        assertEquals(floating, decision.canvas)
    }

    @Test
    fun canceledOrUnrelatedEndDoesNotRestart() {
        // 悬浮窗收起时 cancelCanvasRestart 已把 pending 清掉。
        assertEquals(Decision.None, CanvasRestart.afterAttempt(true, false, null))
        assertEquals(Decision.None, CanvasRestart.afterAttempt(true, false, floating))
        // 不是按画布重连结束的（用户停止、断线等）不重开。
        assertEquals(Decision.None, CanvasRestart.afterAttempt(false, true, null))
        assertEquals(Decision.None, CanvasRestart.afterAttempt(false, false, floating))
    }

    @Test
    fun describeNamesDefaultFullScreenCanvas() {
        assertEquals("默认全屏画布（null）", CanvasRestart.describe(null))
        assertEquals(
            "Spec(width=1766, height=1080, cropLeftFraction=0.098527744)",
            CanvasRestart.describe(floating),
        )
    }
}
