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
}
