package io.github.doubaoa11y.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssocAnnouncePolicyTest {
    @Test fun arrivalOnlyWhenPositive() {
        assertEquals("超级联想 共 3 条", AssocAnnouncePolicy.arrivalText(3))
        assertNull(AssocAnnouncePolicy.arrivalText(0))
        assertNull(AssocAnnouncePolicy.arrivalText(-1))
    }

    @Test fun sourceMustBeSuperAssociation() {
        assertTrue(AssocAnnouncePolicy.isSuperAssocSource("super_association"))
        assertFalse(AssocAnnouncePolicy.isSuperAssocSource("clipboard"))
        assertFalse(AssocAnnouncePolicy.isSuperAssocSource(null))
        assertFalse(AssocAnnouncePolicy.isSuperAssocSource("super_association_extra"))
    }

    @Test fun confirmationNeedsPanelRequestAndMatch() {
        assertEquals(
            "已上屏：你好世界",
            AssocAnnouncePolicy.confirmationText("你好世界", true, "你好世界", 100L),
        )
        assertNull(AssocAnnouncePolicy.confirmationText("你好世界", false, "你好世界", 100L))
        assertNull(AssocAnnouncePolicy.confirmationText("你好世界", true, null, 100L))
        assertNull(AssocAnnouncePolicy.confirmationText("你好世界", true, "别的句子", 100L))
        assertNull(AssocAnnouncePolicy.confirmationText("  ", true, "  ", 100L))
    }

    @Test fun confirmationRequestExpires() {
        assertNull(
            AssocAnnouncePolicy.confirmationText(
                "你好", true, "你好", AssocAnnouncePolicy.REQUEST_WINDOW_MS + 1,
            ),
        )
        assertEquals(
            "已上屏：你好",
            AssocAnnouncePolicy.confirmationText(
                "你好", true, "你好", AssocAnnouncePolicy.REQUEST_WINDOW_MS,
            ),
        )
    }

    @Test fun confirmationClipsLongText() {
        val long = "字".repeat(60)
        val out = AssocAnnouncePolicy.confirmationText(long, true, long, 0L)!!
        assertTrue(out.startsWith("已上屏：" + "字".repeat(32) + "…"))
        assertTrue(out.endsWith("，共 60 字"))
    }
}
