package io.github.doubaoa11y.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UndoRecorderPolicyTest {
    @Test fun voiceBufferComposingThenFinishSameTextRecords() {
        // voiceBuffer on: flush writes composing text, baseline advances with comp range.
        assertFalse(UndoRecorderPolicy.shouldForward("", -1, -1, "你好世界", 0, 4))
        // finishComposingText: same text, comp gone. Same-text early return killed this (ours.11).
        assertTrue(UndoRecorderPolicy.shouldForward("你好世界", 0, 4, "你好世界", -1, -1))
        UndoHistory.clear()
        assertTrue(
            UndoHistory.recordChange(
                UndoHistory.HistoryChange("你好世界", 0, 4, "你好世界", -1, -1, false)
            )
        )
        val ops = mutableListOf<String>()
        val applier = object : UndoHistory.UndoApplier {
            override fun setSelection(start: Int, end: Int): Boolean { ops.add("sel:$start:$end"); return true }
            override fun deleteBefore(codePoints: Int): Boolean { ops.add("before:$codePoints"); return true }
            override fun deleteAfter(codePoints: Int): Boolean { ops.add("after:$codePoints"); return true }
            override fun commit(text: String): Boolean { ops.add("commit:$text"); return true }
        }
        val out = UndoHistory.undo(applier, composing = false, textLengthUtf16 = 4) {}
        assertTrue(out is UndoHistory.Outcome.Executed)
        assertEquals(listOf("sel:4:4", "before:4"), ops)
        UndoHistory.clear()
    }

    @Test fun captureUsesLastKnownComposingRange() {
        assertEquals(2 to 6, UndoRecorderPolicy.captureComp(2, 6))
        assertEquals(-1 to -1, UndoRecorderPolicy.captureComp(-1, -1))
        assertEquals(-1 to -1, UndoRecorderPolicy.captureComp(6, 6))
    }

    @Test fun pureSelectionMoveDoesNotForward() {
        assertFalse(UndoRecorderPolicy.shouldForward("你好", -1, -1, "你好", -1, -1))
    }
}
