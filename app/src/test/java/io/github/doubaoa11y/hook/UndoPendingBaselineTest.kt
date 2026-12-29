package io.github.doubaoa11y.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * reset 后首快照基线裁决测试（0.7.40 首句修）：
 * TextDeleteObserver 含 Handler 跑不了单测，决策抽成纯逻辑
 * （PendingBaseline＋InputIdentityTracker），观察者只做薄接线。
 *
 * 状态机口径：
 * - 同框 reset 保留基线（当前为空时沿用已保留的——连续两次 reset 不丢）；
 * - 换框 reset 丢弃；首快照取一次（一次性），取后清空。
 * 身份口径：restarting 且（包名＋fieldId＋fieldName＋inputType）
 * 与上一次相同才算同框；首次会话无上一次，一律算换框。
 */
class UndoPendingBaselineTest {

    private fun old(text: String) = PendingBaseline.Old(text, -1, -1, false)

    // ---- PendingBaseline ----

    @Test
    fun reset_sameEditor_keepsPending() {
        val b = PendingBaseline()
        b.onReset(same = true, current = old("你好"))
        assertEquals(old("你好"), b.takeOld())
    }

    @Test
    fun reset_differentEditor_discards() {
        val b = PendingBaseline()
        b.onReset(same = true, current = old("你好"))
        b.onReset(same = false, current = old("世界"))
        assertNull(b.takeOld())
    }

    @Test
    fun takeOld_oneShot() {
        val b = PendingBaseline()
        b.onReset(same = true, current = old("你好"))
        assertEquals(old("你好"), b.takeOld())
        assertNull(b.takeOld())
    }

    @Test
    fun reset_sameEditor_nullCurrent_keepsPrevious() {
        // 连续两次同框 reset（键盘收起→换输入框），第二次基线已空，
        // 不得丢掉第一次保留的——首快照仍要对它记账
        val b = PendingBaseline()
        b.onReset(same = true, current = old("你好"))
        b.onReset(same = true, current = null)
        assertEquals(old("你好"), b.takeOld())
    }

    @Test
    fun reset_sameEditor_thenDifferent_discards() {
        val b = PendingBaseline()
        b.onReset(same = true, current = old("你好"))
        b.onReset(same = false, current = null)
        assertNull(b.takeOld())
    }

    @Test
    fun takeOld_withoutReset_null() {
        assertNull(PendingBaseline().takeOld())
    }

    @Test
    fun reset_differentEditor_noPending() {
        val b = PendingBaseline()
        b.onReset(same = false, current = old("你好"))
        assertNull(b.takeOld())
    }

    @Test
    fun reset_sameEditor_noCurrent_null() {
        // 同框但之前没有基线（首会话）：无旧可对，不记账
        val b = PendingBaseline()
        b.onReset(same = true, current = null)
        assertNull(b.takeOld())
    }

    @Test
    fun reset_sameEditor_keepsComposingRegion() {
        // 保留的基线带组词区：取回时原样带回，剥离由记录层做
        val b = PendingBaseline()
        val withComp = PendingBaseline.Old("ni", 0, 2, false)
        b.onReset(same = true, current = withComp)
        assertEquals(withComp, b.takeOld())
    }

    // ---- PendingBaseline.hasPending（0.7.41 会话立基线守卫） ----

    @Test
    fun hasPending_afterSameReset_true() {
        val b = PendingBaseline()
        b.onReset(same = true, current = old("你好"))
        assertTrue(b.hasPending())
    }

    @Test
    fun hasPending_afterTakeOld_false() {
        val b = PendingBaseline()
        b.onReset(same = true, current = old("你好"))
        b.takeOld()
        assertFalse(b.hasPending())
    }

    @Test
    fun hasPending_afterDifferentReset_false() {
        val b = PendingBaseline()
        b.onReset(same = true, current = old("你好"))
        b.onReset(same = false, current = null)
        assertFalse(b.hasPending())
    }

    @Test
    fun hasPending_sameResetNoCurrent_false() {
        // 同框 reset 但之前没有基线：无保留可守，立基线不被它挡
        assertFalse(PendingBaseline().apply { onReset(same = true, current = null) }.hasPending())
    }

    // ---- shouldPrimeBaseline（0.7.41 会话开始主动立基线决策） ----

    @Test
    fun prime_allClear_true() {
        assertTrue(shouldPrimeBaseline(baselineExists = false, hasPending = false, masterOn = true))
    }

    @Test
    fun prime_masterOff_false() {
        assertFalse(shouldPrimeBaseline(baselineExists = false, hasPending = false, masterOn = false))
    }

    @Test
    fun prime_baselineExists_false() {
        assertFalse(shouldPrimeBaseline(baselineExists = true, hasPending = false, masterOn = true))
    }

    @Test
    fun prime_hasPending_false() {
        // 有保留基线时不立——立基线的提取会把保留消费掉（首快照只立基线不记账），0.7.40 的同框补记就断了
        assertFalse(shouldPrimeBaseline(baselineExists = false, hasPending = true, masterOn = true))
    }

    // ---- InputIdentityTracker ----

    @Test
    fun identity_firstSession_notSame() {
        // 首次会话无上一次可比：一律算换框（无旧基线可对）
        val t = InputIdentityTracker()
        assertFalse(t.noteStart(InputIdentity("com.a", 1, "f", 1), restarting = true).same)
    }

    @Test
    fun identity_firstSession_reason() {
        val t = InputIdentityTracker()
        assertEquals("首会话无上一次", t.noteStart(InputIdentity("com.a", 1, "f", 1), restarting = true).reason)
    }

    @Test
    fun identity_restarting_sameIdentity_same() {
        val t = InputIdentityTracker()
        val id = InputIdentity("com.a", 1, "f", 1)
        t.noteStart(id, restarting = false)
        assertTrue(t.noteStart(id, restarting = true).same)
    }

    @Test
    fun identity_same_reason() {
        val t = InputIdentityTracker()
        val id = InputIdentity("com.a", 1, "f", 1)
        t.noteStart(id, restarting = false)
        assertEquals("同框", t.noteStart(id, restarting = true).reason)
    }

    @Test
    fun identity_restarting_differentField_notSame() {
        val t = InputIdentityTracker()
        t.noteStart(InputIdentity("com.a", 1, "f", 1), restarting = false)
        assertFalse(t.noteStart(InputIdentity("com.a", 2, "f", 1), restarting = true).same)
    }

    @Test
    fun identity_differentField_reason() {
        val t = InputIdentityTracker()
        t.noteStart(InputIdentity("com.a", 1, "f", 1), restarting = false)
        assertEquals("fieldId 1→2", t.noteStart(InputIdentity("com.a", 2, "f", 1), restarting = true).reason)
    }

    @Test
    fun identity_notRestarting_sameIdentity_notSame() {
        // 同一编辑框但 restarting 为假（新会话）：算换框，安全方向
        val t = InputIdentityTracker()
        val id = InputIdentity("com.a", 1, "f", 1)
        t.noteStart(id, restarting = false)
        assertFalse(t.noteStart(id, restarting = false).same)
    }

    @Test
    fun identity_notRestarting_reason() {
        val t = InputIdentityTracker()
        val id = InputIdentity("com.a", 1, "f", 1)
        t.noteStart(id, restarting = false)
        assertEquals("restarting=false", t.noteStart(id, restarting = false).reason)
    }

    @Test
    fun identity_restarting_differentPackage_notSame() {
        val t = InputIdentityTracker()
        t.noteStart(InputIdentity("com.a", 1, "f", 1), restarting = false)
        assertFalse(t.noteStart(InputIdentity("com.b", 1, "f", 1), restarting = true).same)
    }

    @Test
    fun identity_differentPackage_reason() {
        val t = InputIdentityTracker()
        t.noteStart(InputIdentity("com.a", 1, "f", 1), restarting = false)
        assertEquals("包名 com.a→com.b", t.noteStart(InputIdentity("com.b", 1, "f", 1), restarting = true).reason)
    }

    @Test
    fun identity_restarting_differentFieldName_notSame() {
        val t = InputIdentityTracker()
        t.noteStart(InputIdentity("com.a", 1, "f", 1), restarting = false)
        assertFalse(t.noteStart(InputIdentity("com.a", 1, "g", 1), restarting = true).same)
    }

    @Test
    fun identity_differentFieldName_reason() {
        val t = InputIdentityTracker()
        t.noteStart(InputIdentity("com.a", 1, "f", 1), restarting = false)
        assertEquals("fieldName f→g", t.noteStart(InputIdentity("com.a", 1, "g", 1), restarting = true).reason)
    }

    @Test
    fun identity_restarting_differentInputType_notSame() {
        val t = InputIdentityTracker()
        t.noteStart(InputIdentity("com.a", 1, "f", 1), restarting = false)
        assertFalse(t.noteStart(InputIdentity("com.a", 1, "f", 2), restarting = true).same)
    }

    @Test
    fun identity_differentInputType_reason() {
        val t = InputIdentityTracker()
        t.noteStart(InputIdentity("com.a", 1, "f", 1), restarting = false)
        assertEquals("inputType 1→2", t.noteStart(InputIdentity("com.a", 1, "f", 2), restarting = true).reason)
    }

    @Test
    fun identity_updatesLast() {
        val t = InputIdentityTracker()
        val a = InputIdentity("com.a", 1, "f", 1)
        val b = InputIdentity("com.a", 2, "f", 1)
        t.noteStart(a, restarting = false)
        assertFalse(t.noteStart(b, restarting = true).same)
        // 上一次已更新为 b：再来一次 b 即同框
        assertTrue(t.noteStart(b, restarting = true).same)
    }
}
