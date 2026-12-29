package io.github.doubaoa11y.hook

/**
 * 快照转发裁决（ours.12 定罪）：ours.2 解耦时 UndoRecorder 加了
 * 「文本相同早退」，杀掉组词→提交同文一跳——voiceBuffer 开时 flush
 * 以 setComposingText 写回（基线带组词区推进），finishComposingText
 * 后文本不变、组词区消失，旧模块靠剥组词算已提交差值记账，复合版
 * 早退后语音句永不进账。裁决改按已提交文本（剥组词）比对。
 */
object UndoRecorderPolicy {
    fun committed(text: String, compStart: Int, compEnd: Int): String {
        if (compStart < 0 || compEnd <= compStart) return text
        val s = compStart.coerceIn(0, text.length)
        val e = compEnd.coerceIn(0, text.length)
        if (s >= e) return text
        return text.removeRange(s, e)
    }

    fun shouldForward(
        oldText: String, oldCompStart: Int, oldCompEnd: Int,
        newText: String, newCompStart: Int, newCompEnd: Int,
    ): Boolean = committed(oldText, oldCompStart, oldCompEnd) !=
        committed(newText, newCompStart, newCompEnd)

    /** 补提/立基线快照的组词区：用最近一次 onUpdateSelection 的组词区，不恒 -1。 */
    fun captureComp(lastCompStart: Int, lastCompEnd: Int): Pair<Int, Int> =
        if (lastCompStart >= 0 && lastCompEnd > lastCompStart) lastCompStart to lastCompEnd
        else -1 to -1
}
