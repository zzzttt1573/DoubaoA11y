package io.github.doubaoa11y.hook
// 复合版段3：自我方 fork（foundation/fullscreen）整行工具栏移植，纯逻辑未改语义。

/**
 * 工具栏进入纯逻辑（0.7.50）。
 *
 * 0.7.49 真机新问题：从键盘往上滑进不了模块工具栏。深挖
 * （toolbar-0749-upslide-dig.md）定罪两条不同根：
 * 半屏是约 80px 静默区（y 约 1440–1520），targetAt 与
 * fallbackTarget 双落空，explore 只报 near 保留；全屏是覆盖层窗
 * 收不到悬停（工具栏区零 ENTER、零 MOVE）。「出」有路、「进」没
 * 引子。修法：半屏静默区给引子（报最近芯片名）、全屏用触摸接住。
 *
 * 几何一律屏幕坐标；芯片矩形由调用方从行容器实测填（SwitchToolbar
 * .rowChips）；本文件只算坐标与名字，不碰 View、不报不点。
 */

/** 工具栏芯片几何＋名（纯数据，调用方从行容器实测填）。 */
data class ToolbarEnterChip(
    val name: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
)

/**
 * 半屏静默区引子纯逻辑（0.7.50）。
 *
 * 手指从键盘往上滑、targetAt 与兜底双落空时，若手指在工具栏窗下方
 * 引子区内（窗底下方 reachPx 内），报最近芯片名（只报、不触发、
 * 不设 current）。最近按到芯片矩形的欧氏距离算（横向缝隙＋纵向
 * 行距都计，底行天然更近）。用户听到芯片名就知道继续往上滑，
 * 穿过静默区后兜底／让行自然接住。
 */
object ToolbarGuidePolicy {

    fun guideChip(
        rx: Float,
        ry: Float,
        chips: List<ToolbarEnterChip>,
        reachPx: Float,
    ): String? {
        if (chips.isEmpty()) return null
        // 引子区＝窗底（各芯片底边最大值）下方 reachPx 内；窗内／窗上／
        // 离窗太远都不报（手指已到窗上由兜底／让行接，离窗太远还在键盘区）
        val windowBottom = chips.maxOf { it.bottom }
        if (ry <= windowBottom || ry - windowBottom > reachPx) return null
        var best: ToolbarEnterChip? = null
        var bestD = Float.MAX_VALUE
        for (c in chips) {
            val d = distSq(rx, ry, c)
            if (d < bestD) { bestD = d; best = c }
        }
        return best?.name
    }

    /**
     * 引子抬手触发判定（0.7.52，病根 B，主方案：听到名、同区抬手即触发）。
     *
     * 抬手点在引子区内，且抬手点最近的芯片就是刚报的那颗（storedName），
     * 返回 storedName；否则 null（不触发）。只认「刚报的那颗＋同区抬手」，
     * 不是就近随便触发（0.7.50 否决的无条件触发）；手指已挪到另一颗的
     * 列上（最近颗≠刚报的），也不触发。
     */
    fun guideLiftTarget(
        storedName: String?,
        rx: Float,
        ry: Float,
        chips: List<ToolbarEnterChip>,
        reachPx: Float,
    ): String? {
        if (storedName == null) return null
        val nearest = guideChip(rx, ry, chips, reachPx) ?: return null
        return if (nearest == storedName) storedName else null
    }
}

/**
 * 全屏接住纯逻辑（0.7.50）。
 *
 * 全屏下悬停到不了覆盖层窗，工具栏改用触摸接住：手指从键盘往上滑
 * 出板顶、落在工具栏窗内时，以一次点按 DOWN 报单颗名接住（与
 * installToolbarTouch 的 DOWN 报单颗名同款），再由用户
 * 抬手触发（0.7.50 抬手触发统一，不再是双击）。
 */
object ToolbarCatchPolicy {

    /** 落点是否在工具栏窗矩形内（各芯片矩形的并，闭区间）。 */
    fun inZone(x: Float, y: Float, chips: List<ToolbarEnterChip>): Boolean {
        if (chips.isEmpty()) return false
        val left = chips.minOf { it.left }
        val top = chips.minOf { it.top }
        val right = chips.maxOf { it.right }
        val bottom = chips.maxOf { it.bottom }
        return x in left..right && y in top..bottom
    }

    /** 落点芯片下标（在某芯片矩形内，半开区间同 ChipRect.contains）；无命中 -1。 */
    fun catchIndex(x: Float, y: Float, chips: List<ToolbarEnterChip>): Int {
        for (i in chips.indices) {
            val c = chips[i]
            if (x >= c.left && x < c.right && y >= c.top && y < c.bottom) return i
        }
        return -1
    }

    /** 横向／纵向最近芯片下标（欧氏距离，缝隙处用）；无芯片 -1。 */
    fun nearestIndex(x: Float, y: Float, chips: List<ToolbarEnterChip>): Int {
        if (chips.isEmpty()) return -1
        var best = 0
        var bestD = distSq(x, y, chips[0])
        for (i in 1 until chips.size) {
            val d = distSq(x, y, chips[i])
            if (d < bestD) { bestD = d; best = i }
        }
        return best
    }
}

/** 点到芯片矩形的欧氏距离平方（矩形内为 0；打平取先者靠调用方严格 < 比较）。 */
private fun distSq(x: Float, y: Float, c: ToolbarEnterChip): Float {
    val dx = when {
        x < c.left -> c.left - x
        x > c.right -> x - c.right
        else -> 0f
    }
    val dy = when {
        y < c.top -> c.top - y
        y > c.bottom -> y - c.bottom
        else -> 0f
    }
    return dx * dx + dy * dy
}
