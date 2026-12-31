package io.github.doubaoa11y

import java.util.ArrayDeque

/**
 * 本地撤销/重做双栈核心策略（纯 Kotlin，无 Android/Xposed 依赖，便于 JVM 全分支测试）。
 *
 * 设计要点：
 * 1. 每条记录统一保存变更的【起始偏移 start】，彻底规避尾偏移在不等长替换重做时错删前文的问题；
 * 2. 撤销栈与重做栈各自上限 30 步；新编辑入栈时清空重做栈；
 * 3. 800ms 窗口内相邻的退格删除、向后删除以及连续英文/数字单字符输入自动合并为一步；
 *    中文选词、语音整句、粘贴、清空编辑框、按句删除、选区替换均为独立原子步；
 * 4. 播报采用“先全文内容，再动作”格式（不截断），如“你好已撤销”“你好已恢复”。
 */
object UndoHistoryPolicy {
    const val MAX_STEPS = 30
    const val MERGE_WINDOW_MS = 800L

    enum class Kind {
        ATOMIC,
        MERGEABLE_INSERT,
        MERGEABLE_DELETE_LEFT,
        MERGEABLE_DELETE_RIGHT,
    }

    data class Entry(
        val start: Int,
        val removed: String,
        val inserted: String,
        val kind: Kind,
        val timeMs: Long,
    ) {
        val isInsertOnly: Boolean get() = removed.isEmpty() && inserted.isNotEmpty()
        val isDeleteOnly: Boolean get() = removed.isNotEmpty() && inserted.isEmpty()
        val isReplace: Boolean get() = removed.isNotEmpty() && inserted.isNotEmpty()
    }

    @JvmStatic
    fun classifyInsert(inserted: String, removed: String): Kind {
        if (removed.isNotEmpty()) return Kind.ATOMIC
        if (inserted.length == 1) {
            val ch = inserted[0]
            if (ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '\'') {
                return Kind.MERGEABLE_INSERT
            }
        }
        return Kind.ATOMIC
    }

    @JvmStatic
    fun matchesForUndo(docText: String, docOffset: Int, entry: Entry): Boolean {
        val rel = entry.start - docOffset
        if (entry.inserted.isEmpty()) {
            return rel in 0..docText.length
        }
        return rel >= 0 && rel + entry.inserted.length <= docText.length &&
            docText.regionMatches(rel, entry.inserted, 0, entry.inserted.length)
    }

    @JvmStatic
    fun matchesForRedo(docText: String, docOffset: Int, entry: Entry): Boolean {
        val rel = entry.start - docOffset
        if (entry.removed.isEmpty()) {
            return rel in 0..docText.length
        }
        return rel >= 0 && rel + entry.removed.length <= docText.length &&
            docText.regionMatches(rel, entry.removed, 0, entry.removed.length)
    }

    @JvmStatic
    fun normalizeSpoken(text: String): String {
        if (text.isEmpty()) return ""
        val cpCount = text.codePointCount(0, text.length)
        if (cpCount == 1 && text.length == 1) {
            return when (text[0]) {
                ' ' -> "空格"
                '\n', '\r' -> "换行"
                '\t' -> "制表符"
                else -> text
            }
        }
        if (text.all { it == ' ' }) return "${cpCount}个空格"
        if (text.all { it == '\n' || it == '\r' }) {
            val lines = text.replace("\r\n", "\n").count { it == '\n' }.coerceAtLeast(1)
            return "${lines}个换行"
        }
        return text.replace("\r\n", "\n").replace("\n", "换行")
    }

    /** 撤销播报：先完整内容，再“已撤销”（撤回插入）或“已恢复”（撤回删除/替换）。 */
    @JvmStatic
    fun formatUndoSpeech(entry: Entry, readable: Boolean): String {
        if (!readable) return "已撤销"
        return when {
            entry.isInsertOnly -> {
                val spoken = normalizeSpoken(entry.inserted)
                if (spoken.isEmpty()) "已撤销" else "${spoken}已撤销"
            }
            else -> {
                val spoken = normalizeSpoken(entry.removed)
                if (spoken.isEmpty()) "已恢复" else "${spoken}已恢复"
            }
        }
    }

    /** 重做播报：先完整内容，再“已恢复”（重新写回内容）或“已删除”（重新删掉内容）。 */
    @JvmStatic
    fun formatRedoSpeech(entry: Entry, readable: Boolean): String {
        if (!readable) return "已恢复"
        return when {
            entry.isDeleteOnly -> {
                val spoken = normalizeSpoken(entry.removed)
                if (spoken.isEmpty()) "已删除" else "${spoken}已删除"
            }
            else -> {
                val spoken = normalizeSpoken(entry.inserted)
                if (spoken.isEmpty()) "已恢复" else "${spoken}已恢复"
            }
        }
    }

    class Stack @JvmOverloads constructor(
        private val maxSteps: Int = MAX_STEPS,
        private val mergeWindowMs: Long = MERGE_WINDOW_MS,
    ) {
        private val undo = ArrayDeque<Entry>()
        private val redo = ArrayDeque<Entry>()

        fun canUndo(): Boolean = undo.isNotEmpty()
        fun canRedo(): Boolean = redo.isNotEmpty()
        fun undoSize(): Int = undo.size
        fun redoSize(): Int = redo.size
        fun peekUndo(): Entry? = undo.peekLast()
        fun peekRedo(): Entry? = redo.peekLast()

        fun clear() {
            undo.clear()
            redo.clear()
        }

        fun record(entry: Entry) {
            if (entry.start < 0) return
            if (entry.removed.isEmpty() && entry.inserted.isEmpty()) return
            if (entry.removed == entry.inserted) return
            redo.clear()

            val last = undo.peekLast()
            val merged = if (last != null) tryMerge(last, entry) else null
            if (merged != null) {
                undo.removeLast()
                undo.addLast(merged)
                return
            }
            undo.addLast(entry)
            while (undo.size > maxSteps) undo.removeFirst()
        }

        fun commitUndo(): Entry? {
            val top = undo.pollLast() ?: return null
            redo.addLast(top)
            while (redo.size > maxSteps) redo.removeFirst()
            return top
        }

        fun commitRedo(): Entry? {
            val top = redo.pollLast() ?: return null
            undo.addLast(top)
            while (undo.size > maxSteps) undo.removeFirst()
            return top
        }

        private fun tryMerge(last: Entry, cur: Entry): Entry? {
            if (last.kind == Kind.ATOMIC || cur.kind != last.kind) return null
            val dt = cur.timeMs - last.timeMs
            if (dt < 0L || dt > mergeWindowMs) return null
            return when (cur.kind) {
                Kind.MERGEABLE_DELETE_LEFT -> {
                    if (last.inserted.isEmpty() && cur.inserted.isEmpty() &&
                        cur.start + cur.removed.length == last.start
                    ) {
                        Entry(
                            start = cur.start,
                            removed = cur.removed + last.removed,
                            inserted = "",
                            kind = Kind.MERGEABLE_DELETE_LEFT,
                            timeMs = cur.timeMs,
                        )
                    } else null
                }
                Kind.MERGEABLE_DELETE_RIGHT -> {
                    if (last.inserted.isEmpty() && cur.inserted.isEmpty() &&
                        cur.start == last.start
                    ) {
                        Entry(
                            start = last.start,
                            removed = last.removed + cur.removed,
                            inserted = "",
                            kind = Kind.MERGEABLE_DELETE_RIGHT,
                            timeMs = cur.timeMs,
                        )
                    } else null
                }
                Kind.MERGEABLE_INSERT -> {
                    if (last.removed.isEmpty() && cur.removed.isEmpty() &&
                        cur.start == last.start + last.inserted.length
                    ) {
                        Entry(
                            start = last.start,
                            removed = "",
                            inserted = last.inserted + cur.inserted,
                            kind = Kind.MERGEABLE_INSERT,
                            timeMs = cur.timeMs,
                        )
                    } else null
                }
                Kind.ATOMIC -> null
            }
        }
    }
}
