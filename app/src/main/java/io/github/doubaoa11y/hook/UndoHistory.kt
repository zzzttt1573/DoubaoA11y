package io.github.doubaoa11y.hook

import android.os.SystemClock
import android.view.KeyEvent
import android.view.inputmethod.InputConnection
import io.github.doubaoa11y.UndoHistoryPolicy
import io.github.doubaoa11y.UndoHistoryPolicy.Entry
import io.github.doubaoa11y.UndoHistoryPolicy.Kind
import java.lang.ref.WeakReference

/**
 * 本地 30 步撤销/重做运行时引擎：
 * - 跳过 setComposingText 中间拼音态，只在最终 commitText / finishComposingText / 删除 / 清空 / 剪切 / 粘贴时记账；
 * - 热路径删除捕获仅读取局部窗口（getSelectedText / getTextBeforeCursor / getTextAfterCursor），不拷全文；
 * - 重放前校验目标区间文本一致性与 setSelection() 返回值，并用 beginBatchEdit 包裹原子重放；
 * - 收起键盘或切换输入框时立即清空历史栈；密码框或校验失配时自动降级系统撤销/重做。
 */
object UndoHistory {
    private const val LOCAL_CAPTURE_MAX = 256
    private val lock = Any()
    private val stack = UndoHistoryPolicy.Stack()

    @Volatile
    private var suppressDepth = 0

    @Volatile
    private var selStart = -1

    @Volatile
    private var selEnd = -1

    private var composingIc: WeakReference<InputConnection>? = null
    private var composingStart = -1
    private var composingReplaced = ""
    private var composingText = ""

    class PendingMutation(
        val op: String,
        val start: Int,
        val removed: String,
        val kind: Kind,
        val fromComposing: Boolean = false,
    )

    sealed class ReplayResult {
        class Applied(val speech: String) : ReplayResult()
        object Fallback : ReplayResult()
    }

    inline fun <T> suppressRecording(block: () -> T): T {
        beginSuppress()
        return try {
            block()
        } finally {
            endSuppress()
        }
    }

    @PublishedApi
    internal fun beginSuppress() {
        suppressDepth++
    }

    @PublishedApi
    internal fun endSuppress() {
        suppressDepth = (suppressDepth - 1).coerceAtLeast(0)
    }

    private fun recordingAllowed(): Boolean =
        suppressDepth <= 0 && A11yState.recording && InputPrivacy.mayRead() && !InputPrivacy.isCurrentPassword()

    fun clear(why: String) {
        synchronized(lock) {
            val had = stack.canUndo() || stack.canRedo() || composingText.isNotEmpty()
            stack.clear()
            resetComposingLocked()
            if (had) L.i("撤销历史已清空（$why）")
        }
    }

    fun onSelection(newStart: Int, newEnd: Int) {
        if (newStart >= 0 && newEnd >= 0) {
            selStart = newStart
            selEnd = newEnd
        }
    }

    fun hasUndo(): Boolean = synchronized(lock) { stack.canUndo() }
    fun hasRedo(): Boolean = synchronized(lock) { stack.canRedo() }

    /** 模块主动编辑动作（清空、剪切、粘贴、按句删除、选区删除等）显式入栈。 */
    fun recordExplicit(
        start: Int,
        removed: String,
        inserted: String,
        kind: Kind = Kind.ATOMIC,
    ) {
        if (!InputPrivacy.mayRead() || InputPrivacy.isCurrentPassword()) return
        if (start < 0 || (removed.isEmpty() && inserted.isEmpty()) || removed == inserted) return
        val now = SystemClock.uptimeMillis()
        synchronized(lock) {
            resetComposingLocked()
            stack.record(Entry(start, removed, inserted, kind, now))
            val endCaret = start + inserted.length
            selStart = endCaret
            selEnd = endCaret
        }
    }

    /** InputHooks before 阶段轻量捕获待变更信息（严禁无上限全文拷贝）。 */
    fun captureBefore(name: String, ic: InputConnection, args: Array<out Any?>): PendingMutation? {
        if (!recordingAllowed()) return null
        if (A11yState.readerOwnsEditor) return null
        return when (name) {
            "setComposingText" -> {
                synchronized(lock) {
                    if (composingText.isEmpty() || composingIc?.get() !== ic) {
                        val (lo, selected) = readSelectionBoundsAndText(ic)
                        if (lo >= 0) {
                            composingIc = WeakReference(ic)
                            composingStart = lo
                            composingReplaced = selected
                        }
                    }
                }
                null
            }
            "commitText" -> {
                val value = (args.firstOrNull() as? CharSequence)?.toString().orEmpty()
                val captured = synchronized(lock) {
                    if (composingIc?.get() === ic && composingStart >= 0) {
                        PendingMutation(
                            op = "commitText",
                            start = composingStart,
                            removed = composingReplaced,
                            kind = UndoHistoryPolicy.classifyInsert(value, composingReplaced),
                            fromComposing = true,
                        )
                    } else null
                }
                if (captured != null) return captured
                val (lo, selected) = readSelectionBoundsAndText(ic)
                if (lo < 0) return null
                PendingMutation(
                    op = "commitText",
                    start = lo,
                    removed = selected,
                    kind = if (value.isEmpty()) Kind.ATOMIC else UndoHistoryPolicy.classifyInsert(value, selected),
                )
            }
            "finishComposingText" -> {
                synchronized(lock) {
                    if (composingIc?.get() === ic && composingStart >= 0 &&
                        (composingText.isNotEmpty() || composingReplaced.isNotEmpty())
                    ) {
                        PendingMutation(
                            op = "finishComposingText",
                            start = composingStart,
                            removed = composingReplaced,
                            kind = Kind.ATOMIC,
                            fromComposing = true,
                        )
                    } else null
                }
            }
            "deleteSurroundingText", "deleteSurroundingTextInCodePoints", "sendKeyEvent" -> {
                val inComposing = synchronized(lock) { composingIc?.get() === ic && composingText.isNotEmpty() }
                if (inComposing) return null
                captureDeleteBefore(name, ic, args)
            }
            else -> null
        }
    }

    /** InputHooks after 阶段确认方法返回 true 后提交入栈。 */
    fun commitAfter(name: String, ic: InputConnection, args: Array<out Any?>, pending: PendingMutation?) {
        if (!recordingAllowed()) return
        val now = SystemClock.uptimeMillis()
        when (name) {
            "setComposingText" -> {
                val value = (args.firstOrNull() as? CharSequence)?.toString().orEmpty()
                synchronized(lock) {
                    if (value.isEmpty()) {
                        if (composingIc?.get() === ic && composingStart >= 0 && composingReplaced.isNotEmpty()) {
                            stack.record(Entry(composingStart, composingReplaced, "", Kind.ATOMIC, now))
                            selStart = composingStart
                            selEnd = composingStart
                        }
                        resetComposingLocked()
                    } else if (composingIc?.get() === ic && composingStart >= 0) {
                        composingText = value
                    } else {
                        val caret = currentCaret()
                        if (caret >= 0) {
                            composingIc = WeakReference(ic)
                            composingStart = caret
                            composingReplaced = ""
                            composingText = value
                        }
                    }
                }
            }
            "commitText" -> {
                val value = (args.firstOrNull() as? CharSequence)?.toString().orEmpty()
                synchronized(lock) {
                    resetComposingLocked()
                    val p = pending ?: return
                    if (value.isEmpty() && p.removed.isEmpty()) return
                    val kind = if (value.isEmpty()) Kind.ATOMIC else UndoHistoryPolicy.classifyInsert(value, p.removed)
                    stack.record(Entry(p.start, p.removed, value, kind, now))
                    val nextCaret = p.start + value.length
                    selStart = nextCaret
                    selEnd = nextCaret
                }
            }
            "finishComposingText" -> {
                synchronized(lock) {
                    val p = pending
                    val text = composingText
                    resetComposingLocked()
                    if (p == null) return
                    if (text.isEmpty() && p.removed.isEmpty()) return
                    stack.record(Entry(p.start, p.removed, text, Kind.ATOMIC, now))
                    val nextCaret = p.start + text.length
                    selStart = nextCaret
                    selEnd = nextCaret
                }
            }
            "deleteSurroundingText", "deleteSurroundingTextInCodePoints", "sendKeyEvent" -> {
                val p = pending ?: return
                if (p.removed.isEmpty() || p.start < 0) return
                synchronized(lock) {
                    stack.record(Entry(p.start, p.removed, "", p.kind, now))
                    selStart = p.start
                    selEnd = p.start
                }
            }
        }
    }

    /** 尝试用本地栈执行撤销；不可用或目标位置文本校验不匹配时返回 Fallback 交回系统撤销。 */
    fun tryUndo(ic: InputConnection, docText: String?, docOffset: Int): ReplayResult {
        if (!InputPrivacy.mayRead() || InputPrivacy.isCurrentPassword()) return ReplayResult.Fallback
        val entry = synchronized(lock) { stack.peekUndo() } ?: return ReplayResult.Fallback
        if (!verifyExpectedAt(ic, docText, docOffset, entry.start, entry.inserted, forUndo = true, entry = entry)) {
            L.w("本地撤销校验不匹配（start=${entry.start}，insertedLen=${entry.inserted.length}），清空本地栈并降级系统撤销")
            synchronized(lock) { stack.clear() }
            return ReplayResult.Fallback
        }
        val applied = replayChange(ic, entry.start, toDelete = entry.inserted, toInsert = entry.removed)
        if (!applied) return ReplayResult.Fallback
        synchronized(lock) {
            stack.commitUndo()
            resetComposingLocked()
            val nextCaret = entry.start + entry.removed.length
            selStart = nextCaret
            selEnd = nextCaret
        }
        val speech = UndoHistoryPolicy.formatUndoSpeech(entry, readable = true)
        L.i("本地撤销成功：start=${entry.start} 删=${entry.inserted.length} 补=${entry.removed.length}")
        return ReplayResult.Applied(speech)
    }

    /** 尝试用本地栈执行重做；不可用或目标位置文本校验不匹配时返回 Fallback 交回系统重做。 */
    fun tryRedo(ic: InputConnection, docText: String?, docOffset: Int): ReplayResult {
        if (!InputPrivacy.mayRead() || InputPrivacy.isCurrentPassword()) return ReplayResult.Fallback
        val entry = synchronized(lock) { stack.peekRedo() } ?: return ReplayResult.Fallback
        if (!verifyExpectedAt(ic, docText, docOffset, entry.start, entry.removed, forUndo = false, entry = entry)) {
            L.w("本地重做校验不匹配（start=${entry.start}，removedLen=${entry.removed.length}），清空本地栈并降级系统重做")
            synchronized(lock) { stack.clear() }
            return ReplayResult.Fallback
        }
        val applied = replayChange(ic, entry.start, toDelete = entry.removed, toInsert = entry.inserted)
        if (!applied) return ReplayResult.Fallback
        synchronized(lock) {
            stack.commitRedo()
            resetComposingLocked()
            val nextCaret = entry.start + entry.inserted.length
            selStart = nextCaret
            selEnd = nextCaret
        }
        val speech = UndoHistoryPolicy.formatRedoSpeech(entry, readable = true)
        L.i("本地重做成功：start=${entry.start} 删=${entry.removed.length} 补=${entry.inserted.length}")
        return ReplayResult.Applied(speech)
    }

    private fun verifyExpectedAt(
        ic: InputConnection,
        docText: String?,
        docOffset: Int,
        start: Int,
        expectedDelete: String,
        forUndo: Boolean,
        entry: Entry,
    ): Boolean {
        if (docText != null) {
            return if (forUndo) UndoHistoryPolicy.matchesForUndo(docText, docOffset, entry)
            else UndoHistoryPolicy.matchesForRedo(docText, docOffset, entry)
        }
        if (expectedDelete.isEmpty()) return start >= 0
        // 超长文档无完整快照时，用局部选中校验目标区间是否仍匹配 expectedDelete，绝不盲删
        return try {
            suppressRecording {
                val ok = ic.setSelection(start, start + expectedDelete.length)
                if (!ok) return@suppressRecording false
                val actual = ic.getSelectedText(0)?.toString()
                actual == expectedDelete
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun replayChange(ic: InputConnection, start: Int, toDelete: String, toInsert: String): Boolean {
        if (start < 0) return false
        return try {
            suppressRecording {
                TypingEcho.suppressDeleteFor(400L)
                var ok = false
                TypingEcho.suppressingInput {
                    val batched = try { ic.beginBatchEdit() } catch (_: Throwable) { false }
                    try {
                        var stepOk = true
                        if (toDelete.isNotEmpty()) {
                            val end = start + toDelete.length
                            val selOk = ic.setSelection(end, end)
                            if (!selOk) {
                                stepOk = false
                            } else {
                                val cp = toDelete.codePointCount(0, toDelete.length)
                                val deleted = try {
                                    ic.deleteSurroundingTextInCodePoints(cp, 0)
                                } catch (_: Throwable) {
                                    false
                                } || try {
                                    ic.deleteSurroundingText(toDelete.length, 0)
                                } catch (_: Throwable) {
                                    false
                                }
                                if (!deleted) stepOk = false
                            }
                        } else {
                            if (!ic.setSelection(start, start)) {
                                stepOk = false
                            }
                        }
                        if (stepOk && toInsert.isNotEmpty()) {
                            if (!ic.commitText(toInsert, 1)) {
                                stepOk = false
                            }
                        }
                        ok = stepOk
                    } finally {
                        if (batched) try { ic.endBatchEdit() } catch (_: Throwable) {}
                    }
                }
                ok
            }
        } catch (t: Throwable) {
            L.hookError("UndoHistory.replayChange", t)
            false
        }
    }

    private fun captureDeleteBefore(name: String, ic: InputConnection, args: Array<out Any?>): PendingMutation? {
        val (lo, selected) = readSelectionBoundsAndText(ic)
        if (selected.isNotEmpty() && lo >= 0) {
            return PendingMutation(name, lo, selected, Kind.ATOMIC)
        }
        val caret = lo
        if (caret < 0) return null
        return when (name) {
            "deleteSurroundingText" -> {
                val beforeLen = (args.getOrNull(0) as? Int ?: 0).coerceAtLeast(0)
                val afterLen = (args.getOrNull(1) as? Int ?: 0).coerceAtLeast(0)
                if (beforeLen == 0 && afterLen == 0) return null
                if (beforeLen > LOCAL_CAPTURE_MAX || afterLen > LOCAL_CAPTURE_MAX) return null
                val left = if (beforeLen > 0) safeBefore(ic, beforeLen) else ""
                val right = if (afterLen > 0) safeAfter(ic, afterLen) else ""
                val removed = left + right
                if (removed.isEmpty()) return null
                val start = (caret - left.length).coerceAtLeast(0)
                val kind = when {
                    left.isNotEmpty() && right.isEmpty() && left.codePointCount(0, left.length) == 1 ->
                        Kind.MERGEABLE_DELETE_LEFT
                    right.isNotEmpty() && left.isEmpty() && right.codePointCount(0, right.length) == 1 ->
                        Kind.MERGEABLE_DELETE_RIGHT
                    else -> Kind.ATOMIC
                }
                PendingMutation(name, start, removed, kind)
            }
            "deleteSurroundingTextInCodePoints" -> {
                val beforeCp = (args.getOrNull(0) as? Int ?: 0).coerceAtLeast(0)
                val afterCp = (args.getOrNull(1) as? Int ?: 0).coerceAtLeast(0)
                if (beforeCp == 0 && afterCp == 0) return null
                if (beforeCp > LOCAL_CAPTURE_MAX / 2 || afterCp > LOCAL_CAPTURE_MAX / 2) return null
                val leftRaw = if (beforeCp > 0) safeBefore(ic, (beforeCp * 2).coerceAtMost(LOCAL_CAPTURE_MAX)) else ""
                val rightRaw = if (afterCp > 0) safeAfter(ic, (afterCp * 2).coerceAtMost(LOCAL_CAPTURE_MAX)) else ""
                val left = takeLastCodePoints(leftRaw, beforeCp)
                val right = takeFirstCodePoints(rightRaw, afterCp)
                val removed = left + right
                if (removed.isEmpty()) return null
                val start = (caret - left.length).coerceAtLeast(0)
                val kind = when {
                    left.isNotEmpty() && right.isEmpty() && beforeCp == 1 -> Kind.MERGEABLE_DELETE_LEFT
                    right.isNotEmpty() && left.isEmpty() && afterCp == 1 -> Kind.MERGEABLE_DELETE_RIGHT
                    else -> Kind.ATOMIC
                }
                PendingMutation(name, start, removed, kind)
            }
            "sendKeyEvent" -> {
                val ev = args.firstOrNull() as? KeyEvent ?: return null
                if (ev.action != KeyEvent.ACTION_DOWN) return null
                when (ev.keyCode) {
                    KeyEvent.KEYCODE_DEL -> {
                        if (caret <= 0) return null
                        val left = takeLastCodePoints(safeBefore(ic, 2), 1)
                        if (left.isEmpty()) return null
                        PendingMutation(name, (caret - left.length).coerceAtLeast(0), left, Kind.MERGEABLE_DELETE_LEFT)
                    }
                    KeyEvent.KEYCODE_FORWARD_DEL -> {
                        val right = takeFirstCodePoints(safeAfter(ic, 2), 1)
                        if (right.isEmpty()) return null
                        PendingMutation(name, caret, right, Kind.MERGEABLE_DELETE_RIGHT)
                    }
                    else -> null
                }
            }
            else -> null
        }
    }

    private fun readSelectionBoundsAndText(ic: InputConnection): Pair<Int, String> {
        val s0 = selStart
        val s1 = selEnd
        val selected = try {
            ic.getSelectedText(0)?.toString().orEmpty()
        } catch (_: Throwable) {
            ""
        }
        val lo = when {
            s0 >= 0 && s1 >= 0 -> minOf(s0, s1)
            else -> -1
        }
        return lo to selected
    }

    private fun currentCaret(): Int {
        val s0 = selStart
        val s1 = selEnd
        return if (s0 >= 0 && s1 >= 0) minOf(s0, s1) else -1
    }

    private fun safeBefore(ic: InputConnection, n: Int): String = try {
        ic.getTextBeforeCursor(n, 0)?.toString().orEmpty()
    } catch (_: Throwable) {
        ""
    }

    private fun safeAfter(ic: InputConnection, n: Int): String = try {
        ic.getTextAfterCursor(n, 0)?.toString().orEmpty()
    } catch (_: Throwable) {
        ""
    }

    private fun takeLastCodePoints(s: String, count: Int): String {
        if (s.isEmpty() || count <= 0) return ""
        var idx = s.length
        var remain = count
        while (idx > 0 && remain > 0) {
            idx = Character.offsetByCodePoints(s, idx, -1)
            remain--
        }
        return s.substring(idx)
    }

    private fun takeFirstCodePoints(s: String, count: Int): String {
        if (s.isEmpty() || count <= 0) return ""
        val total = s.codePointCount(0, s.length)
        if (total <= count) return s
        val idx = Character.offsetByCodePoints(s, 0, count)
        return s.substring(0, idx)
    }

    private fun resetComposingLocked() {
        composingIc = null
        composingStart = -1
        composingReplaced = ""
        composingText = ""
    }
}
