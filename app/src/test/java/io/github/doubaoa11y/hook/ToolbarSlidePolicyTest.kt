package io.github.doubaoa11y.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 全屏工具栏滑动纯逻辑测试（0.7.48，工具栏跟键盘一体）。
 *
 * 工具栏是键盘最顶上一行：行内左右滑在按钮之间挪；滑出下沿回键盘；
 * 滑出上沿不到手势区（不交手势层）；抬手停在落点芯片上（不触发）。
 * 只算坐标与芯片矩形，不碰 View；调用方按输出播报／执行。
 * 坐标一律屏幕坐标；slop 是滑出判定的容差。
 */
class ToolbarSlidePolicyTest {

    private fun singleRow(): ToolbarSlidePolicy {
        val chips = listOf(
            ToolbarSlidePolicy.ChipRect(0f, 0f, 100f, 48f),
            ToolbarSlidePolicy.ChipRect(108f, 0f, 208f, 48f),
            ToolbarSlidePolicy.ChipRect(216f, 0f, 316f, 48f),
        )
        return ToolbarSlidePolicy(chips, ToolbarSlidePolicy.ChipRect(0f, 0f, 316f, 48f), slopPx = 8f)
    }

    private fun twoRows(): ToolbarSlidePolicy {
        val chips = listOf(
            ToolbarSlidePolicy.ChipRect(0f, 0f, 100f, 48f),
            ToolbarSlidePolicy.ChipRect(108f, 0f, 208f, 48f),
            ToolbarSlidePolicy.ChipRect(0f, 56f, 100f, 104f),
            ToolbarSlidePolicy.ChipRect(108f, 56f, 208f, 104f),
        )
        return ToolbarSlidePolicy(chips, ToolbarSlidePolicy.ChipRect(0f, 0f, 208f, 104f), slopPx = 8f)
    }

    @Test fun downOnChip_returnsItsIndex() {
        val p = singleRow()
        assertEquals(0, p.onDown(50f, 24f))
        assertEquals(0, p.currentIndex)
    }

    @Test fun downOutsideChips_returnsMinusOne() {
        val p = singleRow()
        assertEquals(-1, p.onDown(500f, 24f))
    }

    @Test fun moveToAdjacentChip_returnsNewIndex() {
        val p = singleRow()
        assertEquals(0, p.onDown(50f, 24f))
        assertEquals(1, p.onMove(150f, 24f))
        assertEquals(2, p.onMove(260f, 24f))
    }

    @Test fun moveWithinGap_keepsCurrentChip() {
        val p = singleRow()
        assertEquals(1, p.onDown(150f, 24f))
        assertEquals(1, p.onMove(104f, 24f))
        assertEquals(1, p.currentIndex)
    }

    // 0.7.52 去闩锁（病根 A）：滑出下沿只记「当前在行下」，滑回行内即
    // 清标志、恢复认芯片；不再「滑出即永久闩死」。
    @Test fun moveBelowToolbar_setsLeftDown() {
        val p = singleRow()
        assertEquals(1, p.onDown(150f, 24f))
        assertEquals(-1, p.onMove(150f, 57f))
        assertTrue(p.leftDown)
        assertFalse(p.leftUp)
        // 滑回行内：恢复认芯片，不再闩死
        assertEquals(1, p.onMove(150f, 24f))
        assertFalse(p.leftDown)
        assertEquals(1, p.currentIndex)
    }

    // 0.7.52 去闩锁（病根 A）：滑出上沿同款，滑回行内即清标志。
    @Test fun moveAboveToolbar_setsLeftUp() {
        val p = singleRow()
        assertEquals(1, p.onDown(150f, 24f))
        assertEquals(-1, p.onMove(150f, -9f))
        assertTrue(p.leftUp)
        assertFalse(p.leftDown)
        assertEquals(1, p.onMove(150f, 24f))
        assertFalse(p.leftUp)
        assertEquals(1, p.currentIndex)
    }

    // 0.7.52：滑出下沿再滑回行内、抬手停在芯片上，即触发该芯片
    // （不再因「曾经滑出过」回 -1）。
    @Test fun upAfterSlideOutAndBack_triggersChip() {
        val p = singleRow()
        assertEquals(1, p.onDown(150f, 24f))
        assertEquals(-1, p.onMove(150f, 57f))
        assertTrue(p.leftDown)
        assertEquals(2, p.onMove(260f, 24f))
        assertFalse(p.leftDown)
        assertEquals(2, p.onUp(260f, 24f))
        assertEquals(2, p.currentIndex)
    }

    // 0.7.52：滑出上沿再滑回行内、抬手停在芯片上，即触发该芯片。
    @Test fun upAfterSlideUpAndBack_triggersChip() {
        val p = singleRow()
        assertEquals(1, p.onDown(150f, 24f))
        assertEquals(-1, p.onMove(150f, -9f))
        assertTrue(p.leftUp)
        assertEquals(0, p.onMove(50f, 24f))
        assertFalse(p.leftUp)
        assertEquals(0, p.onUp(50f, 24f))
    }

    @Test fun moveJustPastEdgeWithinSlop_doesNotLeave() {
        val p = singleRow()
        assertEquals(1, p.onDown(150f, 24f))
        // 下沿 48＋容差 8＝56；y=55 还在容差内，不算滑出
        assertEquals(1, p.onMove(150f, 55f))
        assertFalse(p.leftDown)
        // 上沿 0－容差 8＝-8；y=-7 还在容差内，不算滑出
        assertEquals(1, p.onMove(150f, -7f))
        assertFalse(p.leftUp)
    }

    @Test fun upOnChip_returnsChipIndex() {
        val p = singleRow()
        assertEquals(0, p.onDown(50f, 24f))
        assertEquals(1, p.onMove(150f, 24f))
        assertEquals(1, p.onUp(150f, 24f))
        assertEquals(1, p.currentIndex)
    }

    @Test fun upAfterLeftDown_returnsMinusOne() {
        val p = singleRow()
        assertEquals(1, p.onDown(150f, 24f))
        assertEquals(-1, p.onMove(150f, 57f))
        assertEquals(-1, p.onUp(150f, 57f))
    }

    // 0.7.50 抬手触发统一：滑出上沿（不到手势区）后抬手不触发
    // （与滑出下沿回键盘打字对称；抬手只在停在芯片上时触发）。
    @Test fun upAfterLeftUp_returnsMinusOne() {
        val p = singleRow()
        assertEquals(1, p.onDown(150f, 24f))
        assertEquals(-1, p.onMove(150f, -9f))
        assertTrue(p.leftUp)
        assertEquals(-1, p.onUp(150f, -9f))
    }

    @Test fun downResetsLeftState() {
        val p = singleRow()
        assertEquals(1, p.onDown(150f, 24f))
        assertEquals(-1, p.onMove(150f, 57f))
        assertTrue(p.leftDown)
        assertEquals(0, p.onDown(50f, 24f))
        assertFalse(p.leftDown)
        assertFalse(p.leftUp)
    }

    @Test fun twoRowLayout_secondRowChipFound() {
        val p = twoRows()
        assertEquals(2, p.onDown(50f, 80f))
        assertEquals(3, p.onMove(150f, 80f))
        assertEquals(3, p.onUp(150f, 80f))
    }
}
