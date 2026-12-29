package io.github.doubaoa11y.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 工具栏抬手延迟确认纯逻辑测试（0.7.53）。
 *
 * 病根（ys75.log 0.7.52 段定罪）：explore() 的 HOVER_EXIT 分支把“悬停流
 * 结束”等同于“手指抬起”；半屏工具栏窗只有一行高，手指滑到窗沿就跨窗、
 * 旧窗收 EXIT——同步触发即误触（T3/T6/T7/T8）。修法：EXIT 先挂起，
 * 150ms 内任何新悬停事件到＝手指还在滑，取消；150ms 内无续流才确认
 * 执行。真抬手无续流，150ms 后触发。
 *
 * 150ms 的依据：本段实测续流间隔 24ms（T6）、116ms（T3），150ms 全盖
 * 住且有余量。只算挂起／取消／确认，不碰 View、不触发。
 */
class ToolbarLiftConfirmTest {

    private val chipA = "表情"
    private val chipB = "常用语"

    // 0.7.53：挂起后返回待确认（名＋来源＋坐标＋时刻齐全）
    @Test fun arm_returnsPendingWithKindNameAndCoords() {
        val c = ToolbarLiftConfirm()
        val p = c.arm(chipA, "表情", ToolbarLiftConfirm.Kind.CHIP, 616f, 1351f, 1000L)
        assertEquals(chipA, p.key)
        assertEquals("表情", p.name)
        assertEquals(ToolbarLiftConfirm.Kind.CHIP, p.kind)
        assertEquals(616f, p.x)
        assertEquals(1351f, p.y)
        assertEquals(1000L, p.armedAtMs)
        assertTrue(c.hasPending())
    }

    // 0.7.53：默认确认窗就是 150ms（挖报告实测续流 24ms/116ms 全盖住）
    @Test fun windowDefault_is150ms() {
        assertEquals(150L, ToolbarLiftConfirm.WINDOW_MS)
    }

    // 0.7.53：T6 的 24ms 续流取消待确认（24ms 同点重进，人手做不到抬手再落回）
    @Test fun continuationAt24ms_cancelsPending() {
        val c = ToolbarLiftConfirm()
        val p = c.arm(chipA, "表情", ToolbarLiftConfirm.Kind.CHIP, 539f, 1480f, 1000L)
        assertEquals(p, c.onContinuation(1024L))
        assertFalse(c.hasPending())
        assertNull(c.confirmDue(1150L))
    }

    // 0.7.53：T3 的 116ms 续流取消待确认（116ms 同点重进，仍是滑行）
    @Test fun continuationAt116ms_cancelsPending() {
        val c = ToolbarLiftConfirm()
        val p = c.arm(chipA, "表情", ToolbarLiftConfirm.Kind.CHIP, 616f, 1351f, 1000L)
        assertEquals(p, c.onContinuation(1116L))
        assertFalse(c.hasPending())
        assertNull(c.confirmDue(1150L))
    }

    // 0.7.53：窗内最后一刻（149ms）的续流仍取消
    @Test fun continuationAt149ms_cancelsPending() {
        val c = ToolbarLiftConfirm()
        c.arm(chipA, "表情", ToolbarLiftConfirm.Kind.CHIP, 616f, 1351f, 1000L)
        assertEquals("表情", c.onContinuation(1149L)?.name)
        assertFalse(c.hasPending())
    }

    // 0.7.53：无续流，150ms 到即确认执行（真抬手）
    @Test fun noContinuation_confirmDueAt150msFires() {
        val c = ToolbarLiftConfirm()
        val p = c.arm(chipA, "表情", ToolbarLiftConfirm.Kind.CHIP, 878f, 1436f, 1000L)
        assertEquals(p, c.confirmDue(1150L))
        assertFalse(c.hasPending())
        assertNull(c.confirmDue(1150L))
    }

    // 0.7.53：150ms 未到，确认回调不执行、待确认保留
    @Test fun confirmDueBeforeWindow_returnsNullAndKeepsPending() {
        val c = ToolbarLiftConfirm()
        val p = c.arm(chipA, "表情", ToolbarLiftConfirm.Kind.CHIP, 878f, 1436f, 1000L)
        assertNull(c.confirmDue(1100L))
        assertTrue(c.hasPending())
        assertEquals(p, c.confirmDue(1150L))
    }

    // 0.7.53：150ms 整才到的续流已来晚——不取消，确认照常执行
    // （残余风险：续流因主线程繁忙晚于 150ms 才到，仍会误触一次；
    // 届时再提到 200ms，不一步到位加到 200ms）
    @Test fun continuationAtOrAfterWindow_doesNotCancel() {
        val c = ToolbarLiftConfirm()
        val p = c.arm(chipA, "表情", ToolbarLiftConfirm.Kind.CHIP, 616f, 1351f, 1000L)
        assertNull(c.onContinuation(1150L))
        assertTrue(c.hasPending())
        assertEquals(p, c.confirmDue(1150L))
        assertNull(c.onContinuation(1200L))
    }

    // 0.7.53：新挂起顶掉旧待确认（单槽位）
    @Test fun rearm_replacesOldPending() {
        val c = ToolbarLiftConfirm()
        c.arm(chipA, "表情", ToolbarLiftConfirm.Kind.CHIP, 616f, 1351f, 1000L)
        val p2 = c.arm(chipB, "常用语", ToolbarLiftConfirm.Kind.CHIP, 539f, 1480f, 1100L)
        assertEquals(p2, c.confirmDue(1250L))
        assertFalse(c.hasPending())
    }

    // 0.7.53：引子抬手同款——来源 GUIDE 全程保留
    @Test fun guideKind_preservedThroughArmAndConfirm() {
        val c = ToolbarLiftConfirm()
        val p = c.arm(chipA, "表情", ToolbarLiftConfirm.Kind.GUIDE, 654f, 1496f, 1000L)
        assertEquals(ToolbarLiftConfirm.Kind.GUIDE, p.kind)
        assertEquals(p, c.confirmDue(1150L))
    }

    // 0.7.53：无待确认时续流与确认都回 null（不炸）
    @Test fun noPending_continuationAndConfirmReturnNull() {
        val c = ToolbarLiftConfirm()
        assertNull(c.onContinuation(1000L))
        assertNull(c.confirmDue(1000L))
        assertNull(c.nextDueInMs(1000L))
        assertFalse(c.hasPending())
    }

    // 0.7.53：clear 清槽
    @Test fun clear_emptiesSlot() {
        val c = ToolbarLiftConfirm()
        c.arm(chipA, "表情", ToolbarLiftConfirm.Kind.CHIP, 616f, 1351f, 1000L)
        c.clear()
        assertFalse(c.hasPending())
        assertNull(c.confirmDue(1150L))
    }

    // 0.7.53：nextDueInMs 报剩余时间（确认回调早到时的重排用）
    @Test fun nextDueInMs_reportsRemaining() {
        val c = ToolbarLiftConfirm()
        c.arm(chipA, "表情", ToolbarLiftConfirm.Kind.CHIP, 616f, 1351f, 1000L)
        assertEquals(100L, c.nextDueInMs(1050L))
        assertEquals(1L, c.nextDueInMs(1149L))
        assertNull(c.nextDueInMs(1150L))
    }

    // 0.7.53：自定义窗期同样生效（200ms 预案的口径，不默认启用）
    @Test fun customWindow_isHonored() {
        val c = ToolbarLiftConfirm(windowMs = 200L)
        c.arm(chipA, "表情", ToolbarLiftConfirm.Kind.CHIP, 616f, 1351f, 1000L)
        assertEquals("表情", c.onContinuation(1150L)?.name)
        c.arm(chipA, "表情", ToolbarLiftConfirm.Kind.CHIP, 616f, 1351f, 1000L)
        assertNull(c.confirmDue(1150L))
        assertEquals("表情", c.confirmDue(1200L)?.name)
    }
}
