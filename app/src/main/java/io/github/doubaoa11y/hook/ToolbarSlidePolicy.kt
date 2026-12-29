package io.github.doubaoa11y.hook
// 复合版段3：自我方 fork（foundation/fullscreen）整行工具栏移植，纯逻辑未改语义。

/**
 * 全屏工具栏滑动纯逻辑（0.7.48，工具栏跟键盘一体；0.7.52 去闩锁）。
 *
 * 工具栏是键盘最顶上一行：行内左右滑在按钮之间挪；滑出下沿回键盘；
 * 滑出上沿不到手势区（不交手势层）；抬手停在落点芯片上（不触发）。
 * 只算坐标与芯片矩形，不碰 View、不报不点，调用方按输出播报／执行。
 *
 * 坐标一律屏幕坐标；chips 与行内顺序一致；toolbarRect 是工具栏行
 * 总矩形（屏幕坐标）；slopPx 是滑出判定的容差。0.7.52 之前滑出上下
 * 沿后闩住、不再回头认芯片（手指已离行），一次触摸流内滑出即永久
 * 闩死——全屏滑回不上来的病根（0.7.51 验收，j3n3.log）；0.7.52 起
 * leftDown／leftUp 只记「当前在行外」，滑回行内（含 slop）即清标志、
 * 恢复认芯片，抬手停在芯片上即触发。缝隙内未命中芯片时保持上一芯片。
 */
class ToolbarSlidePolicy(
    private val chips: List<ChipRect>,
    private val toolbarRect: ChipRect,
    private val slopPx: Float,
) {
    /** 芯片／行矩形（屏幕坐标，纯数据，不依赖 android.graphics） */
    data class ChipRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        fun contains(x: Float, y: Float): Boolean = x >= left && x < right && y >= top && y < bottom
    }

    /** 当前芯片下标（-1＝不在任一芯片上） */
    var currentIndex: Int = -1
        private set

    /** 手指是否已滑出工具栏下沿（回键盘） */
    var leftDown: Boolean = false
        private set

    /** 手指是否已滑出工具栏上沿（不到手势区） */
    var leftUp: Boolean = false
        private set

    /** DOWN：落点芯片下标（-1＝未落芯片上）；重置滑出状态 */
    fun onDown(x: Float, y: Float): Int {
        leftDown = false
        leftUp = false
        currentIndex = indexAt(x, y)
        return currentIndex
    }

    /**
     * MOVE：返回当前芯片下标（换芯片时调用方报新名字）；
     * 缝隙内未命中芯片时保持上一芯片。0.7.52 去闩锁：
     * leftDown／leftUp 只记「当前在行外」——滑回行内（含 slop）
     * 即清标志、恢复认芯片；滑出时记下，抬手时按落点裁决。
     */
    fun onMove(x: Float, y: Float): Int {
        if (y > toolbarRect.bottom + slopPx) {
            leftDown = true
            leftUp = false
            currentIndex = -1
            return -1
        }
        if (y < toolbarRect.top - slopPx) {
            leftUp = true
            leftDown = false
            currentIndex = -1
            return -1
        }
        // 回到行内（含 slop）：清滑出标志，恢复认芯片
        leftDown = false
        leftUp = false
        val idx = indexAt(x, y)
        if (idx >= 0) currentIndex = idx
        return currentIndex
    }

    /**
     * UP：抬手停在落点芯片上（下标）；抬手点在行外（已滑出下沿／上沿）
     * 回 -1，不触发（滑出下沿后抬手＝落在键盘上，调用方按键盘键处理；
     * 滑出上沿抬手不触发）。0.7.52：按抬手落点裁决，不再因「曾经滑
     * 出过」回 -1——滑出后滑回行内再抬手，照样触发。
     */
    fun onUp(x: Float, y: Float): Int {
        if (y > toolbarRect.bottom + slopPx) {
            leftDown = true
            leftUp = false
            return -1
        }
        if (y < toolbarRect.top - slopPx) {
            leftUp = true
            leftDown = false
            return -1
        }
        leftDown = false
        leftUp = false
        val idx = indexAt(x, y)
        if (idx >= 0) currentIndex = idx
        return currentIndex
    }

    private fun indexAt(x: Float, y: Float): Int {
        for (i in chips.indices) if (chips[i].contains(x, y)) return i
        return -1
    }
}
