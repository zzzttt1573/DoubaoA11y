package io.github.doubaoa11y.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自研历史栈纯逻辑测试（0.7.38 撤销批，深挖 work/undo-dig.md §六）：
 * 单段 diff 折叠（纯删／纯增／替换三态）、双栈各深 30（满踢最旧）、
 * 新编辑清 redo、换框清栈由调用方负责（本类只测栈本体）。
 */
class UndoHistoryPolicyTest {

    private val p = UndoHistoryPolicy

    // ---- foldChange ----

    @Test
    fun fold_noChange_null() {
        assertNull(p.foldChange("你好", "你好"))
    }

    @Test
    fun fold_insertAtEnd() {
        assertEquals(
            UndoHistoryPolicy.Entry.Insert(2, "好"),
            p.foldChange("你", "你好")
        )
    }

    @Test
    fun fold_insertAtStart() {
        assertEquals(
            UndoHistoryPolicy.Entry.Insert(1, "啊"),
            p.foldChange("你好", "啊你好")
        )
    }

    @Test
    fun fold_deleteAtEnd() {
        assertEquals(
            UndoHistoryPolicy.Entry.Delete(1, "好"),
            p.foldChange("你好", "你")
        )
    }

    @Test
    fun fold_replace() {
        assertEquals(
            UndoHistoryPolicy.Entry.Replace(2, "好", "吗"),
            p.foldChange("你好", "你吗")
        )
    }

    @Test
    fun fold_clearAll_isDeleteAtZero() {
        assertEquals(
            UndoHistoryPolicy.Entry.Delete(0, "你好世界"),
            p.foldChange("你好世界", "")
        )
    }

    @Test
    fun fold_insertEmoji_offsetIsUtf16() {
        // 表情 1 码点占 2 个 UTF-16 单元：offset 走 String 下标（setSelection 同口径）
        assertEquals(
            UndoHistoryPolicy.Entry.Insert(4, "b"),
            p.foldChange("a\uD83D\uDE00", "a\uD83D\uDE00b")
        )
    }

    @Test
    fun fold_twoSidedChange_mergesSingleReplace() {
        // 两处不相邻同批变化合并成一大段替换（单段 diff 口径：粒度粗但语义正确）
        assertEquals(
            UndoHistoryPolicy.Entry.Replace(4, "XbY", "PbQ"),
            p.foldChange("aXbYc", "aPbQc")
        )
    }

    // ---- Stack ----

    @Test
    fun stack_record30_kicksOldest() {
        val s = UndoHistoryPolicy.Stack()
        for (i in 1..31) s.record(UndoHistoryPolicy.Entry.Insert(i, "x$i"))
        assertEquals(30, s.undoDepth)
        // 31 条里最旧的 x1 被踢掉：连撤 30 次，最后一撤应是 x2
        var last: UndoHistoryPolicy.Entry? = null
        repeat(30) { last = s.commitUndo() }
        assertEquals(UndoHistoryPolicy.Entry.Insert(2, "x2"), last)
        assertEquals(0, s.undoDepth)
        assertEquals(30, s.redoDepth)
    }

    @Test
    fun stack_newEditClearsRedo() {
        val s = UndoHistoryPolicy.Stack()
        val a = UndoHistoryPolicy.Entry.Insert(1, "a")
        val b = UndoHistoryPolicy.Entry.Insert(2, "b")
        val c = UndoHistoryPolicy.Entry.Insert(3, "c")
        s.record(a)
        s.record(b)
        assertEquals(b, s.commitUndo())
        assertEquals(1, s.redoDepth)
        s.record(c)
        assertEquals(0, s.redoDepth)
        assertEquals(c, s.peekUndo())
    }

    @Test
    fun stack_undoRedoRoundTrip() {
        val s = UndoHistoryPolicy.Stack()
        val e = UndoHistoryPolicy.Entry.Insert(1, "好")
        s.record(e)
        assertEquals(e, s.commitUndo())
        assertEquals(0, s.undoDepth)
        assertEquals(1, s.redoDepth)
        assertEquals(e, s.commitRedo())
        assertEquals(1, s.undoDepth)
        assertEquals(0, s.redoDepth)
    }

    @Test
    fun stack_emptyPeekAndCommitNull() {
        val s = UndoHistoryPolicy.Stack()
        assertNull(s.peekUndo())
        assertNull(s.commitUndo())
        assertNull(s.peekRedo())
        assertNull(s.commitRedo())
        assertEquals(0, s.undoDepth)
        assertEquals(0, s.redoDepth)
    }

    @Test
    fun stack_clear() {
        val s = UndoHistoryPolicy.Stack()
        s.record(UndoHistoryPolicy.Entry.Insert(1, "a"))
        s.record(UndoHistoryPolicy.Entry.Insert(2, "b"))
        s.commitUndo()
        s.clear()
        assertEquals(0, s.undoDepth)
        assertEquals(0, s.redoDepth)
        assertTrue(s.peekUndo() == null)
    }

    // ---- tryMergeInsert：语音落字＋整理修正并成一步（0.7.40） ----
    // 证据（zkcp 三例）：整理修正的 Replace 其 src 都是 Insert 文本的
    // 中段子串（21/54、约30/44、38/51 字），全量相等判据三例全漏，
    // 必须用跨度包含判据（净折叠为纯 Insert 即并）。

    @Test
    fun merge_middleReplace_merges() {
        // 中段替换（zkcp 例 1 形态：src 是 Insert 文本的中段）
        val top = UndoHistoryPolicy.Entry.Insert(4, "你好世界")
        assertEquals(
            UndoHistoryPolicy.Entry.Insert(4, "你好吗界"),
            p.tryMergeInsert(top, "你好世界", "你好吗界")
        )
    }

    @Test
    fun merge_prefixReplace_merges() {
        val top = UndoHistoryPolicy.Entry.Insert(4, "你好世界")
        assertEquals(
            UndoHistoryPolicy.Entry.Insert(4, "你们世界"),
            p.tryMergeInsert(top, "你好世界", "你们世界")
        )
    }

    @Test
    fun merge_suffixReplace_merges() {
        val top = UndoHistoryPolicy.Entry.Insert(4, "你好世界")
        assertEquals(
            UndoHistoryPolicy.Entry.Insert(4, "你好世人"),
            p.tryMergeInsert(top, "你好世界", "你好世人")
        )
    }

    @Test
    fun merge_fullReplace_merges() {
        val top = UndoHistoryPolicy.Entry.Insert(2, "你好")
        assertEquals(
            UndoHistoryPolicy.Entry.Insert(2, "你们"),
            p.tryMergeInsert(top, "你好", "你们")
        )
    }

    @Test
    fun merge_zkcpShaped_sentenceMiddleReplace_merges() {
        // zkcp 例 1 原形缩小：语音落字整句＋整理只改中段
        val raw = "很奇怪，我说了一句话，我在撤销的"
        val fixed = "很奇怪，我说了一句话，正在撤销"
        val top = UndoHistoryPolicy.Entry.Insert(raw.length, raw)
        assertEquals(
            UndoHistoryPolicy.Entry.Insert(fixed.length, fixed),
            p.tryMergeInsert(top, raw, fixed)
        )
    }

    @Test
    fun merge_replaceOutsideSpan_noMerge() {
        // Replace 触及 Insert 跨度之外（改的是前面的字）：不并
        val top = UndoHistoryPolicy.Entry.Insert(3, "你好")
        assertNull(p.tryMergeInsert(top, "前你好后", "早你好后"))
    }

    @Test
    fun merge_topNotInsert_noMerge() {
        val top = UndoHistoryPolicy.Entry.Delete(1, "好")
        assertNull(p.tryMergeInsert(top, "你好", "你吗"))
    }

    @Test
    fun merge_topNull_noMerge() {
        assertNull(p.tryMergeInsert(null, "你好", "你吗"))
    }

    @Test
    fun merge_staleSpanContent_noMerge() {
        // 栈顶 Insert 的跨度内容与旧文对不上（栈已过期）：不并
        val top = UndoHistoryPolicy.Entry.Insert(4, "你好世界")
        assertNull(p.tryMergeInsert(top, "你好吗界", "你好吗人"))
    }

    @Test
    fun merge_offsetOutOfBounds_noMerge() {
        val top = UndoHistoryPolicy.Entry.Insert(99, "你好")
        assertNull(p.tryMergeInsert(top, "你好", "你吗"))
    }

    @Test
    fun merge_pureInsertAfterInsert_noMerge() {
        // 紧接着的变化是纯插入（不是 Replace）：不并——并只认 Replace
        val top = UndoHistoryPolicy.Entry.Insert(2, "你好")
        assertNull(p.tryMergeInsert(top, "你好", "你好啊"))
    }

    // ---- Stack.recordReplacingTop ----

    @Test
    fun stack_recordReplacingTop_replacesTopAndClearsRedo() {
        val s = UndoHistoryPolicy.Stack()
        val a = UndoHistoryPolicy.Entry.Insert(1, "a")
        val b = UndoHistoryPolicy.Entry.Insert(2, "b")
        val c = UndoHistoryPolicy.Entry.Insert(3, "c")
        s.record(a)
        s.record(b)
        s.recordReplacingTop(c)
        // 栈顶 b 被 c 顶掉，a 还在；redo 照常清空
        assertEquals(c, s.peekUndo())
        assertEquals(2, s.undoDepth)
        assertEquals(0, s.redoDepth)
        assertEquals(c, s.commitUndo())
        assertEquals(a, s.commitUndo())
    }

    @Test
    fun stack_recordReplacingTop_afterUndo_clearsRedo() {
        val s = UndoHistoryPolicy.Stack()
        val a = UndoHistoryPolicy.Entry.Insert(1, "a")
        val b = UndoHistoryPolicy.Entry.Insert(2, "b")
        val c = UndoHistoryPolicy.Entry.Insert(3, "c")
        s.record(a)
        s.record(b)
        assertEquals(b, s.commitUndo())
        assertEquals(1, s.redoDepth)
        s.recordReplacingTop(c)
        assertEquals(c, s.peekUndo())
        assertEquals(1, s.undoDepth)
        assertEquals(0, s.redoDepth)
    }

    @Test
    fun stack_recordReplacingTop_emptyStack_records() {
        val s = UndoHistoryPolicy.Stack()
        val a = UndoHistoryPolicy.Entry.Insert(1, "a")
        s.recordReplacingTop(a)
        assertEquals(a, s.peekUndo())
        assertEquals(1, s.undoDepth)
    }

    // ---- pasteEntry（0.7.41 粘贴直接记账的条目，与 foldChange 同口径） ----

    @Test
    fun pasteEntry_plainInsert_atStart() {
        // 空编辑框粘贴：offset＝0＋clip 长，与 foldChange("", clip) 算出的一致
        assertEquals(
            UndoHistoryPolicy.Entry.Insert(4, "你好世界"),
            UndoHistoryPolicy.pasteEntry(selStart = 0, selEnd = 0, selectedText = "", clipText = "你好世界")
        )
    }

    @Test
    fun pasteEntry_plainInsert_midText() {
        // 有字编辑框、光标在中间粘贴：offset＝粘贴点＋clip 长
        assertEquals(
            UndoHistoryPolicy.Entry.Insert(5, "ab"),
            UndoHistoryPolicy.pasteEntry(selStart = 3, selEnd = 3, selectedText = "", clipText = "ab")
        )
    }

    @Test
    fun pasteEntry_withSelection_isReplace() {
        // 有选区粘贴＝替换：offset＝选区起＋clip 长，src＝被替的选区文本
        assertEquals(
            UndoHistoryPolicy.Entry.Replace(4, "你好", "ab"),
            UndoHistoryPolicy.pasteEntry(selStart = 2, selEnd = 4, selectedText = "你好", clipText = "ab")
        )
    }

    @Test
    fun pasteEntry_matchesFoldChange() {
        // 与 foldChange 逐项对齐：观察者随后快照算出的条目必须等于直接记的条目，去重才认得出来
        val old = "前中后"
        val clip = "你好"
        assertEquals(
            UndoHistoryPolicy.foldChange(old, "前你好中后"),
            UndoHistoryPolicy.pasteEntry(selStart = 1, selEnd = 1, selectedText = "", clipText = clip)
        )
        assertEquals(
            UndoHistoryPolicy.foldChange(old, "前你好后"),
            UndoHistoryPolicy.pasteEntry(selStart = 1, selEnd = 2, selectedText = "中", clipText = clip)
        )
    }

    // ---- DirectInsertExpectation（0.7.41 粘贴去重，一次性期望） ----

    @Test
    fun expectation_match_consumesAndTrue() {
        val e = UndoHistoryPolicy.DirectInsertExpectation()
        val entry = UndoHistoryPolicy.Entry.Insert(4, "你好世界")
        e.arm(entry)
        assertTrue(e.check(entry))
        assertFalse(e.isArmed())
    }

    @Test
    fun expectation_mismatch_disarmsAndFalse() {
        val e = UndoHistoryPolicy.DirectInsertExpectation()
        e.arm(UndoHistoryPolicy.Entry.Insert(4, "你好世界"))
        // 观察者算出别的条（不是粘贴那条）：解除武装、照常记，不吞别人的编辑
        assertFalse(e.check(UndoHistoryPolicy.Entry.Insert(5, "你好世界啊")))
        assertFalse(e.isArmed())
    }

    @Test
    fun expectation_notArmed_false() {
        assertFalse(UndoHistoryPolicy.DirectInsertExpectation().check(UndoHistoryPolicy.Entry.Insert(1, "a")))
    }

    @Test
    fun expectation_oneShot_secondCheck_false() {
        val e = UndoHistoryPolicy.DirectInsertExpectation()
        val entry = UndoHistoryPolicy.Entry.Insert(4, "你好世界")
        e.arm(entry)
        assertTrue(e.check(entry))
        assertFalse(e.check(entry))
    }

    @Test
    fun expectation_rearm_overwrites() {
        // 重武装覆盖旧期望：旧条不再认，新条认
        val e = UndoHistoryPolicy.DirectInsertExpectation()
        val first = UndoHistoryPolicy.Entry.Insert(4, "你好世界")
        val second = UndoHistoryPolicy.Entry.Insert(2, "ab")
        e.arm(first)
        e.arm(second)
        assertFalse(e.check(first))
        val e2 = UndoHistoryPolicy.DirectInsertExpectation()
        e2.arm(first)
        e2.arm(second)
        assertTrue(e2.check(second))
    }

    @Test
    fun expectation_disarm_clears() {
        val e = UndoHistoryPolicy.DirectInsertExpectation()
        e.arm(UndoHistoryPolicy.Entry.Insert(4, "你好世界"))
        e.disarm()
        assertFalse(e.isArmed())
        assertFalse(e.check(UndoHistoryPolicy.Entry.Insert(4, "你好世界")))
    }
}
