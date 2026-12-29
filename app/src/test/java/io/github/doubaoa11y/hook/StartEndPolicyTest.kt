package io.github.doubaoa11y.hook

import org.junit.Assert.assertEquals
import org.junit.Test

class StartEndPolicyTest {
    @Test fun atEndJumpsToStart() {
        val r = StartEndPolicy.decide(caret = 10, totalLen = 10)
        assertEquals(0, r.target)
        assertEquals("开头，共10个字", r.announce)
    }

    @Test fun notAtEndJumpsToEnd() {
        val r = StartEndPolicy.decide(caret = 0, totalLen = 10)
        assertEquals(10, r.target)
        assertEquals("结尾，共10个字", r.announce)
        val mid = StartEndPolicy.decide(caret = 5, totalLen = 10)
        assertEquals(10, mid.target)
    }

    @Test fun incompleteSnapshotBareAnnounce() {
        val r = StartEndPolicy.decide(caret = 10, totalLen = 10, complete = false)
        assertEquals(0, r.target)
        assertEquals("开头", r.announce)
    }
}
