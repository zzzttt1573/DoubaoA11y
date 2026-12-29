package io.github.doubaoa11y.hook

import io.github.doubaoa11y.ConfigSpec
import org.junit.Assert.assertEquals
import org.junit.Test

class PasteDockPolicyTest {
    @Test fun pasteSuccessWithTextReturnsToDefault() {
        assertEquals(
            PasteDockPolicy.Dock.MARK_TYPED,
            PasteDockPolicy.afterPasteSuccess(nowText = "粘进来的字"),
        )
    }

    @Test fun pasteSuccessLeavingEditorEmptyOnlyInvalidates() {
        assertEquals(
            PasteDockPolicy.Dock.INVALIDATE,
            PasteDockPolicy.afterPasteSuccess(nowText = ""),
        )
    }

    @Test fun markTypedStateDocksOnDefaultNotPaste() {
        val ids = listOf(
            ConfigSpec.ACT_DEFAULT, ConfigSpec.ACT_SELECT_ALL,
            ConfigSpec.ACT_PASTE, ConfigSpec.ACT_HIDE,
        )
        // markTyped 后 state.empty=false 且停靠项清空（previous=null）：
        // 初始落位必须是「跳到开头结尾」，不能再停在粘贴（双粘回归）。
        assertEquals(
            ConfigSpec.ACT_DEFAULT,
            EditorMenuState(empty = false, selected = false).current(ids, null),
        )
        // 对照：空框初始落位仍是粘贴。
        assertEquals(
            ConfigSpec.ACT_PASTE,
            EditorMenuState(empty = true, selected = false).current(ids, null),
        )
    }
}
