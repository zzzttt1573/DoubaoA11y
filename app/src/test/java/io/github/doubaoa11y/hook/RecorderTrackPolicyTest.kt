package io.github.doubaoa11y.hook

import org.junit.Assert.assertEquals
import org.junit.Test

class RecorderTrackPolicyTest {
    @Test fun latePreRecordStartDoesNotOverwriteActiveAsr() {
        // ASR instance B recording; leaked pre-record A starts late.
        assertEquals(
            RecorderTrackPolicy.Start.IGNORE_REENTRY,
            RecorderTrackPolicy.decideStart(
                recording = true, sameInstance = false, activeStillRecording = true,
                asrEntered = true, preRecordPending = true,
            ),
        )
    }

    @Test fun startAfterActiveDiedAdoptsNewInstance() {
        assertEquals(
            RecorderTrackPolicy.Start.ADOPT,
            RecorderTrackPolicy.decideStart(recording = true, sameInstance = false, activeStillRecording = false),
        )
        assertEquals(
            RecorderTrackPolicy.Start.ADOPT,
            RecorderTrackPolicy.decideStart(recording = false, sameInstance = false, activeStillRecording = false),
        )
    }

    @Test fun staleStopClearsWhenActiveAlreadyDead() {
        // B stop arrives but active pointer was overwritten by leaked A which never stops:
        // active state check says not recording, so the stale recording flag must clear.
        assertEquals(
            RecorderTrackPolicy.Stop.CLEAR,
            RecorderTrackPolicy.decideStop(recording = true, sameInstance = false, activeStillRecording = false),
        )
    }

    @Test fun oldInstanceStopIgnoredWhileActiveStillRecording() {
        assertEquals(
            RecorderTrackPolicy.Stop.IGNORE,
            RecorderTrackPolicy.decideStop(recording = true, sameInstance = false, activeStillRecording = true),
        )
        assertEquals(
            RecorderTrackPolicy.Stop.CLEAR,
            RecorderTrackPolicy.decideStop(recording = true, sameInstance = true, activeStillRecording = false),
        )
    }

    @Test fun manualInputHealsStaleRecordingFlag() {
        assertEquals(true, RecorderTrackPolicy.shouldHealOnManualInput(recording = true, activeStillRecording = false))
        assertEquals(false, RecorderTrackPolicy.shouldHealOnManualInput(recording = true, activeStillRecording = true))
        assertEquals(false, RecorderTrackPolicy.shouldHealOnManualInput(recording = false, activeStillRecording = false))
    }
}
