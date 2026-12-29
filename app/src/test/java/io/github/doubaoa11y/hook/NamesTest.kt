package io.github.doubaoa11y.hook

import org.junit.Assert.assertEquals
import org.junit.Test

class NamesTest {
    @Test fun restoreTextToolbarButtonsNamed() {
        assertEquals("还原文字", Names.toolbarKeys["temp_restore_text"])
        assertEquals("还原文字", Names.toolbarKeys["temp_restore_text_round"])
    }

    @Test fun multiSelectEntryAndToolbarNamed() {
        assertEquals("多选", Names.viewIds["btn_select_clipboard"])
        assertEquals("多选", Names.viewIds["btn_select_common_phrase"])
        assertEquals("全选", Names.viewIds["clipboard_selection_all"])
        assertEquals("删除", Names.viewIds["clipboard_selection_delete"])
        assertEquals("完成", Names.viewIds["clipboard_selection_done"])
        assertEquals("全选", Names.viewIds["phrase_selection_all"])
        assertEquals("删除", Names.viewIds["phrase_selection_delete"])
        assertEquals("完成", Names.viewIds["phrase_selection_done"])
        assertEquals("置顶", Names.viewIds["phrase_selection_pin"])
        assertEquals("取消置顶", Names.viewIds["phrase_selection_unpin"])
    }
}
