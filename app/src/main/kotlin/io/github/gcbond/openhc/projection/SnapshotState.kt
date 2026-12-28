package io.github.gcbond.openhc.projection

/**
 * 异步占位快照请求的序号跟踪（主线程状态，纯逻辑）。
 *
 * 一次请求完成时只认还在途、没被取消也没被新请求顶替的那一个：换解码器、撤快照、Surface 销毁或超时
 * 都会取消在途请求，之后旧回调即使晚到也会被忽略，不会误显示过期位图或误绑 Surface。
 */
internal class SnapshotRequestTracker {
    private var nextId = 0
    private var pendingId = 0

    /** 当前是否有在途请求。 */
    val hasPending: Boolean get() = pendingId != 0

    /** 发起一次请求，返回它的序号（每次都不同）。 */
    fun begin(): Int {
        nextId += 1
        pendingId = nextId
        return pendingId
    }

    /** 回调/超时完成：是当前在途请求返回 true 并结束在途状态；过期、已取消或重复的回调返回 false。 */
    fun complete(requestId: Int): Boolean {
        if (pendingId != requestId) return false
        pendingId = 0
        return true
    }

    /** 取消在途请求，让它的回调失效。 */
    fun cancel() {
        pendingId = 0
    }
}

/**
 * GL 线程侧的撤快照时机（纯逻辑）。
 *
 * 纹理解析到新帧时记下当时显示的是哪一代快照，等这一帧真正画完再取出代次去撤。帧到了但着色器还没建好、
 * 或视频尺寸仍是 0 而提前返回时，记下的代次不丢，等之后某次画完再撤——否则帧只消费一次，快照会一直
 * 盖在画面上，直到手机再发下一帧。
 */
internal class SnapshotFrameGate {
    private var pendingGeneration = -1

    /** 纹理解析了新帧：快照正显示着就记下它的代次，等画完再撤；没显示快照时清掉旧的待撤代次。 */
    fun onFrameConsumed(snapshotGeneration: Int, snapshotActive: Boolean) {
        pendingGeneration = if (snapshotActive) snapshotGeneration else -1
    }

    /** 这一帧真正画完了：返回待撤的快照代次（没有返回 -1），并清掉待撤状态。 */
    fun onFrameDrawn(): Int {
        val generation = pendingGeneration
        pendingGeneration = -1
        return generation
    }

    /** GL Surface 重建/销毁时清掉，不把上一套纹理的待撤代次带到新 Surface。 */
    fun reset() {
        pendingGeneration = -1
    }
}

/**
 * 快照的填满裁剪要求与当前显示方式（主线程状态，纯逻辑）。
 *
 * - [request]：绑定解码器时定（画布重连过渡期旧画布比例和悬浮框对不上），同一解码器重新绑定也会更新；
 * - [active]：当前正在显示的快照是否按填满裁剪；取到快照时从 [request] 复制，同一解码器重绑时就地改；
 * - 画布重连结束或快照撤掉后 [request] 复位，避免之后 GL Surface 重建等路径拿到过期的填满要求。
 */
internal class SnapshotFillState {
    var request: Boolean = false
        private set

    var active: Boolean = false
        private set

    /** 更新填满要求（绑定/重绑解码器）；已有快照显示着时立刻切换显示方式，返回显示方式是否因此变了。 */
    fun updateRequest(fill: Boolean): Boolean {
        if (request == fill) return false
        request = fill
        if (!active) return false
        active = fill
        return true
    }

    /** 取到快照开始显示：按当前要求定显示方式，返回是否填满裁剪。 */
    fun show(): Boolean {
        active = request
        return active
    }

    /** 画布重连结束：后续快照不再要求填满；正在显示的旧快照保持当前方式直到撤掉。 */
    fun finishTransition() {
        request = false
    }

    /** 撤掉快照：当前显示方式清零；[resetRequest] 为 false 时保留填满要求（例如只是 GL Surface 重建，过渡还没结束）。 */
    fun clear(resetRequest: Boolean = true) {
        active = false
        if (resetRequest) request = false
    }
}
