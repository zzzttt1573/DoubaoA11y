package io.github.doubaoa11y.hook
// 复合版段3：自我方 fork（foundation/fullscreen）整行工具栏移植，纯逻辑未改语义。

/**
 * 工具栏抬手触发的延迟确认纯逻辑（0.7.53）。
 *
 * 病根（ys75.log 0.7.52 段定罪）：explore() 的 HOVER_EXIT 分支把“悬停流
 * 结束”等同于“手指抬起”。半屏工具栏窗只有一行高（屏 y 1351–1495），
 * 手指滑到窗沿就跨窗，旧窗收 HOVER_EXIT、新窗收 HOVER_ENTER——手指还
 * 在滑，同步触发即误触（T3/T6/T7/T8）。修法：EXIT 先挂起，150ms 内任
 * 何新悬停事件到＝手指还在滑，取消；150ms 内无续流才确认执行。真抬手
 * 无续流，150ms 后触发。
 *
 * 150ms 的依据：本段实测续流间隔 24ms（T6）、116ms（T3），150ms 全盖
 * 住且有余量；触发延迟在读屏反馈感知阈内。残余风险：续流因主线程繁忙
 * 晚于 150ms 才到，仍会误触一次——届时再提到 200ms，不一步到位加到
 * 200ms。
 *
 * 只收工具栏芯片（抬手触发统一的那两条路：芯片 EXIT、引子抬手 EXIT）；
 * 打字键、候选直调、转调目标、全屏快滑兜底一律不动——打字抬手必须立即
 * 落字。调用方传当前时间（生产用 SystemClock.uptimeMillis，测试传假
 * 时间）。只算挂起／取消／确认，不碰 View、不触发、不记日志。
 */
class ToolbarLiftConfirm(private val windowMs: Long = WINDOW_MS) {

    /** 待确认的触发来源：工具栏芯片 EXIT，或引子抬手 EXIT。 */
    enum class Kind { CHIP, GUIDE }

    /** 挂起中的待确认触发（单槽位；新挂起顶掉旧的）。 */
    data class Pending(
        val key: Any,
        val name: String,
        val kind: Kind,
        val x: Float,
        val y: Float,
        val armedAtMs: Long,
    )

    private var pending: Pending? = null

    /**
     * EXIT 到：挂起待确认。返回挂起的 pending（调用方记账＋排确认回调）。
     * 同槽已有待确认时顶掉（调用方已先取消旧的，这里是防线）。
     */
    fun arm(key: Any, name: String, kind: Kind, x: Float, y: Float, nowMs: Long): Pending {
        val p = Pending(key, name, kind, x, y, nowMs)
        pending = p
        return p
    }

    /**
     * 新悬停事件到（ENTER/MOVE，任何窗根）：窗期内（armedAtMs 起 windowMs
     * 内）即取消，返回被取消的 pending；无待确认、或已过窗期（确认回调
     * 已该执行，续流来晚了），返回 null。
     */
    fun onContinuation(nowMs: Long): Pending? {
        val p = pending ?: return null
        if (nowMs - p.armedAtMs >= windowMs) return null
        pending = null
        return p
    }

    /**
     * 确认回调到（armedAtMs 起 windowMs 后）：仍挂起且已到期，返回待确认
     * （调用方执行并清槽）；已被取消、或未到期，返回 null。
     */
    fun confirmDue(nowMs: Long): Pending? {
        val p = pending ?: return null
        if (nowMs - p.armedAtMs < windowMs) return null
        pending = null
        return p
    }

    /**
     * 距确认到期还剩多少毫秒（确认回调早到时的重排用）：无待确认、或已
     * 到期，回 null；否则回剩余毫秒（恒正）。
     */
    fun nextDueInMs(nowMs: Long): Long? {
        val p = pending ?: return null
        val remain = p.armedAtMs + windowMs - nowMs
        return if (remain > 0) remain else null
    }

    /** 当前是否有挂起中的待确认（调用方自查用）。 */
    fun hasPending(): Boolean = pending != null

    /** 清槽（新开一局用；生产一般不用调）。 */
    fun clear() {
        pending = null
    }

    companion object {
        /** 抬手确认窗（ms）：EXIT 后这么久内无悬停续流才算真抬手。 */
        const val WINDOW_MS = 150L
    }
}
