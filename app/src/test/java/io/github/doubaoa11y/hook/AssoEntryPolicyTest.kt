package io.github.doubaoa11y.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 联想栏功能入口三选一正名白名单（0.6.3 乙项）：三档官方文本逐字
 * 命中才补名；近似名/缺省串/空一律拒绝（宁可不补、不可误标）。
 */
class AssoEntryPolicyTest {

    @Test
    fun officialLabels_pass() {
        assertEquals("语音", AssoEntryPolicy.labelFor("语音"))
        assertEquals("超级联想", AssoEntryPolicy.labelFor("超级联想"))
        assertEquals("语音 + 超级联想", AssoEntryPolicy.labelFor("语音 + 超级联想"))
        // 首尾空白容忍（trim 后命中）
        assertEquals("语音", AssoEntryPolicy.labelFor(" 语音 "))
    }

    @Test
    fun nonLabels_rejected() {
        // 用户实证读到的缺省串：绝不能被当作正名绑上去
        assertNull(AssoEntryPolicy.labelFor("样式一"))
        assertNull(AssoEntryPolicy.labelFor("样式二"))
        // 近似名：缺空格/多字/同义改写一律不认（官方文本逐字为准）
        assertNull(AssoEntryPolicy.labelFor("语音+超级联想"))
        assertNull(AssoEntryPolicy.labelFor("语音入口"))
        assertNull(AssoEntryPolicy.labelFor("两者组合"))
        assertNull(AssoEntryPolicy.labelFor(""))
        assertNull(AssoEntryPolicy.labelFor(null))
    }

    @Test
    fun stateText_mapping() {
        assertEquals("已选中", AssoEntryPolicy.stateText(true))
        assertEquals("未选中", AssoEntryPolicy.stateText(false))
    }
}
