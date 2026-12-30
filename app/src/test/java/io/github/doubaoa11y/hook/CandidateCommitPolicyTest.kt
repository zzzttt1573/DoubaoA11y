package io.github.doubaoa11y.hook

import org.junit.Assert.assertEquals
import org.junit.Test

class CandidateCommitPolicyTest {
    @Test fun normalPreRecordThenAsrAdoptsAsrInstance() {
        // Documented order: pre-record A starts at 100ms, ASR B at 175ms.
        // B must become active so B stop clears recording/buffering.
        assertEquals(
            RecorderTrackPolicy.Start.ADOPT,
            RecorderTrackPolicy.decideStart(
                recording = true, sameInstance = false, activeStillRecording = true,
                asrEntered = true, preRecordPending = false,
            ),
        )
    }

    @Test fun latePreRecordAfterAsrEnteredIsIgnored() {
        assertEquals(
            RecorderTrackPolicy.Start.IGNORE_REENTRY,
            RecorderTrackPolicy.decideStart(
                recording = true, sameInstance = false, activeStillRecording = true,
                asrEntered = true, preRecordPending = true,
            ),
        )
    }

    @Test fun manualInputAlwaysEndsBuffering() {
        assertEquals(true, RecorderTrackPolicy.shouldEndBufferingOnManualInput(buffering = true, recording = true))
        assertEquals(true, RecorderTrackPolicy.shouldEndBufferingOnManualInput(buffering = true, recording = false))
        assertEquals(false, RecorderTrackPolicy.shouldEndBufferingOnManualInput(buffering = false, recording = true))
    }

    @Test fun residualSnapshotBeforeCommitIsKept() {
        // Partial commit: residual pinyin snapshot arrives, then commitText.
        assertEquals(true, CandidateCommitPolicy.keepResidual(
            pinyin = "hao", prevPinyin = "nihao", snapshotAgeMs = 120, dispatched = true,
        ))
        assertEquals(true, CandidateCommitPolicy.keepResidual(
            pinyin = "hao", prevPinyin = "nihao", snapshotAgeMs = 120, dispatched = false,
        ))
        // Full commit: pinyin unchanged at commit time, must clear.
        assertEquals(false, CandidateCommitPolicy.keepResidual(
            pinyin = "nihao", prevPinyin = "nihao", snapshotAgeMs = 120, dispatched = true,
        ))
        assertEquals(false, CandidateCommitPolicy.keepResidual(
            pinyin = "", prevPinyin = "nihao", snapshotAgeMs = 120, dispatched = true,
        ))
        assertEquals(false, CandidateCommitPolicy.keepResidual(
            pinyin = "hao", prevPinyin = "nihao", snapshotAgeMs = 5000, dispatched = true,
        ))
    }

    @Test fun selectionLostRecoversInsteadOfHardFail() {
        assertEquals(true, CandidateCommitPolicy.recoverSelectionLost(selectionLost = true, hasCandidates = true))
        assertEquals(false, CandidateCommitPolicy.recoverSelectionLost(selectionLost = true, hasCandidates = false))
        assertEquals(false, CandidateCommitPolicy.recoverSelectionLost(selectionLost = false, hasCandidates = true))
    }

    @Test fun duplicateWordUsesExactPositionRoute() {
        assertEquals(
            CandidateCommitPolicy.Route.EXACT_POSITION,
            CandidateCommitPolicy.route(wordCount = 2, rawPosition = -1, hostPosition = 3),
        )
        assertEquals(
            CandidateCommitPolicy.Route.BOUND,
            CandidateCommitPolicy.route(wordCount = 1, rawPosition = 0, hostPosition = 0),
        )
        assertEquals(
            CandidateCommitPolicy.Route.EXACT_POSITION,
            CandidateCommitPolicy.route(wordCount = 1, rawPosition = -1, hostPosition = 2),
        )
    }

    @Test fun candidateCommitDispatchesTouchToInnerViewNotWrapperPerformClick() {
        // 1.5.13 wrapper OnClickListener (lm.g) guards on accessibility-focus
        // state the module never grants; official click path (views.f) instead
        // dispatchTouchEvent DOWN/UP to the inner candidate view.
        assertEquals(
            CandidateCommitPolicy.Dispatch.TOUCH_INNER,
            CandidateCommitPolicy.dispatch(hasInnerChild = true, wrapperClickable = true),
        )
        assertEquals(
            CandidateCommitPolicy.Dispatch.TOUCH_ITEM,
            CandidateCommitPolicy.dispatch(hasInnerChild = false, wrapperClickable = true),
        )
        assertEquals(
            CandidateCommitPolicy.Dispatch.TOUCH_ITEM,
            CandidateCommitPolicy.dispatch(hasInnerChild = false, wrapperClickable = false),
        )
    }

    @Test fun touchedCommitAcceptsWordStillPresentAfterSnapshotChange() {
        assertEquals(true, CandidateCommitPolicy.acceptTouched(
            editorSame = true, snapshotSame = false, wordPresent = true,
        ))
        assertEquals(false, CandidateCommitPolicy.acceptTouched(
            editorSame = true, snapshotSame = false, wordPresent = false,
        ))
        assertEquals(false, CandidateCommitPolicy.acceptTouched(
            editorSame = false, snapshotSame = true, wordPresent = true,
        ))
    }
}
