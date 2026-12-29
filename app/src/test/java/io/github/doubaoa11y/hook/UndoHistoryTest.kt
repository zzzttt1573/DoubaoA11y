package io.github.doubaoa11y.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 撤销执行层测试（0.7.38 撤销批）：记录门（组词在途跳过、上屏一跳
 * 记插入、截断不记）＋执行（IC 序列、失败不移栈、边界校验、播报文案）。
 * FakeApplier 替 InputConnection；回声抑制的装配（armEchoSkip /
 * suppressNext）由调用方 FullscreenActions 负责，本层只验
 * onBeforeExecute 的调用时机（成功恰一次、空栈/组词/边界失败零次、
 * 步骤失败一次）。
 */
class UndoHistoryTest {

    private class FakeApplier : UndoHistory.UndoApplier {
        val calls = ArrayList<String>()
        var failOn: String? = null // "setSelection" / "deleteBefore" / "deleteAfter" / "commit"

        override fun setSelection(start: Int, end: Int): Boolean {
            calls.add("sel($start,$end)")
            return failOn != "setSelection"
        }

        override fun deleteBefore(codePoints: Int): Boolean {
            calls.add("delBefore($codePoints)")
            return failOn != "deleteBefore"
        }

        override fun deleteAfter(codePoints: Int): Boolean {
            calls.add("delAfter($codePoints)")
            return failOn != "deleteAfter"
        }

        override fun commit(text: String): Boolean {
            calls.add("commit($text)")
            return failOn != "commit"
        }
    }

    @Before
    fun setUp() {
        UndoHistory.clear()
    }

    private fun change(old: String, oldS: Int, oldE: Int, new: String, newS: Int, newE: Int, trunc: Boolean = false) =
        UndoHistory.HistoryChange(old, oldS, oldE, new, newS, newE, trunc)

    // ---- recordChange：组词门 ----

    @Test
    fun record_typingInsert_recorded() {
        assertTrue(UndoHistory.recordChange(change("你", -1, -1, "你好", -1, -1)))
        val ap = FakeApplier()
        val out = UndoHistory.undo(ap, composing = false, textLengthUtf16 = 2) {}
        assertTrue(out is UndoHistory.Outcome.Executed)
        assertEquals(listOf("sel(2,2)", "delBefore(1)"), ap.calls)
        assertEquals("撤销 插入：好", (out as UndoHistory.Outcome.Executed).announce)
    }

    @Test
    fun record_delete_recorded() {
        assertTrue(UndoHistory.recordChange(change("你好", -1, -1, "你", -1, -1)))
        val ap = FakeApplier()
        val out = UndoHistory.undo(ap, composing = false, textLengthUtf16 = 1) {}
        assertEquals(listOf("sel(1,1)", "commit(好)"), ap.calls)
        assertEquals("撤销 删除：好", (out as UndoHistory.Outcome.Executed).announce)
    }

    @Test
    fun record_replace_recorded() {
        assertTrue(UndoHistory.recordChange(change("你好", -1, -1, "你吗", -1, -1)))
        val ap = FakeApplier()
        val out = UndoHistory.undo(ap, composing = false, textLengthUtf16 = 2) {}
        assertEquals(listOf("sel(2,2)", "delBefore(1)", "commit(好)"), ap.calls)
        assertEquals("撤销 替换：好", (out as UndoHistory.Outcome.Executed).announce)
    }

    @Test
    fun record_composingInflight_skipped() {
        // 组词在途（新快照带组词区）：只更新基线、不记栈
        assertTrue(!UndoHistory.recordChange(change("你", -1, -1, "你ni", 1, 3)))
        val ap = FakeApplier()
        val out = UndoHistory.undo(ap, composing = false, textLengthUtf16 = 3) {}
        assertTrue(out is UndoHistory.Outcome.Empty)
        assertEquals("没有可撤销的内容", out.announce)
        assertTrue(ap.calls.isEmpty())
    }

    @Test
    fun record_commitJump_recordedAsInsert() {
        // 组词结束上屏的那一跳：旧快照组词区剥掉后旧已提交文本为空，
        // 新文本全是已提交——记一条纯插入，不是“拼音→汉字”的替换
        assertTrue(UndoHistory.recordChange(change("ni", 0, 2, "你", -1, -1)))
        val ap = FakeApplier()
        val out = UndoHistory.undo(ap, composing = false, textLengthUtf16 = 1) {}
        assertEquals(listOf("sel(1,1)", "delBefore(1)"), ap.calls)
        assertEquals("撤销 插入：你", (out as UndoHistory.Outcome.Executed).announce)
    }

    @Test
    fun record_clearCandidates_noRecord() {
        // 清候选只去掉组词串、未提交任何字：已提交文本前后相等，不记
        assertTrue(!UndoHistory.recordChange(change("ni", 0, 2, "", -1, -1)))
    }

    @Test
    fun record_truncated_skipped() {
        assertTrue(!UndoHistory.recordChange(change("你好世界", -1, -1, "你好世界啊", -1, -1, trunc = true)))
        val ap = FakeApplier()
        assertTrue(UndoHistory.undo(ap, composing = false, textLengthUtf16 = 5) {} is UndoHistory.Outcome.Empty)
    }

    @Test
    fun record_noChange_notRecorded() {
        assertTrue(!UndoHistory.recordChange(change("你好", -1, -1, "你好", -1, -1)))
    }

    // ---- undo：空栈 / 组词拒绝 / 无 IC ----

    @Test
    fun undo_empty_announcesNoContent() {
        val ap = FakeApplier()
        var armed = 0
        val out = UndoHistory.undo(ap, composing = false, textLengthUtf16 = 0) { armed++ }
        assertTrue(out is UndoHistory.Outcome.Empty)
        assertEquals("没有可撤销的内容", out.announce)
        assertEquals(0, armed)
        assertTrue(ap.calls.isEmpty())
    }

    @Test
    fun undo_composing_refused() {
        UndoHistory.recordChange(change("", -1, -1, "你", -1, -1))
        val ap = FakeApplier()
        var armed = 0
        val out = UndoHistory.undo(ap, composing = true, textLengthUtf16 = 1) { armed++ }
        assertTrue(out is UndoHistory.Outcome.RefusedComposing)
        assertEquals("组词中不能撤销", out.announce)
        assertEquals(0, armed)
        assertTrue(ap.calls.isEmpty())
        // 栈未动：组词结束后仍可撤
        val out2 = UndoHistory.undo(ap, composing = false, textLengthUtf16 = 1) {}
        assertTrue(out2 is UndoHistory.Outcome.Executed)
    }

    @Test
    fun undo_noApplier_empty() {
        UndoHistory.recordChange(change("", -1, -1, "你", -1, -1))
        val out = UndoHistory.undo(null, composing = false, textLengthUtf16 = 1) {}
        assertTrue(out is UndoHistory.Outcome.Empty)
        assertEquals("没有可撤销的内容", out.announce)
    }

    // ---- undo：失败不移栈 / 边界校验 ----

    @Test
    fun undo_stepFailure_noStackMove() {
        UndoHistory.recordChange(change("你", -1, -1, "你好", -1, -1))
        val ap = FakeApplier().apply { failOn = "deleteBefore" }
        var armed = 0
        val out = UndoHistory.undo(ap, composing = false, textLengthUtf16 = 2) { armed++ }
        assertTrue(out is UndoHistory.Outcome.Failed)
        assertEquals("撤销失败", out.announce)
        assertEquals(1, armed)
        // 栈未动：再撤一次仍是同一条（换个好 applier 能成）
        val ap2 = FakeApplier()
        val out2 = UndoHistory.undo(ap2, composing = false, textLengthUtf16 = 2) {}
        assertTrue(out2 is UndoHistory.Outcome.Executed)
        assertEquals(listOf("sel(2,2)", "delBefore(1)"), ap2.calls)
    }

    @Test
    fun undo_offsetBeyondText_failedBeforeArm() {
        UndoHistory.recordChange(change("你", -1, -1, "你好", -1, -1))
        val ap = FakeApplier()
        var armed = 0
        // 栈条目 offset=2，当前文本只剩 1 字：过期，不执行、不装配
        val out = UndoHistory.undo(ap, composing = false, textLengthUtf16 = 1) { armed++ }
        assertTrue(out is UndoHistory.Outcome.Failed)
        assertEquals("撤销失败", out.announce)
        assertEquals(0, armed)
        assertTrue(ap.calls.isEmpty())
    }

    @Test
    fun undo_noTextLength_skipsBoundsCheck() {
        UndoHistory.recordChange(change("你", -1, -1, "你好", -1, -1))
        val ap = FakeApplier()
        val out = UndoHistory.undo(ap, composing = false, textLengthUtf16 = null) {}
        assertTrue(out is UndoHistory.Outcome.Executed)
    }

    // ---- redo ----

    @Test
    fun redo_roundTrip_insert() {
        UndoHistory.recordChange(change("你", -1, -1, "你好", -1, -1))
        val ap = FakeApplier()
        UndoHistory.undo(ap, composing = false, textLengthUtf16 = 2) {}
        ap.calls.clear()
        val out = UndoHistory.redo(ap, composing = false, textLengthUtf16 = 1) {}
        assertTrue(out is UndoHistory.Outcome.Executed)
        assertEquals(listOf("sel(1,1)", "commit(好)"), ap.calls)
        assertEquals("恢复 插入：好", (out as UndoHistory.Outcome.Executed).announce)
    }

    @Test
    fun redo_replace_announcesDest() {
        // 有意偏离天坦（天坦恢复替换报 srcStr）：恢复播报应报重放的 dest
        UndoHistory.recordChange(change("你好", -1, -1, "你吗", -1, -1))
        val ap = FakeApplier()
        UndoHistory.undo(ap, composing = false, textLengthUtf16 = 2) {}
        ap.calls.clear()
        val out = UndoHistory.redo(ap, composing = false, textLengthUtf16 = 2) {}
        assertEquals(listOf("sel(2,2)", "delBefore(1)", "commit(吗)"), ap.calls)
        assertEquals("恢复 替换：吗", (out as UndoHistory.Outcome.Executed).announce)
    }

    @Test
    fun redo_delete_usesDeleteAfter() {
        UndoHistory.recordChange(change("你好", -1, -1, "你", -1, -1))
        val ap = FakeApplier()
        UndoHistory.undo(ap, composing = false, textLengthUtf16 = 1) {}
        ap.calls.clear()
        val out = UndoHistory.redo(ap, composing = false, textLengthUtf16 = 2) {}
        assertEquals(listOf("sel(1,1)", "delAfter(1)"), ap.calls)
        assertEquals("恢复 删除：好", (out as UndoHistory.Outcome.Executed).announce)
    }

    @Test
    fun redo_empty_announcesNoContent() {
        val ap = FakeApplier()
        val out = UndoHistory.redo(ap, composing = false, textLengthUtf16 = 0) {}
        assertTrue(out is UndoHistory.Outcome.Empty)
        assertEquals("没有可恢复的内容", out.announce)
    }

    @Test
    fun redo_composing_refused() {
        UndoHistory.recordChange(change("", -1, -1, "你", -1, -1))
        val ap = FakeApplier()
        UndoHistory.undo(ap, composing = false, textLengthUtf16 = 1) {}
        val out = UndoHistory.redo(ap, composing = true, textLengthUtf16 = 0) {}
        assertTrue(out is UndoHistory.Outcome.RefusedComposing)
        assertEquals("组词中不能恢复", out.announce)
    }

    @Test
    fun redo_newEditClearsRedo() {
        UndoHistory.recordChange(change("", -1, -1, "你", -1, -1))
        val ap = FakeApplier()
        UndoHistory.undo(ap, composing = false, textLengthUtf16 = 1) {}
        UndoHistory.recordChange(change("", -1, -1, "好", -1, -1))
        val out = UndoHistory.redo(ap, composing = false, textLengthUtf16 = 1) {}
        assertTrue(out is UndoHistory.Outcome.Empty)
        assertEquals("没有可恢复的内容", out.announce)
    }

    // ---- 播报：长文本截断 / 表情码点 ----

    @Test
    fun announce_longText_truncatedWithCount() {
        val long = "啊".repeat(60)
        UndoHistory.recordChange(change("", -1, -1, long, -1, -1))
        val ap = FakeApplier()
        val out = UndoHistory.undo(ap, composing = false, textLengthUtf16 = 60) {}
        assertEquals("撤销 插入：" + "啊".repeat(50) + "，共60字", (out as UndoHistory.Outcome.Executed).announce)
    }

    @Test
    fun undo_emoji_deleteCountsCodePoints() {
        // 表情 1 码点：删时 deleteBefore(1)，不是 UTF-16 长度 2
        UndoHistory.recordChange(change("a", -1, -1, "a\uD83D\uDE00", -1, -1))
        val ap = FakeApplier()
        val out = UndoHistory.undo(ap, composing = false, textLengthUtf16 = 3) {}
        assertEquals(listOf("sel(3,3)", "delBefore(1)"), ap.calls)
        assertTrue(out is UndoHistory.Outcome.Executed)
    }

    // ---- toggle 来回切（0.7.38 返工，用户 2026-11-20 亲定） ----

    @Test
    fun toggle_undoStackNonEmpty_undoes() {
        UndoHistory.recordChange(change("", -1, -1, "你", -1, -1))
        val ap = FakeApplier()
        var armed = 0
        val out = UndoHistory.toggle(ap, composing = false, textLengthUtf16 = 1) { armed++ }
        assertTrue(out is UndoHistory.Outcome.Executed)
        assertEquals(listOf("sel(1,1)", "delBefore(1)"), ap.calls)
        assertEquals("撤销 插入：你", (out as UndoHistory.Outcome.Executed).announce)
        assertEquals(1, armed)
    }

    @Test
    fun toggle_undoEmpty_redoNonEmpty_redoes() {
        UndoHistory.recordChange(change("", -1, -1, "你", -1, -1))
        val ap = FakeApplier()
        UndoHistory.undo(ap, composing = false, textLengthUtf16 = 1) {}
        ap.calls.clear()
        var armed = 0
        val out = UndoHistory.toggle(ap, composing = false, textLengthUtf16 = 0) { armed++ }
        assertTrue(out is UndoHistory.Outcome.Executed)
        assertEquals(listOf("sel(0,0)", "commit(你)"), ap.calls)
        assertEquals("恢复 插入：你", (out as UndoHistory.Outcome.Executed).announce)
        assertEquals(1, armed)
    }

    @Test
    fun toggle_bothEmpty_announcesNoContent() {
        val ap = FakeApplier()
        var armed = 0
        val out = UndoHistory.toggle(ap, composing = false, textLengthUtf16 = 0) { armed++ }
        assertTrue(out is UndoHistory.Outcome.Empty)
        assertEquals("没有可撤销的内容", out.announce)
        assertEquals(0, armed)
        assertTrue(ap.calls.isEmpty())
    }

    @Test
    fun toggle_bothEmpty_composing_reportsEmpty() {
        // 两栈都空时无分支可走，报空栈（不按组词拒绝计）
        val ap = FakeApplier()
        var armed = 0
        val out = UndoHistory.toggle(ap, composing = true, textLengthUtf16 = 0) { armed++ }
        assertTrue(out is UndoHistory.Outcome.Empty)
        assertEquals("没有可撤销的内容", out.announce)
        assertEquals(0, armed)
        assertTrue(ap.calls.isEmpty())
    }

    @Test
    fun toggle_composing_undoBranch_refusedUndo() {
        UndoHistory.recordChange(change("", -1, -1, "你", -1, -1))
        val ap = FakeApplier()
        var armed = 0
        val out = UndoHistory.toggle(ap, composing = true, textLengthUtf16 = 1) { armed++ }
        assertTrue(out is UndoHistory.Outcome.RefusedComposing)
        assertEquals("组词中不能撤销", out.announce)
        assertEquals(0, armed)
        assertTrue(ap.calls.isEmpty())
        // 栈未动：组词结束后仍可撤
        val out2 = UndoHistory.toggle(ap, composing = false, textLengthUtf16 = 1) {}
        assertTrue(out2 is UndoHistory.Outcome.Executed)
    }

    @Test
    fun toggle_composing_redoBranch_refusedRedo() {
        UndoHistory.recordChange(change("", -1, -1, "你", -1, -1))
        val ap = FakeApplier()
        UndoHistory.undo(ap, composing = false, textLengthUtf16 = 1) {}
        var armed = 0
        val out = UndoHistory.toggle(ap, composing = true, textLengthUtf16 = 0) { armed++ }
        assertTrue(out is UndoHistory.Outcome.RefusedComposing)
        assertEquals("组词中不能恢复", out.announce)
        assertEquals(0, armed)
        // redo 栈未动：组词结束后仍可恢复
        val out2 = UndoHistory.toggle(ap, composing = false, textLengthUtf16 = 0) {}
        assertTrue(out2 is UndoHistory.Outcome.Executed)
        assertEquals("恢复 插入：你", (out2 as UndoHistory.Outcome.Executed).announce)
    }

    @Test
    fun toggle_undoToBottom_thenRedo_shuttles() {
        UndoHistory.recordChange(change("", -1, -1, "你", -1, -1))
        UndoHistory.recordChange(change("你", -1, -1, "你好", -1, -1))
        val ap = FakeApplier()
        // 按 1：撤销「好」（文本剩 1 字）
        val out1 = UndoHistory.toggle(ap, composing = false, textLengthUtf16 = 2) {}
        assertEquals("撤销 插入：好", (out1 as UndoHistory.Outcome.Executed).announce)
        // 按 2：撤销「你」（文本空）
        val out2 = UndoHistory.toggle(ap, composing = false, textLengthUtf16 = 1) {}
        assertEquals("撤销 插入：你", (out2 as UndoHistory.Outcome.Executed).announce)
        // 按 3：undo 栈空 → 恢复「你」
        ap.calls.clear()
        val out3 = UndoHistory.toggle(ap, composing = false, textLengthUtf16 = 0) {}
        assertTrue(out3 is UndoHistory.Outcome.Executed)
        assertEquals(listOf("sel(0,0)", "commit(你)"), ap.calls)
        assertEquals("恢复 插入：你", (out3 as UndoHistory.Outcome.Executed).announce)
        // 按 4：恢复把「你」推回 undo 栈 → 又撤销
        ap.calls.clear()
        val out4 = UndoHistory.toggle(ap, composing = false, textLengthUtf16 = 1) {}
        assertTrue(out4 is UndoHistory.Outcome.Executed)
        assertEquals(listOf("sel(1,1)", "delBefore(1)"), ap.calls)
        assertEquals("撤销 插入：你", (out4 as UndoHistory.Outcome.Executed).announce)
    }

    @Test
    fun toggle_newEditAfterRedo_clearsRedo() {
        // 恢复后栈状态正确：新编辑清 redo，来回切回到撤销分支
        UndoHistory.recordChange(change("", -1, -1, "你", -1, -1))
        val ap = FakeApplier()
        UndoHistory.undo(ap, composing = false, textLengthUtf16 = 1) {}
        val redoOut = UndoHistory.toggle(ap, composing = false, textLengthUtf16 = 0) {}
        assertTrue(redoOut is UndoHistory.Outcome.Executed)
        UndoHistory.recordChange(change("你", -1, -1, "你好", -1, -1))
        ap.calls.clear()
        val out = UndoHistory.toggle(ap, composing = false, textLengthUtf16 = 2) {}
        assertTrue(out is UndoHistory.Outcome.Executed)
        assertEquals("撤销 插入：好", (out as UndoHistory.Outcome.Executed).announce)
    }

    // ---- 并栈：语音落字＋整理修正并成一步（0.7.40，用户亲定“一下撤干净”） ----

    @Test
    fun merge_voiceInsert_thenOrganizeReplace_oneUndoRemovesAll() {
        // 语音落字 Insert＋其后整理 Replace（中段）并成一条 Insert：
        // 一下撤销整句（修正后的稿），再按恢复整句回来——不是两步
        assertTrue(UndoHistory.recordChange(change("", -1, -1, "你好世界", -1, -1)))
        assertTrue(UndoHistory.recordChange(change("你好世界", -1, -1, "你好吗界", -1, -1)))
        val ap = FakeApplier()
        val out = UndoHistory.undo(ap, composing = false, textLengthUtf16 = 4) {}
        assertTrue(out is UndoHistory.Outcome.Executed)
        assertEquals(listOf("sel(4,4)", "delBefore(4)"), ap.calls)
        assertEquals("撤销 插入：你好吗界", (out as UndoHistory.Outcome.Executed).announce)
        // 一下已撤到底：再按即恢复（不再是第二步撤销）
        ap.calls.clear()
        val out2 = UndoHistory.toggle(ap, composing = false, textLengthUtf16 = 0) {}
        assertTrue(out2 is UndoHistory.Outcome.Executed)
        assertEquals(listOf("sel(0,0)", "commit(你好吗界)"), ap.calls)
        assertEquals("恢复 插入：你好吗界", (out2 as UndoHistory.Outcome.Executed).announce)
    }

    @Test
    fun merge_zkcpShaped_middleReplace() {
        // zkcp 例 1 原形：语音落字整句，整理只改中段“我在撤销的”→“正在撤销”
        val raw = "很奇怪，我说了一句话，我在撤销的"
        val fixed = "很奇怪，我说了一句话，正在撤销"
        assertTrue(UndoHistory.recordChange(change("", -1, -1, raw, -1, -1)))
        assertTrue(UndoHistory.recordChange(change(raw, -1, -1, fixed, -1, -1)))
        val ap = FakeApplier()
        val out = UndoHistory.undo(ap, composing = false, textLengthUtf16 = fixed.length) {}
        assertTrue(out is UndoHistory.Outcome.Executed)
        assertEquals(listOf("sel(15,15)", "delBefore(15)"), ap.calls)
        assertEquals("撤销 插入：$fixed", (out as UndoHistory.Outcome.Executed).announce)
        ap.calls.clear()
        val out2 = UndoHistory.toggle(ap, composing = false, textLengthUtf16 = 0) {}
        assertTrue(out2 is UndoHistory.Outcome.Executed)
        assertEquals(listOf("sel(0,0)", "commit($fixed)"), ap.calls)
        assertEquals("恢复 插入：$fixed", (out2 as UndoHistory.Outcome.Executed).announce)
    }

    @Test
    fun merge_secondCorrection_mergesAgain() {
        // 连续两次整理修正：第一次并完，第二次接着并，仍是一条
        assertTrue(UndoHistory.recordChange(change("", -1, -1, "你好世界", -1, -1)))
        assertTrue(UndoHistory.recordChange(change("你好世界", -1, -1, "你好吗界", -1, -1)))
        assertTrue(UndoHistory.recordChange(change("你好吗界", -1, -1, "你好吗人", -1, -1)))
        val ap = FakeApplier()
        val out = UndoHistory.undo(ap, composing = false, textLengthUtf16 = 4) {}
        assertTrue(out is UndoHistory.Outcome.Executed)
        assertEquals(listOf("sel(4,4)", "delBefore(4)"), ap.calls)
        assertEquals("撤销 插入：你好吗人", (out as UndoHistory.Outcome.Executed).announce)
    }

    @Test
    fun noMerge_replaceOutsideSpan_twoUndos() {
        // Replace 改的是 Insert 跨度之外的字：不并，两步撤
        assertTrue(UndoHistory.recordChange(change("前", -1, -1, "前你好", -1, -1)))
        assertTrue(UndoHistory.recordChange(change("前你好", -1, -1, "早你好", -1, -1)))
        val ap = FakeApplier()
        val out1 = UndoHistory.undo(ap, composing = false, textLengthUtf16 = 3) {}
        assertEquals("撤销 替换：前", (out1 as UndoHistory.Outcome.Executed).announce)
        assertEquals(listOf("sel(1,1)", "delBefore(1)", "commit(前)"), ap.calls)
        ap.calls.clear()
        val out2 = UndoHistory.undo(ap, composing = false, textLengthUtf16 = 3) {}
        assertEquals("撤销 插入：你好", (out2 as UndoHistory.Outcome.Executed).announce)
        assertEquals(listOf("sel(3,3)", "delBefore(2)"), ap.calls)
    }

    @Test
    fun noMerge_interveningEdit_twoEntries() {
        // Insert 与 Replace 中间隔了一次打字：栈顶不再是那条 Insert，不并
        assertTrue(UndoHistory.recordChange(change("", -1, -1, "你好", -1, -1)))
        assertTrue(UndoHistory.recordChange(change("你好", -1, -1, "你好啊", -1, -1)))
        assertTrue(UndoHistory.recordChange(change("你好啊", -1, -1, "你吗啊", -1, -1)))
        val ap = FakeApplier()
        val out1 = UndoHistory.undo(ap, composing = false, textLengthUtf16 = 3) {}
        assertEquals("撤销 替换：好", (out1 as UndoHistory.Outcome.Executed).announce)
        ap.calls.clear()
        val out2 = UndoHistory.undo(ap, composing = false, textLengthUtf16 = 3) {}
        assertEquals("撤销 插入：啊", (out2 as UndoHistory.Outcome.Executed).announce)
    }

    @Test
    fun noMerge_deleteAfterInsert_twoEntries() {
        // Insert 后接 Delete：不并（并只认 Replace）
        assertTrue(UndoHistory.recordChange(change("", -1, -1, "你好世界", -1, -1)))
        assertTrue(UndoHistory.recordChange(change("你好世界", -1, -1, "你好", -1, -1)))
        val ap = FakeApplier()
        val out1 = UndoHistory.undo(ap, composing = false, textLengthUtf16 = 2) {}
        assertEquals("撤销 删除：世界", (out1 as UndoHistory.Outcome.Executed).announce)
        assertEquals(listOf("sel(2,2)", "commit(世界)"), ap.calls)
        ap.calls.clear()
        val out2 = UndoHistory.undo(ap, composing = false, textLengthUtf16 = 4) {}
        assertEquals("撤销 插入：你好世界", (out2 as UndoHistory.Outcome.Executed).announce)
        assertEquals(listOf("sel(4,4)", "delBefore(4)"), ap.calls)
    }

    // ---- 粘贴直接记账（0.7.41，if0n 定罪：粘贴快照到了但被 old==null 吞了） ----

    @Test
    fun directInsert_recordsAndUndoesWholeSegment() {
        // 空编辑框粘贴“你好世界”：直接记 Insert(4, …)，一下撤整段
        assertTrue(UndoHistory.recordDirectInsert(UndoHistoryPolicy.Entry.Insert(4, "你好世界")))
        val ap = FakeApplier()
        val out = UndoHistory.undo(ap, composing = false, textLengthUtf16 = 4) {}
        assertEquals("撤销 插入：你好世界", (out as UndoHistory.Outcome.Executed).announce)
        assertEquals(listOf("sel(4,4)", "delBefore(4)"), ap.calls)
    }

    @Test
    fun directInsert_roundTrip_noDoubleDelete() {
        // 粘贴→撤销→恢复→撤销→再撤销报空：一整段只记一条，不重复删
        UndoHistory.recordDirectInsert(UndoHistoryPolicy.Entry.Insert(4, "你好世界"))
        val ap = FakeApplier()
        assertTrue(UndoHistory.undo(ap, composing = false, textLengthUtf16 = 4) {} is UndoHistory.Outcome.Executed)
        assertTrue(UndoHistory.redo(ap, composing = false, textLengthUtf16 = 0) {} is UndoHistory.Outcome.Executed)
        assertTrue(UndoHistory.undo(ap, composing = false, textLengthUtf16 = 4) {} is UndoHistory.Outcome.Executed)
        val out = UndoHistory.undo(ap, composing = false, textLengthUtf16 = 0) {}
        assertTrue(out is UndoHistory.Outcome.Empty)
        assertEquals("没有可撤销的内容", out.announce)
    }

    @Test
    fun directInsert_observerDuplicate_skipped() {
        // 关键去重：直接记账后，观察者随后快照算出同一条 Insert——必须跳过不重复记，
        // 否则粘贴后要按两下撤销（第一下撤快照那条、第二下撤直接记那条，删两遍）
        UndoHistory.recordDirectInsert(UndoHistoryPolicy.Entry.Insert(4, "你好世界"))
        assertTrue(!UndoHistory.recordChange(change("", -1, -1, "你好世界", -1, -1)))
        val ap = FakeApplier()
        val out1 = UndoHistory.undo(ap, composing = false, textLengthUtf16 = 4) {}
        assertEquals("撤销 插入：你好世界", (out1 as UndoHistory.Outcome.Executed).announce)
        val out2 = UndoHistory.undo(ap, composing = false, textLengthUtf16 = 0) {}
        assertTrue(out2 is UndoHistory.Outcome.Empty)
    }

    @Test
    fun directInsert_observerDifferentEdit_recordsNormally() {
        // 期望不匹配时不吞别人的编辑：粘贴后用户又打了一个字，快照算出 Insert(5, "啊")——
        // 照常记；撤销先撤“啊”、再撤粘贴那段
        UndoHistory.recordDirectInsert(UndoHistoryPolicy.Entry.Insert(4, "你好世界"))
        assertTrue(UndoHistory.recordChange(change("你好世界", -1, -1, "你好世界啊", -1, -1)))
        val ap = FakeApplier()
        val out1 = UndoHistory.undo(ap, composing = false, textLengthUtf16 = 5) {}
        assertEquals("撤销 插入：啊", (out1 as UndoHistory.Outcome.Executed).announce)
        ap.calls.clear()
        val out2 = UndoHistory.undo(ap, composing = false, textLengthUtf16 = 4) {}
        assertEquals("撤销 插入：你好世界", (out2 as UndoHistory.Outcome.Executed).announce)
        assertEquals(listOf("sel(4,4)", "delBefore(4)"), ap.calls)
    }

    @Test
    fun directInsert_replace_selectionPaste() {
        // 有选区粘贴＝替换：直接记 Replace，撤销恢复被替的选区文本
        assertTrue(UndoHistory.recordDirectInsert(UndoHistoryPolicy.Entry.Replace(4, "ab", "你好")))
        val ap = FakeApplier()
        val out = UndoHistory.undo(ap, composing = false, textLengthUtf16 = 4) {}
        assertEquals("撤销 替换：ab", (out as UndoHistory.Outcome.Executed).announce)
        assertEquals(listOf("sel(4,4)", "delBefore(2)", "commit(ab)"), ap.calls)
    }

    @Test
    fun directInsert_clearsRedo() {
        // 直接记账是新编辑：照常清 redo（与 recordChange 同语义）
        assertTrue(UndoHistory.recordChange(change("", -1, -1, "你", -1, -1)))
        val ap = FakeApplier()
        assertTrue(UndoHistory.undo(ap, composing = false, textLengthUtf16 = 1) {} is UndoHistory.Outcome.Executed)
        UndoHistory.recordDirectInsert(UndoHistoryPolicy.Entry.Insert(4, "你好世界"))
        val out = UndoHistory.redo(ap, composing = false, textLengthUtf16 = 4) {}
        assertTrue(out is UndoHistory.Outcome.Empty)
    }

    @Test
    fun directInsert_clear_disarmsExpectation() {
        // 换框清栈时期望一并清：旧编辑框粘贴的期望不得吞掉新编辑框里恰好相同的编辑
        UndoHistory.recordDirectInsert(UndoHistoryPolicy.Entry.Insert(4, "你好世界"))
        UndoHistory.clear()
        assertTrue(UndoHistory.recordChange(change("", -1, -1, "你好世界", -1, -1)))
        val ap = FakeApplier()
        val out = UndoHistory.undo(ap, composing = false, textLengthUtf16 = 4) {}
        assertEquals("撤销 插入：你好世界", (out as UndoHistory.Outcome.Executed).announce)
    }
}
