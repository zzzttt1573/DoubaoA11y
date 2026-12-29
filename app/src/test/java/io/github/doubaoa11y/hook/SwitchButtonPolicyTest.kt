package io.github.doubaoa11y.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 整行宿主纯逻辑（复合版段3）：decor 子 View 单宿主，
 * 行底贴键盘顶边；录音中整行不隐藏（定死，语音芯片要能停录）；
 * 模块面板开时藏行；切换芯片标签取目标状态语义。
 */
class SwitchButtonPolicyTest {

    private val p = SwitchButtonPolicy

    @Test
    fun shouldShow_keyboardVisibleAndRowOnAndNoPanel() {
        assertTrue(p.shouldShow(keyboardVisible = true, rowOn = true, modulePanelOpen = false))
    }

    @Test
    fun shouldShow_keyboardHidden_hides() {
        assertFalse(p.shouldShow(keyboardVisible = false, rowOn = true, modulePanelOpen = false))
    }

    @Test
    fun shouldShow_rowSwitchOff_hides() {
        assertFalse(p.shouldShow(keyboardVisible = true, rowOn = false, modulePanelOpen = false))
    }

    @Test
    fun shouldShow_modulePanelOpen_hides() {
        assertFalse(p.shouldShow(keyboardVisible = true, rowOn = true, modulePanelOpen = true))
    }

    @Test
    fun label_targetStateSemantics() {
        // 当前上半屏始终 → 芯片读将要切到的「仅候选」，反之读「始终」
        assertEquals("上半屏仅候选", p.label(upperAlways = true))
        assertEquals("上半屏始终", p.label(upperAlways = false))
    }

    @Test
    fun rowTopMargin_rowBottomTouchesKeyboardTop() {
        assertEquals(1000 - 144, p.rowTopMargin(keyboardTopInWindow = 1000, rowHeight = 144))
        assertEquals(0, p.rowTopMargin(keyboardTopInWindow = 144, rowHeight = 144))
    }

    @Test
    fun rowTopMargin_noRoomOrUnknown_returnsNull() {
        assertNull(p.rowTopMargin(keyboardTopInWindow = 100, rowHeight = 144))
        assertNull(p.rowTopMargin(keyboardTopInWindow = 0, rowHeight = 144))
        assertNull(p.rowTopMargin(keyboardTopInWindow = 1000, rowHeight = 0))
    }

    @Test
    fun anchorTop_barAboveInput_rowAboveNativeBar() {
        // 原生候选/工具栏带若在 InputView 之上，整行锚到带顶之上，
        // 不许压住原生工具栏（ours.8 两行共存）
        assertEquals(900, p.anchorTop(inputTop = 1000, barTop = 900))
        assertEquals(1000, p.anchorTop(inputTop = 1000, barTop = 1000))
        assertEquals(1000, p.anchorTop(inputTop = 1000, barTop = 1100))
        assertEquals(1000, p.anchorTop(inputTop = 1000, barTop = null))
        assertEquals(900, p.anchorTop(inputTop = null, barTop = 900))
        assertNull(p.anchorTop(inputTop = null, barTop = null))
    }

    @Test
    fun chipSizeConstants_matchForkCalibration() {
        assertEquals(48, p.BUTTON_HEIGHT_DP)
        assertEquals(8, p.BUTTON_PADDING_X_DP)
        assertEquals(11f, p.BUTTON_TEXT_SP)
    }
}
