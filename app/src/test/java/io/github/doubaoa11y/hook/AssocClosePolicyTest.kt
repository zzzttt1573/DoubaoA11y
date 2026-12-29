package io.github.doubaoa11y.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssocClosePolicyTest {
    @Test fun leftSegmentOnly() {
        assertTrue(AssocClosePolicy.isCloseSegment(0f, 1000))
        assertTrue(AssocClosePolicy.isCloseSegment(149f, 1000))
        assertFalse(AssocClosePolicy.isCloseSegment(150f, 1000))
        assertFalse(AssocClosePolicy.isCloseSegment(-1f, 1000))
        assertFalse(AssocClosePolicy.isCloseSegment(10f, 0))
    }

    @Test fun exactTitleAndCloseDesc() {
        assertTrue(AssocClosePolicy.isTitleText("超级联想"))
        assertFalse(AssocClosePolicy.isTitleText("超级联想 "))
        assertFalse(AssocClosePolicy.isTitleText("智能联想"))
        assertTrue(AssocClosePolicy.isCloseDesc("关闭超级联想"))
        assertFalse(AssocClosePolicy.isCloseDesc("关闭"))
        assertFalse(AssocClosePolicy.isCloseDesc(null))
    }

    @Test fun dismissShapeTwoAndThreeParams() {
        val reason =
            "com.bytedance.android.input.keyboard.superassociation.SuperAssociationCloseReason"
        assertEquals(
            2,
            AssocClosePolicy.chooseDismissArity(listOf(listOf("boolean", reason))),
        )
        assertEquals(
            3,
            AssocClosePolicy.chooseDismissArity(
                listOf(listOf("boolean", reason, "kotlin.jvm.functions.Function1")),
            ),
        )
    }

    @Test fun dismissShapeRejectsAmbiguousOrWrong() {
        val reason =
            "com.bytedance.android.input.keyboard.superassociation.SuperAssociationCloseReason"
        assertNull(AssocClosePolicy.chooseDismissArity(emptyList()))
        assertNull(
            AssocClosePolicy.chooseDismissArity(
                listOf(listOf("boolean", reason), listOf("boolean", reason)),
            ),
        )
        assertNull(
            AssocClosePolicy.chooseDismissArity(listOf(listOf("int", reason))),
        )
        assertNull(
            AssocClosePolicy.chooseDismissArity(
                listOf(listOf("boolean", "java.lang.String")),
            ),
        )
        assertNull(
            AssocClosePolicy.chooseDismissArity(
                listOf(listOf("boolean", reason, "java.lang.String")),
            ),
        )
    }
}
