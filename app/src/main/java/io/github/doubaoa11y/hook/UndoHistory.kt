package io.github.doubaoa11y.hook

import android.view.inputmethod.InputConnection

/**
 * 撤销执行层（0.7.38 撤销批，深挖 work/undo-dig.md §六）：
 * 自研历史栈的运行时门面——记录（TextDeleteObserver 历史监听调
 * recordChange）＋执行（手势动作调 undo/redo）。
 *
 * 本对象不直接碰 Android 回调：回声抑制的装配（armEchoSkip /
 * suppressNext）由调用方 FullscreenActions 在 onBeforeExecute 里做
 * ——UndoHistory 须保持单测可跑（TextDeleteObserver 含 Handler，
 * 单测宿主跑不了），onBeforeExecute 只在真正执行前调一次（空栈／
 * 组词拒绝／边界失败时零次，见测试）。
 *
 * 执行序列（深挖 §2.1，天坦三类条目 IC 序列同构）：
 * - Insert(offset, text)：撤销＝setSelection(offset)＋删光标前 n 码点；
 *   恢复＝setSelection(offset－n)＋commitText(text)。
 * - Delete(offset, str)：撤销＝setSelection(offset)＋commitText(str)；
 *   恢复＝setSelection(offset)＋删光标后 n 码点。
 * - Replace(offset, src, dest)：撤销＝setSelection(offset)＋删光标前
 *   dest 码点＋commitText(src)；恢复＝setSelection(offset)＋删光标前
 *   src 码点＋commitText(dest)。
 * n 一律码点数（代理对／表情算 1）；offset 一律 UTF-16 下标。
 *
 * 有意差异（深挖 §6.6）：
 * - 失败不移栈、不报成功（天坦忽略返回值是怪癖，不许抄）：任一步
 *   返回 false 或抛异常即整体失败，栈原地不动，报「撤销失败」。
 * - 执行前边界校验：第一步 setSelection 的落点超出当前全文长即失败
 *   （栈过期兜底；Insert/Replace 恢复时落点是 offset−n，不是 offset）；
 *   全文文本比对不做——截断窗口下全文不可得，误杀风险大于收益，
 *   见报告反方 (d)。
 * - 恢复替换报 destStr（天坦报 srcStr 是原实现现状，恢复应报重放
 *   的那段才符合预期）。
 * - 播报长文本截断：X 超 50 字只报前 50 字＋「，共N字」（天坦无截断，
 *   整篇清空的撤销会全文播报；本模块段落移动已有同款截断先例）。
 *
 * 红线：绝不调 doUpClearAction(2)——引擎撤回路与自研撤销平行并存，
 * 自研撤销不恢复引擎清空账（产品口径见报告）。
 */
object UndoHistory {

    /** 一次快照变化（TextDeleteObserver 历史监听传）：组词区为 [start, end)，-1/-1 表无 */
    data class HistoryChange(
        val oldText: String,
        val oldCompStart: Int,
        val oldCompEnd: Int,
        val newText: String,
        val newCompStart: Int,
        val newCompEnd: Int,
        val truncated: Boolean,
    )

    /** 执行原语（InputConnection 的撤销子集）：测试用 FakeApplier 替，生产用 RealApplier */
    interface UndoApplier {
        fun setSelection(start: Int, end: Int): Boolean
        fun deleteBefore(codePoints: Int): Boolean
        fun deleteAfter(codePoints: Int): Boolean
        fun commit(text: String): Boolean
    }

    /** 生产适配器：setSelection 可注入（手势路传 setSelectionTimed，记镜像发出） */
    class RealApplier(
        private val ic: InputConnection,
        private val select: (start: Int, end: Int) -> Boolean = { s, e -> ic.setSelection(s, e) },
    ) : UndoApplier {
        override fun setSelection(start: Int, end: Int): Boolean = select(start, end)
        override fun deleteBefore(codePoints: Int): Boolean = ic.deleteSurroundingTextInCodePoints(codePoints, 0)
        override fun deleteAfter(codePoints: Int): Boolean = ic.deleteSurroundingTextInCodePoints(0, codePoints)
        override fun commit(text: String): Boolean = ic.commitText(text, 1)
    }

    /** 执行结果（announce 即播报文案，调用方只管 speak，不许静默） */
    sealed class Outcome(val announce: String) {
        class Empty(announce: String) : Outcome(announce)
        class RefusedComposing(announce: String) : Outcome(announce)
        class Executed(announce: String) : Outcome(announce)
        class Failed(announce: String) : Outcome(announce)
    }

    /** 播报长文本截断阈值（字） */
    private const val MAX_ANNOUNCE_CHARS = 50

    private val stack = UndoHistoryPolicy.Stack()

    /** 粘贴直接记账的去重期望（0.7.41）：武装后，观察者随后快照算出同一条即跳过 */
    private val expectedDirect = UndoHistoryPolicy.DirectInsertExpectation()

    /** 换输入框／键盘收起：双栈全清（TextDeleteObserver.reset 监听调）；武装的期望一并清——旧框粘贴的期望不得吞新框的编辑 */
    fun clear() {
        stack.clear()
        expectedDirect.disarm()
    }

    /**
     * 粘贴直接记账（0.7.41）：doPaste 在粘贴成功后调——它知道 clipText
     * 与粘贴前光标／选区，不依赖观察者快照进栈（if0n 定罪：粘贴快照到
     * 了但被 old==null 吞了）。记一条新编辑（照常清 redo）；同时武装
     * 一次性期望：观察者随后快照若算出同一条即消费跳过，不重复记。
     * 调用方须只在粘贴成功（ok 且 clipText 非空）且无组词时调。
     */
    fun recordDirectInsert(entry: UndoHistoryPolicy.Entry): Boolean {
        expectedDirect.arm(entry)
        stack.record(entry)
        return true
    }

    /**
     * 记录一次快照变化。组词区剥掉后算已提交文本差值：
     * - 新快照带组词区＝组词在途：不记（基线调用方已更新）；
     * - 旧带组词区、新不带＝组词结束上屏的那一跳：剥掉旧组词串后折叠
     *   （清候选只去组词串时已提交文本前后相等，自然不记）；
     * - 截断窗口不记（offset 归一化未做，P-undo-4 留后批）。
     * 返回是否记入栈。
     */
    fun recordChange(c: HistoryChange): Boolean {
        if (c.truncated) return false
        if (c.newCompStart >= 0 && c.newCompEnd > c.newCompStart) return false
        val oldCommitted = stripComposing(c.oldText, c.oldCompStart, c.oldCompEnd)
        val newCommitted = stripComposing(c.newText, c.newCompStart, c.newCompEnd)
        if (oldCommitted == newCommitted) return false
        val entry = UndoHistoryPolicy.foldChange(oldCommitted, newCommitted) ?: return false
        // 粘贴去重（0.7.41）：观察者随后快照算出同一条即消费跳过，不
        // 重复记；算出别的条即解除武装、照常记（直接记的那条仍在栈
        // 里，见报告 C 类——基线陈旧时快照可能折成 Replace 而非同一条 Insert）。
        if (expectedDirect.check(entry)) return false
        // 语音落字＋整理修正并成一步（0.7.40）：Replace 的旧跨度完全落
        // 在栈顶 Insert 跨度内时，净变化是纯插入——并成一条 Insert
        // （修正后的整句），一下撤干净；并不上时照常单记。
        if (entry is UndoHistoryPolicy.Entry.Replace) {
            val merged = UndoHistoryPolicy.tryMergeInsert(stack.peekUndo(), oldCommitted, newCommitted)
            if (merged != null) {
                stack.recordReplacingTop(merged)
                return true
            }
        }
        stack.record(entry)
        return true
    }

    private fun stripComposing(text: String, start: Int, end: Int): String {
        if (start < 0 || end <= start) return text
        val s = start.coerceIn(0, text.length)
        val e = end.coerceIn(0, text.length)
        if (s >= e) return text
        return text.removeRange(s, e)
    }

    /**
     * 撤销一次。applier 为 null（无 IC）按空栈计；textLengthUtf16 为
     * 当前全文长（UTF-16），null 时跳过边界校验。onBeforeExecute 只在
     * 真正执行前调一次（装配回声抑制用）。
     */
    fun undo(
        applier: UndoApplier?,
        composing: Boolean,
        textLengthUtf16: Int?,
        onBeforeExecute: () -> Unit = {},
    ): Outcome {
        if (composing) return Outcome.RefusedComposing("组词中不能撤销")
        val entry = stack.peekUndo() ?: return Outcome.Empty("没有可撤销的内容")
        val ap = applier ?: return Outcome.Empty("没有可撤销的内容")
        val steps = undoSteps(entry)
        if (textLengthUtf16 != null && !firstStepInBounds(steps, textLengthUtf16)) {
            return Outcome.Failed("撤销失败")
        }
        onBeforeExecute()
        if (!runSteps(ap, steps)) return Outcome.Failed("撤销失败")
        stack.commitUndo()
        return Outcome.Executed(undoAnnounce(entry))
    }

    /** 恢复一次（与 undo 对称） */
    fun redo(
        applier: UndoApplier?,
        composing: Boolean,
        textLengthUtf16: Int?,
        onBeforeExecute: () -> Unit = {},
    ): Outcome {
        if (composing) return Outcome.RefusedComposing("组词中不能恢复")
        val entry = stack.peekRedo() ?: return Outcome.Empty("没有可恢复的内容")
        val ap = applier ?: return Outcome.Empty("没有可恢复的内容")
        val steps = redoSteps(entry)
        if (textLengthUtf16 != null && !firstStepInBounds(steps, textLengthUtf16)) {
            return Outcome.Failed("恢复失败")
        }
        onBeforeExecute()
        if (!runSteps(ap, steps)) return Outcome.Failed("恢复失败")
        stack.commitRedo()
        return Outcome.Executed(redoAnnounce(entry))
    }

    /**
     * 来回切（0.7.38 返工，用户 2026-11-20 亲定）：一个手势绑撤销＋恢复。
     * 分支先定（按下去那一刻的栈状态）：undo 栈非空就撤销；undo 空、
     * redo 非空就恢复；两栈都空报「没有可撤销的内容」（不静默）。
     * 组词门按分支（委托给 undo()/redo()，各带自己的拒绝文案）：
     * 走撤销分支组词中报「组词中不能撤销」，走恢复分支报「组词中
     * 不能恢复」。两栈都空时无分支可走，组词中也报空栈。
     * 缺口（见报告反方）：只在 undo 栈空时才恢复，中途按多一步不能
     * 往前回——由单独的恢复动作 REDO_LAST_EDIT 兜底。
     */
    fun toggle(
        applier: UndoApplier?,
        composing: Boolean,
        textLengthUtf16: Int?,
        onBeforeExecute: () -> Unit = {},
    ): Outcome {
        if (stack.peekUndo() != null) return undo(applier, composing, textLengthUtf16, onBeforeExecute)
        if (stack.peekRedo() != null) return redo(applier, composing, textLengthUtf16, onBeforeExecute)
        return Outcome.Empty("没有可撤销的内容")
    }

    /**
     * 边界校验：第一步 setSelection 的落点须落在当前全文内（栈过期
     * 兜底；内容比对不做，见反方 (d)）。注意 Insert/Replace 的 offset
     * 是“新文本坐标下中段末端”——恢复时第一步落点是 offset−n 而不
     * 是 offset（撤销后文本已变短），按 offset 校验会误杀恢复。
     */
    private fun firstStepInBounds(steps: List<Step>, textLength: Int): Boolean {
        val first = steps.firstOrNull() as? Step.SetSelection ?: return true
        return first.start in 0..textLength
    }

    private sealed class Step {
        data class SetSelection(val start: Int, val end: Int) : Step()
        data class DeleteBefore(val codePoints: Int) : Step()
        data class DeleteAfter(val codePoints: Int) : Step()
        data class Commit(val text: String) : Step()
    }

    private fun undoSteps(e: UndoHistoryPolicy.Entry): List<Step> = when (e) {
        is UndoHistoryPolicy.Entry.Insert ->
            listOf(Step.SetSelection(e.offset, e.offset), Step.DeleteBefore(codePoints(e.text)))
        is UndoHistoryPolicy.Entry.Delete ->
            listOf(Step.SetSelection(e.offset, e.offset), Step.Commit(e.text))
        is UndoHistoryPolicy.Entry.Replace ->
            listOf(Step.SetSelection(e.offset, e.offset), Step.DeleteBefore(codePoints(e.dest)), Step.Commit(e.src))
    }

    private fun redoSteps(e: UndoHistoryPolicy.Entry): List<Step> = when (e) {
        is UndoHistoryPolicy.Entry.Insert ->
            listOf(Step.SetSelection((e.offset - codePoints(e.text)).coerceAtLeast(0), (e.offset - codePoints(e.text)).coerceAtLeast(0)), Step.Commit(e.text))
        is UndoHistoryPolicy.Entry.Delete ->
            listOf(Step.SetSelection(e.offset, e.offset), Step.DeleteAfter(codePoints(e.text)))
        is UndoHistoryPolicy.Entry.Replace ->
            listOf(Step.SetSelection(e.offset, e.offset), Step.DeleteBefore(codePoints(e.src)), Step.Commit(e.dest))
    }

    private fun runSteps(ap: UndoApplier, steps: List<Step>): Boolean {
        for (step in steps) {
            val ok = try {
                when (step) {
                    is Step.SetSelection -> ap.setSelection(step.start, step.end)
                    is Step.DeleteBefore -> ap.deleteBefore(step.codePoints)
                    is Step.DeleteAfter -> ap.deleteAfter(step.codePoints)
                    is Step.Commit -> ap.commit(step.text)
                }
            } catch (_: Throwable) {
                false
            }
            if (!ok) return false
        }
        return true
    }

    private fun codePoints(text: String): Int = text.codePointCount(0, text.length)

    private fun undoAnnounce(e: UndoHistoryPolicy.Entry): String = when (e) {
        is UndoHistoryPolicy.Entry.Insert -> "撤销 插入：${spoken(e.text)}"
        is UndoHistoryPolicy.Entry.Delete -> "撤销 删除：${spoken(e.text)}"
        is UndoHistoryPolicy.Entry.Replace -> "撤销 替换：${spoken(e.src)}"
    }

    private fun redoAnnounce(e: UndoHistoryPolicy.Entry): String = when (e) {
        is UndoHistoryPolicy.Entry.Insert -> "恢复 插入：${spoken(e.text)}"
        is UndoHistoryPolicy.Entry.Delete -> "恢复 删除：${spoken(e.text)}"
        // 有意偏离天坦（天坦恢复替换报 srcStr）：恢复播报应报重放的 dest
        is UndoHistoryPolicy.Entry.Replace -> "恢复 替换：${spoken(e.dest)}"
    }

    /** X 过符号读法；超长截断前 50 字＋总字数（天坦无截断，本模块段落移动同款） */
    private fun spoken(text: String): String {
        val s = Names.spokenPure(text)
        return if (s.length > MAX_ANNOUNCE_CHARS) {
            s.take(MAX_ANNOUNCE_CHARS) + "，共${text.length}字"
        } else {
            s
        }
    }
}
