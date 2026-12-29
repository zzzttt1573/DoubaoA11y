package io.github.doubaoa11y.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 切换上半屏模式门控（复合版段3）：录音中/面板开时拒绝并播报。 */
class SwitchFlipPolicyTest {

    @Test
    fun decide_allClear_allow() {
        assertTrue(SwitchFlipPolicy.decide(recording = false, modulePanelOpen = false)
            is SwitchFlipPolicy.Decision.Allow)
    }

    @Test
    fun decide_recording_refuse() {
        val d = SwitchFlipPolicy.decide(recording = true, modulePanelOpen = false)
        assertTrue(d is SwitchFlipPolicy.Decision.Refuse)
        assertEquals("录音结束后再切换", (d as SwitchFlipPolicy.Decision.Refuse).refusalText)
    }

    @Test
    fun decide_panelOpen_refuse() {
        val d = SwitchFlipPolicy.decide(recording = false, modulePanelOpen = true)
        assertTrue(d is SwitchFlipPolicy.Decision.Refuse)
        assertEquals("先关闭面板", (d as SwitchFlipPolicy.Decision.Refuse).refusalText)
    }

    @Test
    fun decide_recordingWinsOverPanel() {
        val d = SwitchFlipPolicy.decide(recording = true, modulePanelOpen = true)
        assertEquals("recording", (d as SwitchFlipPolicy.Decision.Refuse).reason)
    }
}
