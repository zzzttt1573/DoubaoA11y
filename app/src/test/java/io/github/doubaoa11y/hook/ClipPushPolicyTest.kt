package io.github.doubaoa11y.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TX4 剪贴板同步纯逻辑测试（移植自我方 fork ClipPushPolicyTest，适配：
 * 新增开关门控、Outcome 并入 ClipPushPolicy 不搬探针件）。
 * binder transact 本身无单测宿主（见 TatansBridge.sendClipPush），
 * 真机判据见施工报告。记账行绝不含文本内容本身，只记长度。
 */
class ClipPushPolicyTest {

    // ---- 开关门控（上游复合版新增：默认关，关时不推） ----

    @Test
    fun decide_disabled_skipsEvenWithTextAndBridge() {
        assertEquals(
            ClipPushPolicy.Decision.SkipDisabled,
            ClipPushPolicy.decide(false, true, "你好", null)
        )
    }

    @Test
    fun decide_disabled_winsOverBridgeDown() {
        assertEquals(
            ClipPushPolicy.Decision.SkipDisabled,
            ClipPushPolicy.decide(false, false, "你好", null)
        )
    }

    @Test
    fun skipLabel_disabled() {
        assertEquals("开关关", ClipPushPolicy.skipLabel(ClipPushPolicy.Decision.SkipDisabled))
    }

    // ---- 桥/文本门控 ----

    @Test
    fun decide_bridgeDown_skipsEvenWithText() {
        assertEquals(
            ClipPushPolicy.Decision.SkipBridgeDown,
            ClipPushPolicy.decide(true, false, "你好", null)
        )
    }

    @Test
    fun decide_bridgeDown_winsOverEmpty() {
        assertEquals(
            ClipPushPolicy.Decision.SkipBridgeDown,
            ClipPushPolicy.decide(true, false, null, null)
        )
    }

    @Test
    fun decide_nullText_skipsNoText() {
        assertEquals(
            ClipPushPolicy.Decision.SkipNoText,
            ClipPushPolicy.decide(true, true, null, null)
        )
    }

    @Test
    fun decide_emptyText_skipsNoText() {
        assertEquals(
            ClipPushPolicy.Decision.SkipNoText,
            ClipPushPolicy.decide(true, true, "", null)
        )
    }

    @Test
    fun decide_sameAsLast_skips() {
        assertEquals(
            ClipPushPolicy.Decision.SkipSameAsLast,
            ClipPushPolicy.decide(true, true, "你好", "你好")
        )
    }

    @Test
    fun decide_differentFromLast_pushes() {
        assertEquals(
            ClipPushPolicy.Decision.Push,
            ClipPushPolicy.decide(true, true, "你好世界", "你好")
        )
    }

    @Test
    fun decide_firstPushAfterPrime_pushes() {
        assertEquals(
            ClipPushPolicy.Decision.Push,
            ClipPushPolicy.decide(true, true, "新内容", null)
        )
    }

    // ---- 跳过标签 ----

    @Test
    fun skipLabel_bridgeDown() {
        assertEquals("桥没连", ClipPushPolicy.skipLabel(ClipPushPolicy.Decision.SkipBridgeDown))
    }

    @Test
    fun skipLabel_noText() {
        assertEquals("读不到", ClipPushPolicy.skipLabel(ClipPushPolicy.Decision.SkipNoText))
    }

    @Test
    fun skipLabel_sameAsLast() {
        assertEquals("与上次相同", ClipPushPolicy.skipLabel(ClipPushPolicy.Decision.SkipSameAsLast))
    }

    // ---- 发送结果分类（原 ClipProbePolicy.classify，只留正式推需要的半部） ----

    @Test
    fun classify_notConnected_winsOverError() {
        assertEquals(
            ClipPushPolicy.Outcome.NotConnected,
            ClipPushPolicy.classify(false, false, "DeadObjectException")
        )
    }

    @Test
    fun classify_error_winsOverTransactFalse() {
        val outcome = ClipPushPolicy.classify(true, false, "DeadObjectException")
        assertTrue(outcome is ClipPushPolicy.Outcome.Error)
        assertEquals("DeadObjectException", (outcome as ClipPushPolicy.Outcome.Error).kind)
    }

    @Test
    fun classify_transactFalse_rejected() {
        assertEquals(
            ClipPushPolicy.Outcome.Rejected,
            ClipPushPolicy.classify(true, false, null)
        )
    }

    @Test
    fun classify_transactTrue_sent() {
        assertEquals(
            ClipPushPolicy.Outcome.Sent,
            ClipPushPolicy.classify(true, true, null)
        )
    }

    // ---- 发送结果标签 ----

    @Test
    fun resultLabel_sent() {
        assertEquals("已发出", ClipPushPolicy.resultLabel(ClipPushPolicy.Outcome.Sent))
    }

    @Test
    fun resultLabel_notConnected() {
        assertEquals("桥没连", ClipPushPolicy.resultLabel(ClipPushPolicy.Outcome.NotConnected))
    }

    @Test
    fun resultLabel_rejected() {
        assertEquals("未接受", ClipPushPolicy.resultLabel(ClipPushPolicy.Outcome.Rejected))
    }

    @Test
    fun resultLabel_errorIncludesKind() {
        assertEquals(
            "失败(TransactionTooLargeException)",
            ClipPushPolicy.resultLabel(ClipPushPolicy.Outcome.Error("TransactionTooLargeException"))
        )
    }

    // ---- 记账行 ----

    @Test
    fun pushLine_format() {
        assertEquals(
            "TX4 push len=4 bridgeBefore=true bridgeAfter=true result=已发出",
            ClipPushPolicy.pushLine(4, "已发出", true, true)
        )
    }

    @Test
    fun pushLine_neverContainsText() {
        val secret = "秘密文本ABC"
        val line = ClipPushPolicy.pushLine(secret.length, "已发出", true, false)
        assertTrue(line.contains("len=${secret.length}"))
        assertFalse(line.contains("秘密"))
        assertFalse(line.contains("ABC"))
    }

    // ---- 一次性基线：基线只挡注册时那一次 ----

    @Test
    fun decide_baselineSame_skipsOnce() {
        assertEquals(
            ClipPushPolicy.Decision.SkipBaseline,
            ClipPushPolicy.decide(true, true, "旧文本", "其它", baseline = "旧文本")
        )
    }

    @Test
    fun decide_baselineDifferent_pushes() {
        assertEquals(
            ClipPushPolicy.Decision.Push,
            ClipPushPolicy.decide(true, true, "新文本", "其它", baseline = "旧文本")
        )
    }

    @Test
    fun decide_sameAsLast_winsOverBaseline() {
        assertEquals(
            ClipPushPolicy.Decision.SkipSameAsLast,
            ClipPushPolicy.decide(true, true, "旧文本", "旧文本", baseline = "旧文本")
        )
    }

    @Test
    fun decide_bridgeDown_winsOverBaseline() {
        assertEquals(
            ClipPushPolicy.Decision.SkipBridgeDown,
            ClipPushPolicy.decide(true, false, "旧文本", null, baseline = "旧文本")
        )
    }

    @Test
    fun skipLabel_baseline() {
        assertEquals("与基线相同", ClipPushPolicy.skipLabel(ClipPushPolicy.Decision.SkipBaseline))
    }
}
