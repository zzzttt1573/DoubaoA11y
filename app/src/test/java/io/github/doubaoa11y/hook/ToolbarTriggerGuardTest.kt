package io.github.doubaoa11y.hook

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 抬手触发去重纯逻辑测试（0.7.52，病根 B 补齐）。
 *
 * 悬停路（explore EXIT）与触摸路（UP）是两条流，同一动作只触发一次：
 * 同一芯片在窗口期内已触发过，第二次跳过；不同芯片、或窗口期外，
 * 正常放行。窗口默认 300ms（一次双击的两拍约 100–300ms 内，挡双击
 * 误触两次；有意连点两次抬手触发须隔 300ms 以上，听播报的节奏足够）。
 * 只算放行与否，不碰 View、不触发。
 */
class ToolbarTriggerGuardTest {

    private val chipA = "撤销"
    private val chipB = "表情"

    // 0.7.52：同一动作两条流各触发一次 → 第二次跳过
    @Test fun sameChipWithinWindow_secondTriggerBlocked() {
        val g = ToolbarTriggerGuard()
        assertTrue(g.tryTrigger(chipA, 1000L))
        assertFalse(g.tryTrigger(chipA, 1100L))
        assertFalse(g.tryTrigger(chipA, 1250L))
    }

    @Test fun differentChipWithinWindow_allowed() {
        val g = ToolbarTriggerGuard()
        assertTrue(g.tryTrigger(chipA, 1000L))
        assertTrue(g.tryTrigger(chipB, 1100L))
    }

    @Test fun sameChipAfterWindow_allowed() {
        val g = ToolbarTriggerGuard()
        assertTrue(g.tryTrigger(chipA, 1000L))
        assertFalse(g.tryTrigger(chipA, 1299L))
        assertTrue(g.tryTrigger(chipA, 1300L))
    }

    @Test fun reset_allowsAgain() {
        val g = ToolbarTriggerGuard()
        assertTrue(g.tryTrigger(chipA, 1000L))
        assertFalse(g.tryTrigger(chipA, 1100L))
        g.reset()
        assertTrue(g.tryTrigger(chipA, 1100L))
    }

    @Test fun customWindow_isHonored() {
        val g = ToolbarTriggerGuard(windowMs = 100L)
        assertTrue(g.tryTrigger(chipA, 1000L))
        assertFalse(g.tryTrigger(chipA, 1050L))
        assertTrue(g.tryTrigger(chipA, 1100L))
    }

    // 0.7.53：去重预检——只查不记（挂起前预检用，查过不算触发过）
    @Test fun isDuplicate_sameChipWithinWindow_true() {
        val g = ToolbarTriggerGuard()
        assertTrue(g.tryTrigger(chipA, 1000L))
        assertTrue(g.isDuplicate(chipA, 1100L))
        assertFalse(g.isDuplicate(chipB, 1100L))
        assertFalse(g.isDuplicate(chipA, 1300L))
    }

    @Test fun isDuplicate_doesNotRecord() {
        val g = ToolbarTriggerGuard()
        assertFalse(g.isDuplicate(chipA, 1000L))
        assertTrue(g.tryTrigger(chipA, 1000L))
        assertTrue(g.isDuplicate(chipA, 1100L))
    }
}
