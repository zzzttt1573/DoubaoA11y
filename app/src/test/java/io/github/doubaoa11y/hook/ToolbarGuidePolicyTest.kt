package io.github.doubaoa11y.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 半屏静默区引子纯逻辑测试（0.7.50）。
 *
 * 工具栏窗（两行）在 y 0–104；静默区在其下方 reachPx=48 内。
 * 引子只报最近芯片名（欧氏距离，底行天然更近），不触发、不设
 * current。手指已到窗内／窗上、离窗太远、无芯片时不报。
 */
class ToolbarGuidePolicyTest {

    private fun chips() = listOf(
        ToolbarEnterChip("撤销", 0f, 0f, 100f, 48f),
        ToolbarEnterChip("收起键盘", 108f, 0f, 208f, 48f),
        ToolbarEnterChip("表情", 0f, 56f, 100f, 104f),
        ToolbarEnterChip("切回半屏", 108f, 56f, 208f, 104f),
    )

    @Test fun belowWindowWithinReach_reportsNearestBottomRowChip() {
        // x=50 在左列上，底行「表情」纵向更近（dy=16）vs 上行「撤销」（dy=72）
        assertEquals("表情", ToolbarGuidePolicy.guideChip(50f, 120f, chips(), 48f))
    }

    @Test fun belowWindowWithinReach_rightColumn_reportsBottomRowChip() {
        assertEquals("切回半屏", ToolbarGuidePolicy.guideChip(150f, 120f, chips(), 48f))
    }

    @Test fun belowWindowWithinReach_gapX_reportsHorizontallyNearest() {
        // x=102：左列 dx=2、右列 dx=6，底行左「表情」最近
        assertEquals("表情", ToolbarGuidePolicy.guideChip(102f, 120f, chips(), 48f))
    }

    @Test fun justBelowWindowBottom_reportsBottomRowChip() {
        assertEquals("表情", ToolbarGuidePolicy.guideChip(50f, 105f, chips(), 48f))
    }

    @Test fun atWindowBottom_doesNotReport() {
        assertNull(ToolbarGuidePolicy.guideChip(50f, 104f, chips(), 48f))
    }

    @Test fun aboveWindowBottom_doesNotReport() {
        assertNull(ToolbarGuidePolicy.guideChip(50f, 50f, chips(), 48f))
    }

    @Test fun tooFarBelowWindow_doesNotReport() {
        // 200-104=96 > reach 48，离窗太远（还在键盘区深处）
        assertNull(ToolbarGuidePolicy.guideChip(50f, 200f, chips(), 48f))
    }

    @Test fun emptyChips_doesNotReport() {
        assertNull(ToolbarGuidePolicy.guideChip(50f, 120f, emptyList(), 48f))
    }

    // 0.7.52 引子抬手触发（病根 B，主方案：听到名、同区抬手即触发）：
    // 抬手点在引子区内，且抬手点最近的芯片就是刚报的那颗，即触发。
    @Test fun guideLift_sameZoneSameChip_triggers() {
        assertEquals("表情", ToolbarGuidePolicy.guideLiftTarget("表情", 50f, 120f, chips(), 48f))
    }

    @Test fun guideLift_sameZoneSameChip_rightColumn_triggers() {
        assertEquals("切回半屏", ToolbarGuidePolicy.guideLiftTarget("切回半屏", 150f, 120f, chips(), 48f))
    }

    // 0.7.52 误触口径：抬手点最近的芯片不是刚报的那颗（手指已挪到
    // 另一颗的列上），不触发——不认缝隙最近颗，只认刚报的那颗。
    @Test fun guideLift_sameZoneDifferentChip_doesNotTrigger() {
        assertNull(ToolbarGuidePolicy.guideLiftTarget("撤销", 50f, 120f, chips(), 48f))
        assertNull(ToolbarGuidePolicy.guideLiftTarget("收起键盘", 150f, 120f, chips(), 48f))
    }

    @Test fun guideLift_outsideZone_doesNotTrigger() {
        assertNull(ToolbarGuidePolicy.guideLiftTarget("表情", 50f, 200f, chips(), 48f))
        assertNull(ToolbarGuidePolicy.guideLiftTarget("表情", 50f, 104f, chips(), 48f))
    }

    @Test fun guideLift_noStoredTarget_doesNotTrigger() {
        assertNull(ToolbarGuidePolicy.guideLiftTarget(null, 50f, 120f, chips(), 48f))
    }

    @Test fun guideLift_emptyChips_doesNotTrigger() {
        assertNull(ToolbarGuidePolicy.guideLiftTarget("表情", 50f, 120f, emptyList(), 48f))
    }
}
