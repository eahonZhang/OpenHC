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
 * 快照的显示代次（主线程写，GL 线程读）：单个 volatile 值同时表示「有没有快照」和「是哪一代」，
 * 0 表示没有快照。显示时取一个从未用过的新代次，撤掉时清零；GL 线程只读这一个值，不会像分开的
 * 「代次 + 是否显示」那样读到新代次配旧 false，导致这一帧不算要撤、快照永远盖在画面上。
 */
internal class SnapshotGeneration {
    /** 当前代次；0 表示没有快照。 */
    @Volatile
    var current: Int = 0
        private set

    /** 下一个要用的代次，只在主线程读写；只增不减，撤掉再显示也不会和以前任何一代重复。 */
    private var next = 0

    val active: Boolean get() = current != 0

    /** 显示快照：分配新代次并置为当前，返回它（大于 0）。 */
    fun show(): Int {
        next += 1
        current = next
        return current
    }

    /** 撤掉快照：回到没有快照。 */
    fun clear() {
        current = 0
    }

    /** 这一代是否就是当前显示着的快照（0 或过期代次返回 false）。 */
    fun isCurrent(generation: Int): Boolean = generation != 0 && current == generation
}

/**
 * 换解码器时旧快照的交接（主线程状态，纯逻辑）。
 *
 * 换解码器不再立刻撤掉旧快照：先记下它当前的显示代次，等新解码器的第一帧真正上屏再按这一代撤，
 * 避免新会话建好到首帧之间的空档黑屏；等太久仍没有首帧就由超时兜底撤掉。期间快照被撤、
 * 被新快照顶替或主动取消时，记下的代次一并作废，不会误撤别的快照。
 */
internal class SnapshotHandover {
    private var pendingGeneration = 0

    val isAwaiting: Boolean get() = pendingGeneration != 0

    /** 换解码器：当前显示着快照就记下它的代次等新解码器首帧撤掉，返回是否需要等。 */
    fun begin(currentGeneration: Int): Boolean {
        pendingGeneration = if (currentGeneration > 0) currentGeneration else 0
        return pendingGeneration != 0
    }

    /**
     * 新解码器有一帧画完：只有这一帧消费时看到的代次和当前显示的那一代都还是正在等的那一代，
     * 才返回要撤的代次并结束等待；否则返回 0。
     */
    fun frameDrawn(frameGeneration: Int, currentGeneration: Int): Int {
        val pending = pendingGeneration
        if (pending == 0 || pending != frameGeneration || pending != currentGeneration) return 0
        pendingGeneration = 0
        return pending
    }

    /** 等首帧超时：当前仍是正在等的那一代就返回它并结束等待，否则返回 0（快照已经变了，不动它）。 */
    fun timeout(currentGeneration: Int): Int {
        val pending = pendingGeneration
        pendingGeneration = 0
        return if (pending != 0 && pending == currentGeneration) pending else 0
    }

    /** 取消等待（快照已撤、换上新快照或解绑/销毁）。 */
    fun cancel() {
        pendingGeneration = 0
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

    /** 纹理解析了新帧：快照正显示着（代次大于 0）就记下它的代次，等画完再撤；没显示快照（0）时清掉旧的待撤代次。 */
    fun onFrameConsumed(snapshotGeneration: Int) {
        pendingGeneration = if (snapshotGeneration > 0) snapshotGeneration else -1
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
 * - 画布重连结束、换解码器/解绑/视图移除时 [request] 复位，避免之后 GL Surface 重建等路径拿到过期的填满要求；
 *   重连过渡期内新画面先上屏撤掉当前快照时不复位（[clear] 传 `resetRequest = false`），否则再取快照会等比留黑边。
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

    /**
     * 撤掉快照：当前显示方式清零；[resetRequest] 为 false 时保留填满要求
     * （例如 GL Surface 重建、或重连过渡期内新画面先上屏，过渡还没结束）。
     */
    fun clear(resetRequest: Boolean = true) {
        active = false
        if (resetRequest) request = false
    }
}
