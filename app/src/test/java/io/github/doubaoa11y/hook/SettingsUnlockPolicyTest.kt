package io.github.doubaoa11y.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsUnlockPolicyTest {
    @Test fun unsupportedSuffixStrippedFromLabel() {
        assertEquals(
            "词库管理",
            SettingsUnlockPolicy.unlockLabel("lexicon_management_list_item", "词库管理，暂不支持设置", null),
        )
        assertEquals(
            "手写键盘",
            SettingsUnlockPolicy.unlockLabel(null, "手写键盘，暂不支持设置", null),
        )
        assertEquals(
            "账号",
            SettingsUnlockPolicy.unlockLabel("iv_right", "账号，暂不支持设置", null),
        )
    }

    @Test fun knownRowIdFallsBackToRowTitle() {
        assertEquals(
            "智能联想",
            SettingsUnlockPolicy.unlockLabel("intelligent_association_list_item", null, "智能联想"),
        )
        assertEquals(
            "桌面版",
            SettingsUnlockPolicy.unlockLabel("desktop_list_item", "", " 桌面版 "),
        )
    }

    @Test fun guideBannerStaysHidden() {
        assertNull(
            SettingsUnlockPolicy.unlockLabel("settings_guide_banner", "引导，暂不支持设置", "引导"),
        )
        assertFalse(SettingsUnlockPolicy.isUnlockId("settings_guide_banner"))
    }

    @Test fun disabledSuffixStrippedFromLabel() {
        assertEquals(
            "词库管理",
            SettingsUnlockPolicy.unlockLabel("lexicon_management_list_item", "词库管理，已停用", null),
        )
        assertEquals(
            "手写键盘",
            SettingsUnlockPolicy.unlockLabel(null, "手写键盘，已停用", null),
        )
    }

    @Test fun unrelatedRowsUntouched() {
        assertNull(SettingsUnlockPolicy.unlockLabel("some_switch_row", "语音输入", "语音输入"))
        assertNull(SettingsUnlockPolicy.unlockLabel(null, null, "语音输入"))
        assertTrue(SettingsUnlockPolicy.isUnlockId("super_transfer_list_item"))
        assertTrue(SettingsUnlockPolicy.isUnlockId("help_and_tips_view"))
        assertTrue(SettingsUnlockPolicy.isUnlockId("user_feedback_list_item"))
    }

    @Test fun navRowReportsNoState() {
        // 导航行：隐藏开关不计入可见 toggle，行内无可点子项
        assertEquals(
            SettingsUnlockPolicy.Kind.NAV,
            SettingsUnlockPolicy.classify(visibleToggleCount = 0, clickableDescendantCount = 0),
        )
        assertFalse(SettingsUnlockPolicy.reportsState(SettingsUnlockPolicy.Kind.NAV))
    }

    @Test fun switchRowReportsRealState() {
        assertEquals(
            SettingsUnlockPolicy.Kind.SWITCH,
            SettingsUnlockPolicy.classify(visibleToggleCount = 1, clickableDescendantCount = 1),
        )
        assertTrue(SettingsUnlockPolicy.reportsState(SettingsUnlockPolicy.Kind.SWITCH))
    }

    @Test fun containerRowReportsNoState() {
        // 联想栏卡：1 个总开关 + 三档选项多个可点子项
        assertEquals(
            SettingsUnlockPolicy.Kind.CONTAINER,
            SettingsUnlockPolicy.classify(visibleToggleCount = 1, clickableDescendantCount = 4),
        )
        assertEquals(
            SettingsUnlockPolicy.Kind.CONTAINER,
            SettingsUnlockPolicy.classify(visibleToggleCount = 2, clickableDescendantCount = 2),
        )
        assertFalse(SettingsUnlockPolicy.reportsState(SettingsUnlockPolicy.Kind.CONTAINER))
    }

    @Test fun unlockAnnounceUsesRealValue() {
        assertEquals("短信权限，已开启", SettingsUnlockPolicy.announceText("短信权限", true, isSwitch = true))
        assertEquals("短信权限，已关闭", SettingsUnlockPolicy.announceText("短信权限", false, isSwitch = true))
        assertEquals(
            "发送后联想，已关闭（智能联想未开启）",
            SettingsUnlockPolicy.announceText("发送后联想", false, isSwitch = true, suppressedNote = "智能联想未开启"),
        )
    }

    @Test fun subpageUnlockIdsKnown() {
        assertTrue(SettingsUnlockPolicy.isUnlockId("intelligent_association_item"))
        assertTrue(SettingsUnlockPolicy.isUnlockId("bar_entries_card"))
        assertTrue(SettingsUnlockPolicy.isUnlockId("send_association_item"))
        assertTrue(SettingsUnlockPolicy.isUnlockId("enable_letter_digit_space"))
        assertTrue(SettingsUnlockPolicy.isUnlockId("enable_double_click_space"))
    }
}
