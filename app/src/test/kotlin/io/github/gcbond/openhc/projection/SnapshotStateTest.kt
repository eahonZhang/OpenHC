package io.github.gcbond.openhc.projection

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * 异步快照的纯逻辑状态：请求序号（过期回调丢弃）、撤快照时机（帧消费了但没画成也不丢待撤代次）、
 * 填满裁剪要求（重连结束/撤快照后复位）。
 */
class SnapshotStateTest {

    @Test
    fun requestTrackerOnlyAcceptsCurrentId() {
        val tracker = SnapshotRequestTracker()
        assertFalse(tracker.hasPending)

        val first = tracker.begin()
        assertTrue(tracker.hasPending)
        assertTrue(tracker.complete(first), "当前请求的回调生效")
        assertFalse(tracker.hasPending)
        assertFalse(tracker.complete(first), "重复回调忽略")

        val second = tracker.begin()
        assertNotEquals(first, second, "每次请求序号都不同")
        assertFalse(tracker.complete(first), "旧请求的回调忽略")
        assertTrue(tracker.hasPending, "旧回调不影响在途的新请求")
        assertTrue(tracker.complete(second))
    }

    @Test
    fun cancelledRequestCallbackIsIgnored() {
        val tracker = SnapshotRequestTracker()
        val cancelled = tracker.begin()
        tracker.cancel()
        assertFalse(tracker.hasPending)

        val next = tracker.begin()
        assertFalse(tracker.complete(cancelled), "取消后旧回调不能生效")
        assertTrue(tracker.hasPending)
        assertTrue(tracker.complete(next))
    }

    @Test
    fun frameGateKeepsPendingGenerationWhenFrameWasConsumedButNotDrawnYet() {
        val gate = SnapshotFrameGate()
        gate.onFrameConsumed(snapshotGeneration = 7, snapshotActive = true)
        // 模拟着色器/视频尺寸没就绪提前返回：这次没调 onFrameDrawn，待撤代次必须留着。
        assertEquals(7, gate.onFrameDrawn(), "尺寸就绪后画完这一帧再撤")
        assertEquals(-1, gate.onFrameDrawn(), "撤一次就清掉，不重复通知")
    }

    @Test
    fun frameGateIgnoresFramesWhenNoSnapshotAndResetsOnRecreate() {
        val gate = SnapshotFrameGate()
        gate.onFrameConsumed(snapshotGeneration = 3, snapshotActive = true)
        // 快照已经撤掉，又来了一帧新画面：旧的待撤代次应作废。
        gate.onFrameConsumed(snapshotGeneration = 4, snapshotActive = false)
        assertEquals(-1, gate.onFrameDrawn())

        gate.onFrameConsumed(snapshotGeneration = 5, snapshotActive = true)
        gate.reset()
        assertEquals(-1, gate.onFrameDrawn(), "GL Surface 重建后不带旧代次")
    }

    @Test
    fun fillStateUpdatesActiveSnapshotAndResetsOnClear() {
        val fill = SnapshotFillState()
        assertFalse(fill.request)
        assertFalse(fill.active)

        assertFalse(fill.updateRequest(true), "还没有快照显示，只记要求")
        assertTrue(fill.request)
        assertTrue(fill.show(), "取到快照时按要求填满")
        assertTrue(fill.active)

        // 同一解码器重新绑定改成等比：正在显示的立刻切。
        assertTrue(fill.updateRequest(false))
        assertFalse(fill.active)
        assertFalse(fill.updateRequest(false), "要求没变不重复重画")

        // 撤快照同时复位要求，下次取快照不会再沿用旧的填满要求。
        fill.updateRequest(true)
        fill.clear()
        assertFalse(fill.request)
        assertFalse(fill.active)
        assertFalse(fill.show())
    }

    @Test
    fun finishTransitionResetsFutureRequestButKeepsCurrentDisplay() {
        val fill = SnapshotFillState()
        fill.updateRequest(true)
        fill.show()
        fill.finishTransition()
        assertFalse(fill.request, "重连结束，后续快照不再填满")
        assertTrue(fill.active, "正在显示的旧快照保持填满直到撤掉")

        fill.clear()
        assertFalse(fill.show(), "撤掉后再取的新快照按等比显示")
    }

    @Test
    fun clearWithoutResetKeepsFillRequestForSurfaceRecreate() {
        val fill = SnapshotFillState()
        fill.updateRequest(true)
        fill.show()
        // GL Surface 重建只隐藏当前快照，画布过渡还没结束，下次取快照仍应填满。
        fill.clear(resetRequest = false)
        assertTrue(fill.request)
        assertFalse(fill.active)
        assertTrue(fill.show())
    }
}
