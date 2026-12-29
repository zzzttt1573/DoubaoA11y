package io.github.doubaoa11y.hook

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 芯片身份判定（复合版段3）：工具芯片与切换芯片都是工具栏芯片。 */
class SwitchToolbarTest {

    @Test
    fun isToolbarChipTag_toolAndSwitchTags() {
        assertTrue(SwitchToolbar.isToolbarChipTag(SwitchToolbar.TAG_TOOLBAR_CHIP))
        assertTrue(SwitchToolbar.isToolbarChipTag(SwitchToolbar.TAG_SWITCH))
    }

    @Test
    fun isToolbarChipTag_otherAndNull() {
        assertFalse(SwitchToolbar.isToolbarChipTag("somethingElse"))
        assertFalse(SwitchToolbar.isToolbarChipTag(null))
        assertFalse(SwitchToolbar.isToolbarChipTag(42))
    }
}
