package io.github.doubaoa11y.hook

/**
 * 自研历史栈纯逻辑（0.7.38 撤销批，深挖 work/undo-dig.md §六）：
 * 天坦 UndoLogManager 的同构复刻——双栈各深 30、新编辑清 redo、
 * 三类条目（offset＋文本），执行序列见 UndoHistory。
 *
 * 有意差异（深挖 §6.6，不许抄的三项已改）：
 * - 折叠用单段 diff（前后缀差值），不移植 DiffMatchPatch：一次变化
 *   恒一条记录，无丢段、无空串边角；两处不相邻同批变化合并成一大段
 *   替换，粒度粗但语义正确。
 * - offset 语义与天坦一致：Insert/Replace 的 offset＝新文本坐标下
 *   中段末端；Delete 的 offset＝新文本坐标下中段起点。offset 走
 *   UTF-16 String 下标（与 setSelection 同口径）；删多少个字走码点
 *   数（代理对／表情算 1），执行层换算。
 */
object UndoHistoryPolicy {

    /** 双栈容量（天坦同值）：满了踢最旧 */
    const val MAX_DEPTH = 30

    /** 栈条目三类（天坦 InsertLog/DelLog/UpdateLog 同构） */
    sealed class Entry {
        data class Insert(val offset: Int, val text: String) : Entry()
        data class Delete(val offset: Int, val text: String) : Entry()
        data class Replace(val offset: Int, val src: String, val dest: String) : Entry()
    }

    /**
     * 一次文本变化折叠成一条记录；无变化返回 null。
     * 前后缀差值：deleted＝旧文中段，inserted＝新文中段。
     */
    fun foldChange(oldText: String, newText: String): Entry? {
        if (oldText == newText) return null
        val prefix = commonPrefixLen(oldText, newText)
        val maxSuffix = minOf(oldText.length - prefix, newText.length - prefix)
        var suffix = 0
        while (suffix < maxSuffix && oldText[oldText.length - 1 - suffix] == newText[newText.length - 1 - suffix]) suffix++
        val deleted = oldText.substring(prefix, oldText.length - suffix)
        val inserted = newText.substring(prefix, newText.length - suffix)
        return when {
            deleted.isEmpty() -> Entry.Insert(prefix + inserted.length, inserted)
            inserted.isEmpty() -> Entry.Delete(prefix, deleted)
            else -> Entry.Replace(prefix + inserted.length, deleted, inserted)
        }
    }

    private fun commonPrefixLen(a: String, b: String): Int {
        val n = minOf(a.length, b.length)
        var i = 0
        while (i < n && a[i] == b[i]) i++
        return i
    }

    /**
     * 语音落字＋整理修正并成一步（0.7.40，用户亲定“一下撤干净”，纯逻辑）：
     * 栈顶是 Insert、紧接着的变化折叠为 Replace，且 Replace 的旧跨度
     * 完全落在 Insert 跨度内时，两条并成一条 Insert（净插入＝修正后
     * 的整句）。判定用净折叠：old0（旧文去掉 Insert 跨度）→新文折
     * 叠为纯 Insert 即并，否则 null。
     *
     * 证据（zkcp 三例，逐字核过）：整理修正的 Replace 其 src 都是
     * Insert 文本的中段子串（21/54、约 30/44、38/51 字），全量相等
     * 判据三例全漏——必须用跨度包含判据，不能只比 src == Insert 文本。
     * 边界（普通 Insert＋无关 Replace 不误并）：跨度越界、栈顶不是
     * Insert、中间隔了别的编辑（栈顶已不是那条 Insert）、Replace 触
     * 及 Insert 跨度之外、紧接着的变化不是 Replace，一律不并。
     * 手动即时改写同一跨度也会并（跨度判据不认来源，与“一次输入行为”
     * 同语义，见报告反方）。
     */
    fun tryMergeInsert(top: Entry?, oldText: String, newText: String): Entry.Insert? {
        // 并只认 Replace：纯插入／纯删除紧跟 Insert 不并
        if (foldChange(oldText, newText) !is Entry.Replace) return null
        val insert = top as? Entry.Insert ?: return null
        val start = insert.offset - insert.text.length
        if (start < 0 || insert.offset > oldText.length) return null
        // 栈顶跨度内容须与旧文对得上（栈过期时不并，不拿错位置开刀）
        if (oldText.substring(start, insert.offset) != insert.text) return null
        val old0 = oldText.removeRange(start, insert.offset)
        return foldChange(old0, newText) as? Entry.Insert
    }

    /**
     * 粘贴直接记账的条目（0.7.41）：doPaste 在粘贴成功后调——它知道
     * 粘贴前光标／选区与 clipText，不依赖观察者快照。offset 语义与
     * foldChange 一字相同（Insert／Replace 的 offset＝新文本坐标下
     * 中段末端），观察者随后快照算出的条目与它相等，去重才认得出来：
     * 无选区＝纯插入（offset＝粘贴点＋clip 长）；有选区＝替换
     * （offset＝选区起＋clip 长，src＝被替的选区文本）。
     */
    fun pasteEntry(selStart: Int, selEnd: Int, selectedText: String, clipText: String): Entry =
        if (selStart == selEnd) Entry.Insert(selStart + clipText.length, clipText)
        else Entry.Replace(selStart + clipText.length, selectedText, clipText)

    /**
     * 粘贴去重的一次性期望（0.7.41，纯逻辑）：直接记账后武装，观察者
     * 随后快照算出的第一条折叠记录到达时——与期望一致即消费并返回
     * true（调用方不重复记）；不一致即解除武装并返回 false（调用方
     * 照常记，不吞别人的编辑）。只认下一条，不认时间窗：粘贴快照约
     * 83ms 即到（if0n 实证），用户在它之前插不进一次编辑。
     */
    class DirectInsertExpectation {
        private var expected: Entry? = null

        fun arm(entry: Entry) {
            expected = entry
        }

        fun disarm() {
            expected = null
        }

        fun isArmed(): Boolean = expected != null

        fun check(entry: Entry): Boolean {
            val e = expected ?: return false
            expected = null
            return e == entry
        }
    }

    /** 双栈本体：undo 栈＋redo 栈（各深 MAX_DEPTH，满踢最旧） */
    class Stack {
        private val undo = ArrayDeque<Entry>()
        private val redo = ArrayDeque<Entry>()

        /** 记一条新编辑：推入 undo 栈，redo 栈立即清空（标准 undo/redo 语义） */
        fun record(entry: Entry) {
            undo.addLast(entry)
            while (undo.size > MAX_DEPTH) undo.removeFirst()
            redo.clear()
        }

        /** 并栈（0.7.40）：弹掉栈顶、按新编辑记一条（照常清 redo） */
        fun recordReplacingTop(entry: Entry) {
            undo.removeLastOrNull()
            record(entry)
        }

        fun peekUndo(): Entry? = undo.lastOrNull()

        /** 撤销确认（执行成功后才调）：弹出 undo 栈顶、推入 redo 栈 */
        fun commitUndo(): Entry? {
            val e = undo.removeLastOrNull() ?: return null
            redo.addLast(e)
            while (redo.size > MAX_DEPTH) redo.removeFirst()
            return e
        }

        fun peekRedo(): Entry? = redo.lastOrNull()

        /** 恢复确认（执行成功后才调）：弹出 redo 栈顶、推回 undo 栈 */
        fun commitRedo(): Entry? {
            val e = redo.removeLastOrNull() ?: return null
            undo.addLast(e)
            while (undo.size > MAX_DEPTH) undo.removeFirst()
            return e
        }

        /** 换输入框：双栈全清（天坦同款；不许留 editText 死字段式判定） */
        fun clear() {
            undo.clear()
            redo.clear()
        }

        val undoDepth: Int get() = undo.size
        val redoDepth: Int get() = redo.size
    }
}
