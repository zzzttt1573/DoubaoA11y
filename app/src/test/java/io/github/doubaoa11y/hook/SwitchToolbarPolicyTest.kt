package io.github.doubaoa11y.hook

import io.github.doubaoa11y.ConfigSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 键盘上方工具栏整行纯逻辑（复合版段3）：功能池 77 项全集
 * （ACT 派生 58＋原生 Q 14＋额外 5，REDO ours.2 回池）、默认三项、
 * 存串解析、增删换位、换行布局。池表在 ConfigSpec 纯数据，
 * 本策略由它构建 Tool，设置页与 hook 共用一份表不漂移。
 */
class SwitchToolbarPolicyTest {

    private val p = SwitchToolbarPolicy

    @Test
    fun pool_has77ToolsWithUniqueKeysAndLabels() {
        assertEquals(77, p.POOL.size)
        assertEquals(77, p.POOL.map { it.key }.toSet().size)
        assertEquals(77, p.POOL.map { it.label }.toSet().size)
        assertEquals(77, ConfigSpec.TOOLBAR_ROW_TOOLS.size)
    }

    @Test
    fun pool_routeCounts_act58Native14Extra5() {
        val byRoute = p.POOL.groupBy { p.routeKind(it) }
        assertEquals(58, byRoute[SwitchToolbarPolicy.Route.ACT]?.size)
        assertEquals(14, byRoute[SwitchToolbarPolicy.Route.NATIVE]?.size)
        assertEquals(5, byRoute[SwitchToolbarPolicy.Route.EXTRA]?.size)
    }

    @Test
    fun pool_actToolsCoverAllNonEmptyActsExceptMergedThree() {
        val acts = p.POOL.filter { it.act != ConfigSpec.ACT_NONE }.map { it.act }.toSet()
        // 61 个非空 ACT 减合并掉的 READ_ALL / CLIPBOARD / PHRASES
        // （后两者作原生项的兜底 fallbackAct，不占池位）
        val merged = setOf(ConfigSpec.ACT_READ_ALL, ConfigSpec.ACT_CLIPBOARD, ConfigSpec.ACT_PHRASES)
        assertEquals((1..61).toSet() - merged, acts)
    }

    @Test
    fun pool_nativeKeysAreKnownToolbarKeys() {
        val natives = p.POOL.filter { it.nativeKey != null }
        assertEquals(14, natives.size)
        for (tool in natives) {
            assertTrue("${tool.key} 的原生键 ${tool.nativeKey} 不在 Names.toolbarKeys",
                tool.nativeKey in Names.toolbarKeys)
        }
    }

    @Test
    fun pool_clipboardAndPhraseNativeHaveActFallback() {
        assertEquals(ConfigSpec.ACT_CLIPBOARD, SwitchToolbarPolicy.Tool.fromKey("NATIVE_CLIPBOARD")?.fallbackAct)
        assertEquals(ConfigSpec.ACT_PHRASES, SwitchToolbarPolicy.Tool.fromKey("NATIVE_COMMON_PHRASE")?.fallbackAct)
        assertEquals(ConfigSpec.ACT_NONE, SwitchToolbarPolicy.Tool.fromKey("NATIVE_EMOJI")?.fallbackAct)
    }

    @Test
    fun pool_redoIsInAndUnknownKeyIsNull() {
        assertEquals(ConfigSpec.ACT_REDO, SwitchToolbarPolicy.Tool.fromKey("REDO")?.act)
        assertNull(SwitchToolbarPolicy.Tool.fromKey("NATIVE_TEXT_ORGANIZE"))
        assertNull(SwitchToolbarPolicy.Tool.fromKey("NO_SUCH_TOOL"))
    }

    @Test
    fun defaults_threeTools() {
        assertEquals(listOf("UNDO", "HIDE_IME", "OPEN_SETTINGS"), p.DEFAULT.map { it.key })
        assertEquals(listOf("UNDO", "HIDE_IME", "OPEN_SETTINGS"), ConfigSpec.TOOLBAR_ROW_DEFAULT_KEYS)
    }

    @Test
    fun parse_blankOrNull_givesDefaults() {
        assertEquals(p.DEFAULT, p.parse(null))
        assertEquals(p.DEFAULT, p.parse(""))
        assertEquals(p.DEFAULT, p.parse("  "))
    }

    @Test
    fun parse_keepsOrderDropsUnknownAndDuplicatesFirstWins() {
        val tools = p.parse("PASTE,REDO,UNDO,PASTE,NOPE, TAB ")
        assertEquals(listOf("PASTE", "REDO", "UNDO", "TAB"), tools.map { it.key })
    }

    @Test
    fun parse_allUnknown_givesDefaults() {
        assertEquals(p.DEFAULT, p.parse("NOPE,ALSO_NOPE"))
    }

    @Test
    fun serialize_roundTripsThroughParse() {
        val tools = listOfNotNull(
            SwitchToolbarPolicy.Tool.fromKey("NATIVE_VOICE_SEND"),
            SwitchToolbarPolicy.Tool.fromKey("CLIPBOARD_COMMIT"),
            SwitchToolbarPolicy.Tool.fromKey("PREV_CHAR"),
        )
        assertEquals("NATIVE_VOICE_SEND,CLIPBOARD_COMMIT,PREV_CHAR", p.serialize(tools))
        assertEquals(tools, p.parse(p.serialize(tools)))
    }

    @Test
    fun withVisibility_addAppendsRemoveDropsLastOneKept() {
        val undo = SwitchToolbarPolicy.Tool.fromKey("UNDO")!!
        val paste = SwitchToolbarPolicy.Tool.fromKey("PASTE")!!
        assertEquals(listOf(undo, paste), p.withVisibility(listOf(undo), paste, true))
        assertEquals(listOf(undo), p.withVisibility(listOf(undo), undo, true))
        assertEquals(listOf(paste), p.withVisibility(listOf(undo, paste), undo, false))
        // 至少留一项：删最后一项拒绝
        assertEquals(listOf(undo), p.withVisibility(listOf(undo), undo, false))
    }

    @Test
    fun reorder_movesAndOutOfBoundsIsNoOp() {
        val a = SwitchToolbarPolicy.Tool.fromKey("UNDO")!!
        val b = SwitchToolbarPolicy.Tool.fromKey("PASTE")!!
        val c = SwitchToolbarPolicy.Tool.fromKey("TAB")!!
        assertEquals(listOf(b, c, a), p.reorder(listOf(a, b, c), 0, 2))
        assertEquals(listOf(c, a, b), p.reorder(listOf(a, b, c), 2, 0))
        assertEquals(listOf(a, b, c), p.reorder(listOf(a, b, c), 0, 3))
        assertEquals(listOf(a, b, c), p.reorder(listOf(a, b, c), -1, 1))
        assertEquals(listOf(a, b, c), p.reorder(listOf(a, b, c), 1, 1))
    }

    @Test
    fun layoutRows_switchChipAlwaysLastOnLastRow() {
        val tools = listOfNotNull(SwitchToolbarPolicy.Tool.fromKey("UNDO"), SwitchToolbarPolicy.Tool.fromKey("PASTE"), SwitchToolbarPolicy.Tool.fromKey("TAB"))
        val rows = p.layoutRows(tools, "上半屏仅候选", maxRowWidthPx = 250) { 100 }
        assertEquals(listOf(listOf("撤销", "粘贴"), listOf("Tab", "上半屏仅候选")), rows)
    }

    @Test
    fun layoutRows_singleOversizeItemGetsOwnRow() {
        val tools = listOfNotNull(SwitchToolbarPolicy.Tool.fromKey("UNDO"))
        val rows = p.layoutRows(tools, "上半屏始终", maxRowWidthPx = 50) { 100 }
        assertEquals(listOf(listOf("撤销"), listOf("上半屏始终")), rows)
    }

    @Test
    fun chipWidthAndRowWidth_estimate() {
        // 2 字 × 11sp × 密度 3 ＋ 两侧 8dp 内边距 × 密度 3
        assertEquals(2 * 33 + 48, p.chipWidthPx("撤销", 11f, 8f, 3f))
        val one = p.chipWidthPx("撤销", 11f, 8f, 3f)
        assertEquals(one * 2 + 12, p.rowWidthPx(listOf("撤销", "粘贴"), 11f, 8f, 4f, 3f))
        assertEquals(0, p.rowWidthPx(emptyList(), 11f, 8f, 4f, 3f))
    }

    @Test
    fun configSpecKeyHelpers_matchPolicySemantics() {
        assertEquals(listOf("UNDO", "HIDE_IME", "OPEN_SETTINGS"),
            ConfigSpec.parseToolbarToolKeys(""))
        assertEquals(listOf("PASTE", "REDO", "TAB"),
            ConfigSpec.parseToolbarToolKeys("PASTE,REDO,TAB,PASTE"))
        assertEquals("PASTE,TAB", ConfigSpec.serializeToolbarToolKeys(listOf("PASTE", "TAB")))
        assertEquals(listOf("TAB", "PASTE"),
            ConfigSpec.moveToolbarToolKey(listOf("PASTE", "TAB"), 1, 0))
        assertEquals(listOf("PASTE"),
            ConfigSpec.withToolbarToolKey(listOf("PASTE"), "PASTE", false))
        assertEquals(listOf("PASTE", "TAB"),
            ConfigSpec.withToolbarToolKey(listOf("PASTE"), "TAB", true))
    }

    @Test
    fun specialActTools_hideAndSendUseToolbarRoutes() {
        // 收起走静默 hide(false)、发送走放宽 active 门的工具栏路，
        // 不走 GestureMap.run 的通用 ACT 路（分发层凭此判定）
        assertTrue(p.isSpecialAct(SwitchToolbarPolicy.Tool.fromKey("HIDE_IME")!!))
        assertTrue(p.isSpecialAct(SwitchToolbarPolicy.Tool.fromKey("EXECUTE_SEND")!!))
        assertTrue(p.isSpecialAct(SwitchToolbarPolicy.Tool.fromKey("SEND_AND_HIDE")!!))
        assertTrue(!p.isSpecialAct(SwitchToolbarPolicy.Tool.fromKey("UNDO")!!))
        assertTrue(!p.isSpecialAct(SwitchToolbarPolicy.Tool.fromKey("NATIVE_SEND")!!))
    }
}
