package io.github.doubaoa11y.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 全屏接住纯逻辑测试（0.7.50）。
 *
 * 工具栏窗（两行）在 x 0–208、y 0–104。接住只认窗内落点：
 * 在芯片上即该芯片，缝隙处取最近（欧氏距离）；窗外不接。
 */
class ToolbarCatchPolicyTest {

    private fun chips() = listOf(
        ToolbarEnterChip("撤销", 0f, 0f, 100f, 48f),
        ToolbarEnterChip("收起键盘", 108f, 0f, 208f, 48f),
        ToolbarEnterChip("表情", 0f, 56f, 100f, 104f),
        ToolbarEnterChip("切回半屏", 108f, 56f, 208f, 104f),
    )

    @Test fun pointInsideZone_isInZone() {
        assertTrue(ToolbarCatchPolicy.inZone(50f, 24f, chips()))
    }

    @Test fun pointInGapInsideRect_isInZone() {
        // 两芯片间缝隙仍在窗矩形内
        assertTrue(ToolbarCatchPolicy.inZone(104f, 24f, chips()))
    }

    @Test fun pointAboveZone_isNotInZone() {
        assertFalse(ToolbarCatchPolicy.inZone(50f, -10f, chips()))
    }

    @Test fun pointBelowZone_isNotInZone() {
        assertFalse(ToolbarCatchPolicy.inZone(50f, 200f, chips()))
    }

    @Test fun pointLeftOfZone_isNotInZone() {
        assertFalse(ToolbarCatchPolicy.inZone(-10f, 24f, chips()))
    }

    @Test fun pointRightOfZone_isNotInZone() {
        assertFalse(ToolbarCatchPolicy.inZone(300f, 24f, chips()))
    }

    @Test fun emptyChips_isNotInZone() {
        assertFalse(ToolbarCatchPolicy.inZone(50f, 24f, emptyList()))
    }

    @Test fun pointOnFirstChip_returnsItsIndex() {
        assertEquals(0, ToolbarCatchPolicy.catchIndex(50f, 24f, chips()))
    }

    @Test fun pointOnLastChip_returnsItsIndex() {
        assertEquals(3, ToolbarCatchPolicy.catchIndex(150f, 80f, chips()))
    }

    @Test fun pointInGap_returnsMinusOne() {
        assertEquals(-1, ToolbarCatchPolicy.catchIndex(104f, 24f, chips()))
    }

    @Test fun pointOutside_returnsMinusOne() {
        assertEquals(-1, ToolbarCatchPolicy.catchIndex(50f, 200f, chips()))
    }

    @Test fun emptyChips_catchIndexMinusOne() {
        assertEquals(-1, ToolbarCatchPolicy.catchIndex(50f, 24f, emptyList()))
    }

    @Test fun gapPoint_nearestIsHorizontallyClosest() {
        // x=102：左列 dx=2、右列 dx=6，上行左「撤销」最近（dy=0）
        assertEquals(0, ToolbarCatchPolicy.nearestIndex(102f, 24f, chips()))
    }

    @Test fun gapPointBetweenRows_nearestIsVerticallyClosest() {
        // y=52 在两行之间：上行 dy=4、下行 dy=4 打平，横向 x=50 在左列上，左列两芯片打平取先者
        assertEquals(0, ToolbarCatchPolicy.nearestIndex(50f, 52f, chips()))
    }

    @Test fun emptyChips_nearestMinusOne() {
        assertEquals(-1, ToolbarCatchPolicy.nearestIndex(50f, 24f, emptyList()))
    }
}
