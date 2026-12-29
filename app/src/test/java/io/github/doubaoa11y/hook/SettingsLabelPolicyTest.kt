package io.github.doubaoa11y.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsLabelPolicyTest {
    @Test fun titlePicksFirstNonBlankTrimmed() {
        assertEquals("智能标点", SettingsLabelPolicy.titleOf(listOf(null, "  ", " 智能标点 ", "x")))
        assertNull(SettingsLabelPolicy.titleOf(listOf(null, " ")))
    }

    @Test fun switchAndRadioStates() {
        assertEquals("已开启", SettingsLabelPolicy.switchState(true))
        assertEquals("已关闭", SettingsLabelPolicy.switchState(false))
        assertEquals("已选中", SettingsLabelPolicy.checkState(true, radio = true))
        assertEquals("未选中", SettingsLabelPolicy.checkState(false, radio = true))
        assertEquals("已勾选", SettingsLabelPolicy.checkState(true, radio = false))
    }

    @Test fun clickableRowNeedsLabelOnlyWhenUnnamed() {
        assertTrue(SettingsLabelPolicy.needsRowLabel(clickable = true, ownText = null, contentDescription = null, descendantText = "语音输入"))
        assertFalse(SettingsLabelPolicy.needsRowLabel(clickable = true, ownText = "语音输入", contentDescription = null, descendantText = "语音输入"))
        assertFalse(SettingsLabelPolicy.needsRowLabel(clickable = true, ownText = null, contentDescription = "已有", descendantText = "语音输入"))
        assertFalse(SettingsLabelPolicy.needsRowLabel(clickable = false, ownText = null, contentDescription = null, descendantText = "语音输入"))
        assertFalse(SettingsLabelPolicy.needsRowLabel(clickable = true, ownText = null, contentDescription = null, descendantText = null))
    }

    @Test fun groupLabelPrefixesSectionTitle() {
        assertEquals("口水词去除，保留原文", SettingsLabelPolicy.groupLabel("口水词去除", "保留原文"))
        assertEquals("保留原文", SettingsLabelPolicy.groupLabel(null, "保留原文"))
        assertEquals("保留原文", SettingsLabelPolicy.groupLabel("保留原文", "保留原文"))
        assertNull(SettingsLabelPolicy.groupLabel("口水词去除", " "))
    }

    @Test fun containerWithClickableChildrenNotLabeledAsRow() {
        assertFalse(SettingsLabelPolicy.isLeafRow(clickableDescendantCount = 3, hasToggle = false))
        assertTrue(SettingsLabelPolicy.isLeafRow(clickableDescendantCount = 0, hasToggle = false))
        assertTrue(SettingsLabelPolicy.isLeafRow(clickableDescendantCount = 1, hasToggle = true))
    }

    @Test fun officialBoundRowsAreNotRelabeled() {
        assertFalse(SettingsLabelPolicy.shouldAttachName(hasOfficialBinding = true))
        assertTrue(SettingsLabelPolicy.shouldAttachName(hasOfficialBinding = false))
    }

    @Test fun announceTextUnified() {
        assertEquals("输入预测，已开启", SettingsLabelPolicy.switchAnnounce("输入预测", true))
        assertEquals("输入预测，已关闭", SettingsLabelPolicy.switchAnnounce("输入预测", false))
        assertEquals("口水词去除，保留原文，已选中", SettingsLabelPolicy.checkAnnounce("口水词去除，保留原文", true, radio = true))
        assertEquals("某选项，未勾选", SettingsLabelPolicy.checkAnnounce("某选项", false, radio = false))
    }
}
