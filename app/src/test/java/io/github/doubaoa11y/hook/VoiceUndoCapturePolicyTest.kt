package io.github.doubaoa11y.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceUndoCapturePolicyTest {
    @Test fun captureOnFinalSettledNotOnlyRecordingStop() {
        assertTrue(VoiceUndoCapturePolicy.shouldCapture(VoiceUndoCapturePolicy.Event.FINAL_SETTLED, recording = false))
        assertTrue(VoiceUndoCapturePolicy.shouldCapture(VoiceUndoCapturePolicy.Event.BUFFER_FLUSHED, recording = false))
        assertTrue(VoiceUndoCapturePolicy.shouldCapture(VoiceUndoCapturePolicy.Event.COMMIT_WRITTEN, recording = false))
        assertFalse(VoiceUndoCapturePolicy.shouldCapture(VoiceUndoCapturePolicy.Event.COMMIT_WRITTEN, recording = true))
    }

    @Test fun voiceCommitAfterStopCaptureStillRecordedByFinalCapture() {
        UndoHistory.clear()
        // ours.8 timeline: stop+500ms snapshot is still pre-voice text.
        assertFalse(UndoHistory.recordChange(UndoHistory.HistoryChange("", -1, -1, "", -1, -1, false)))
        // Final commit lands without onUpdateSelection; final-settled capture sees it.
        assertTrue(UndoHistory.recordChange(UndoHistory.HistoryChange("", -1, -1, "你好世界", -1, -1, false)))
        FakeApplier.ops.clear()
        val out = UndoHistory.undo(FakeApplier(), composing = false, textLengthUtf16 = 4) {}
        assertTrue(out is UndoHistory.Outcome.Executed)
        assertEquals(listOf("sel:4:4", "before:4"), FakeApplier.ops)
        UndoHistory.clear()
    }

    private class FakeApplier : UndoHistory.UndoApplier {
        override fun setSelection(start: Int, end: Int): Boolean { ops.add("sel:$start:$end"); return true }
        override fun deleteBefore(codePoints: Int): Boolean { ops.add("before:$codePoints"); return true }
        override fun deleteAfter(codePoints: Int): Boolean { ops.add("after:$codePoints"); return true }
        override fun commit(text: String): Boolean { ops.add("commit:$text"); return true }
        companion object { val ops = mutableListOf<String>() }
    }
}
