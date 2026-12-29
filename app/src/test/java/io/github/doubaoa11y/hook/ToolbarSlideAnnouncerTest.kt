package io.github.doubaoa11y.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 全屏／半屏工具栏触摸流 MOVE 播报纯逻辑测试（0.7.52，病根 A）。
 *
 * 行内换芯片报芯片名；行下报手指下名字（原生栏项→键盘键，统一查表，
 * 不再只查键盘键——滑过豆包原生栏不再静默）；行上静默；同名不重复报；
 * 离行清芯片记忆，滑回行内重报芯片名。只算播报名，不碰 View、不报不点。
 */
class ToolbarSlideAnnouncerTest {

    // 0.7.52 病根 A：行下滑过豆包原生栏项，报该项名，不再静默
    // （旧代码只查键盘键，原生栏项回 null → 静默）。
    @Test fun moveBelowRow_nativeItemName_isAnnounced() {
        val a = ToolbarSlideAnnouncer()
        assertEquals("智能整理", a.onMove(leftDown = true, leftUp = false, chipIndex = -1, chipName = null, underFingerName = "智能整理"))
    }

    @Test fun moveBelowRow_keyName_isAnnounced() {
        val a = ToolbarSlideAnnouncer()
        assertEquals("abc", a.onMove(leftDown = true, leftUp = false, chipIndex = -1, chipName = null, underFingerName = "abc"))
    }

    @Test fun moveBelowRow_noNameUnderFinger_isSilent() {
        val a = ToolbarSlideAnnouncer()
        assertNull(a.onMove(leftDown = true, leftUp = false, chipIndex = -1, chipName = null, underFingerName = null))
    }

    @Test fun moveBelowRow_sameNameTwice_announcedOnce() {
        val a = ToolbarSlideAnnouncer()
        assertEquals("智能整理", a.onMove(leftDown = true, leftUp = false, chipIndex = -1, chipName = null, underFingerName = "智能整理"))
        assertNull(a.onMove(leftDown = true, leftUp = false, chipIndex = -1, chipName = null, underFingerName = "智能整理"))
        // 换名才再报
        assertEquals("语音输入", a.onMove(leftDown = true, leftUp = false, chipIndex = -1, chipName = null, underFingerName = "语音输入"))
    }

    @Test fun seedDownChip_noReannounceOnStay() {
        val a = ToolbarSlideAnnouncer()
        a.seed(1)
        assertNull(a.onMove(false, false, 1, "b", null))
    }

    @Test fun seedDownChip_reannounceOnChange() {
        val a = ToolbarSlideAnnouncer()
        a.seed(1)
        assertEquals("c", a.onMove(false, false, 2, "c", null))
    }

    @Test fun seedDownChip_resetClearsSeed() {
        val a = ToolbarSlideAnnouncer()
        a.seed(1)
        a.reset()
        assertEquals("b", a.onMove(false, false, 1, "b", null))
    }

    @Test fun moveInRow_chipChange_announcesNewChip() {
        val a = ToolbarSlideAnnouncer()
        assertEquals("撤销", a.onMove(leftDown = false, leftUp = false, chipIndex = 0, chipName = "撤销", underFingerName = null))
        assertEquals("表情", a.onMove(leftDown = false, leftUp = false, chipIndex = 1, chipName = "表情", underFingerName = null))
    }

    @Test fun moveInRow_sameChip_noRepeat() {
        val a = ToolbarSlideAnnouncer()
        assertEquals("撤销", a.onMove(leftDown = false, leftUp = false, chipIndex = 0, chipName = "撤销", underFingerName = null))
        assertNull(a.onMove(leftDown = false, leftUp = false, chipIndex = 0, chipName = "撤销", underFingerName = null))
    }

    @Test fun moveInRow_gap_isSilent() {
        val a = ToolbarSlideAnnouncer()
        assertEquals("撤销", a.onMove(leftDown = false, leftUp = false, chipIndex = 0, chipName = "撤销", underFingerName = null))
        // 缝隙（不在芯片上）：保持，不报
        assertNull(a.onMove(leftDown = false, leftUp = false, chipIndex = -1, chipName = null, underFingerName = null))
    }

    @Test fun moveAboveRow_isSilent() {
        val a = ToolbarSlideAnnouncer()
        assertNull(a.onMove(leftDown = false, leftUp = true, chipIndex = -1, chipName = null, underFingerName = null))
    }

    // 0.7.52：离行清芯片记忆——滑出下沿再滑回同一颗芯片，重报名字
    // （旧代码 lastAnnouncedIndex 不清，滑回同一颗不报）。
    @Test fun moveBackIntoRowAfterLeaving_reannouncesSameChip() {
        val a = ToolbarSlideAnnouncer()
        assertEquals("撤销", a.onMove(leftDown = false, leftUp = false, chipIndex = 0, chipName = "撤销", underFingerName = null))
        assertEquals("abc", a.onMove(leftDown = true, leftUp = false, chipIndex = -1, chipName = null, underFingerName = "abc"))
        assertEquals("撤销", a.onMove(leftDown = false, leftUp = false, chipIndex = 0, chipName = "撤销", underFingerName = null))
    }

    @Test fun reset_clearsMemory() {
        val a = ToolbarSlideAnnouncer()
        assertEquals("撤销", a.onMove(leftDown = false, leftUp = false, chipIndex = 0, chipName = "撤销", underFingerName = null))
        a.reset()
        assertEquals("撤销", a.onMove(leftDown = false, leftUp = false, chipIndex = 0, chipName = "撤销", underFingerName = null))
    }
}
