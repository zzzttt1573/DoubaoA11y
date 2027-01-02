package io.github.doubaoa11y.hook

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import java.util.WeakHashMap

/** 统一文本回声（天坦全屏屏蔽 / 点明整屏穿透静默 16/8192 期间）。只读操作成功后确认的变化，密码框和无法查询的编辑器保守不补读。 */
object TypingEcho {
    private val main = Handler(Looper.getMainLooper())
    private val composing = WeakHashMap<InputConnection, Composing>()
    var session = 0L
        private set
    private var deletion: PendingDelete? = null
    private var suppressDeleteUntil = 0L
    private var suppressInputUntil = 0L
    private var suppressInputSyncDepth = 0
    data class Snapshot(
        val text: String,
        val selectionStart: Int = -1,
        val selectionEnd: Int = -1,
        val selectedOnly: String? = null,
    )
    private data class Composing(val start: Int, val inserted: String, val confirmedBody: String) {
        fun validIn(body: String): Boolean = body == confirmedBody && start >= 0 &&
            start + inserted.length <= body.length && body.regionMatches(start, inserted, 0, inserted.length)
    }
    private data class PendingDelete(val session: Long, val connection: InputConnection, val before: Snapshot)
    private val enabled: Boolean
        get() = A11yState.recording && !Speaker.readerWillSpeak() &&
            ViewA11yHooks.service?.currentInputEditorInfo != null
    fun observing(): Boolean = enabled
    private fun inputSuppressed(): Boolean = suppressInputSyncDepth > 0 || SystemClock.uptimeMillis() < suppressInputUntil
    private fun deleteSuppressed(): Boolean = SystemClock.uptimeMillis() < suppressDeleteUntil
    fun suppressDeleteFor(ms: Long = 220L) {
        suppressDeleteUntil = SystemClock.uptimeMillis() + ms
        deletion = null
        main.removeCallbacks(readDeletion)
    }
    fun suppressInputFor(ms: Long = 300L) {
        suppressInputUntil = SystemClock.uptimeMillis() + ms
    }
    inline fun suppressingInput(block: () -> Unit) {
        beginSuppressInputSync()
        try {
            block()
        } finally {
            endSuppressInputSync()
        }
    }
    @PublishedApi internal fun beginSuppressInputSync() { suppressInputSyncDepth++ }
    @PublishedApi internal fun endSuppressInputSync() { suppressInputSyncDepth = (suppressInputSyncDepth - 1).coerceAtLeast(0) }
    fun snapshotForInput(ic: InputConnection): Snapshot? {
        if (!enabled || inputSuppressed() || !InputPrivacy.mayRead()) return null
        return readSnapshot(ic)
    }
    fun snapshotForDelete(ic: InputConnection): Snapshot? {
        if (!enabled || deleteSuppressed() || !InputPrivacy.mayRead()) return null
        return readSnapshot(ic)
    }
    /** 豆包在存在选区时按键盘删除键会走 commitText("", 1)；超长文档无法整篇快照时退回读取选中文本。 */
    fun snapshotForEmptyCommit(ic: InputConnection): Snapshot? {
        if (!enabled || deleteSuppressed() || !InputPrivacy.mayRead()) return null
        readSnapshot(ic)?.let { return it }
        if (A11yState.readerOwnsEditor) return null
        val selected = try {
            ic.getSelectedText(0)?.toString()
        } catch (_: Throwable) {
            null
        }
        return if (!selected.isNullOrEmpty()) Snapshot("", -1, -1, selectedOnly = selected) else null
    }
    fun emptyCommit(ic: InputConnection, before: Snapshot?) {
        val previous = composing.remove(ic)
        Voice.acceptConfirmedCommit("")
        if (!enabled || before == null || deleteSuppressed() || !InputPrivacy.mayRead()) return
        if (before.selectedOnly != null) {
            deleted(ic, before)
            return
        }
        val hadSelection = before.selectionStart >= 0 && before.selectionEnd >= 0 &&
            before.selectionStart != before.selectionEnd
        if (!hadSelection) {
            val after = snapshot(ic) ?: return
            val change = EchoTextChange.between(before.text, after.text)
            if (!EchoTextChange.shouldEchoEmptyCommit(
                    hadSelection = false,
                    hadComposing = previous != null,
                    engineTyping = Candidates.engineTyping(),
                    removed = change.removed,
                    inserted = change.inserted,
                )
            ) return
        }
        deleted(ic, before)
    }
    fun snapshot(ic: InputConnection): Snapshot? {
        if (!observing() || !InputPrivacy.mayRead()) return null
        return readSnapshot(ic)
    }
    fun readerWrite(ic: InputConnection, name: String, argument: String, started: Long) {
        if (session != started || !A11yState.readerOwnsEditor || ic !== ViewA11yHooks.service?.currentInputConnection ||
            !enabled || inputSuppressed() || !InputPrivacy.mayRead() || InputPrivacy.isCurrentPassword()) return
        composing.remove(ic)
        if (argument.isEmpty()) return
        val commit = name == "commitText"
        if (Voice.acceptSuccessfulWrite(argument, commit)) return
        if (commit) Speaker.echo(argument)
    }

    private fun readSnapshot(ic: InputConnection): Snapshot? {
        if (A11yState.readerOwnsEditor) return null
        return try {
            val request = ExtractedTextRequest().apply { hintMaxChars = 8192; hintMaxLines = 100 }
            val value = ic.getExtractedText(request, 0) ?: return null
            if (value.startOffset != 0 || value.partialStartOffset >= 0) return null
            val text = value.text?.toString() ?: return null
            if (text.length > 8192) null else Snapshot(text, value.selectionStart, value.selectionEnd)
        } catch (_: Throwable) { null }
    }
    fun reset() { session++; composing.clear(); deletion = null; suppressDeleteUntil = 0L; suppressInputUntil = 0L; main.removeCallbacks(readDeletion) }
    fun successful(ic: InputConnection, name: String, argument: String, before: Snapshot?) {
        if (!enabled || !InputPrivacy.mayRead()) return
        if (inputSuppressed()) return
        if (name == "finishComposingText") {
            val value = composing.remove(ic) ?: return
            if (snapshot(ic)?.text?.let { value.validIn(it) } != true) return
            if (!Voice.acceptSuccessfulWrite(value.inserted, true)) Speaker.echo(value.inserted)
            return
        }
        val previous = if (name == "commitText") composing.remove(ic) else composing[ic]
        val old = before ?: return
        val after = snapshot(ic) ?: return
        val change = EchoTextChange.between(old.text, after.text)
        if (change.inserted.isEmpty()) {
            // 正文不变的 commit 只有匹配此前确认的同一组字段才可补读。
            // 先交给语音事务处理，避免语音组字+确认又被普通输入路径重复朗读。
            if (name == "commitText" && old.text == after.text && previous?.validIn(old.text) == true &&
                argument == previous.inserted && argument.isNotEmpty()) {
                if (!Voice.acceptSuccessfulWrite(previous.inserted, true))
                    Speaker.echo(previous.inserted)
            } else if (name == "commitText") Voice.acceptConfirmedCommit(argument)
            return
        }
        // 用确切替换位置与完整正文验证累计组字，不能靠 contains 命中别处旧文字。
        val record = confirmedComposition(old, after, argument, previous, change.inserted)
        val confirmed = record.inserted
        if (name == "setComposingText") composing[ic] = record
        if (Voice.acceptSuccessfulWrite(confirmed, name == "commitText")) return
        if (name == "commitText") Speaker.echo(confirmed)
    }
    private fun matchesReplaced(before: String, start: Int, end: Int, replacement: String, after: String): Boolean {
        if (start < 0 || end < start || end > before.length) return false
        val expectedLen = before.length - (end - start) + replacement.length
        if (after.length != expectedLen) return false
        if (start > 0 && !before.regionMatches(0, after, 0, start)) return false
        if (replacement.isNotEmpty() && !after.regionMatches(start, replacement, 0, replacement.length)) return false
        val tailLen = before.length - end
        return tailLen <= 0 || before.regionMatches(end, after, start + replacement.length, tailLen)
    }

    private fun confirmedComposition(before: Snapshot, after: Snapshot, argument: String,
        previous: Composing?, actualDelta: String): Composing {
        if (previous?.validIn(before.text) == true &&
            matchesReplaced(before.text, previous.start, previous.start + previous.inserted.length, argument, after.text))
            return Composing(previous.start, argument, after.text)
        val start = minOf(before.selectionStart, before.selectionEnd)
        val end = maxOf(before.selectionStart, before.selectionEnd)
        if (start >= 0 && end <= before.text.length &&
            matchesReplaced(before.text, start, end, argument, after.text))
            return Composing(start, argument, after.text)
        // 无可验证的组字或选区位置时，只记实际新增的差异段。
        var at = 0
        while (at < before.text.length && at < after.text.length && before.text[at] == after.text[at]) at++
        if (at > 0 && at < after.text.length && Character.isLowSurrogate(after.text[at]) && Character.isHighSurrogate(after.text[at - 1])) at--
        return Composing(at, actualDelta, after.text)
    }
    fun deleted(ic: InputConnection, before: Snapshot?) {
        if (!enabled || before == null || SystemClock.uptimeMillis() < suppressDeleteUntil) return
        val existing = deletion
        if (existing?.session != session || existing.connection !== ic ||
            (existing.before.selectedOnly != null && before.selectedOnly == null)) {
            deletion = PendingDelete(session, ic, before)
        }
        main.removeCallbacks(readDeletion)
        main.postDelayed(readDeletion, 55)
    }
    private val readDeletion = Runnable {
        val pending = deletion ?: return@Runnable
        deletion = null
        if (!enabled || pending.session != session || SystemClock.uptimeMillis() < suppressDeleteUntil) return@Runnable
        val removed = if (pending.before.selectedOnly != null) {
            val remaining = try {
                if (A11yState.readerOwnsEditor || !InputPrivacy.mayRead()) null
                else pending.connection.getSelectedText(0)?.toString()
            } catch (_: Throwable) {
                null
            }
            if (!remaining.isNullOrEmpty()) return@Runnable
            pending.before.selectedOnly
        } else {
            val after = snapshot(pending.connection) ?: return@Runnable
            val change = EchoTextChange.between(pending.before.text, after.text)
            if (change.removed.isEmpty() || change.inserted.isNotEmpty()) return@Runnable
            change.removed
        }
        val n = removed.codePointCount(0, removed.length)
        val removedLabel = GestureSpeechFormat.formatRemoved(removed) { Names.spoken(it) }
        Speaker.echo(GestureSpeechFormat.deleted(removedLabel, n))
    }
    /** 语音输入完成后按“语音输入上屏时朗读”开关补读上屏结果（遵守密码框门控，不再仅限天坦屏蔽态）。 */
    fun voiceResult(text: String) {
        if (Config.b("speakVoiceCommit") && A11yState.recording && InputPrivacy.mayRead() && !InputPrivacy.isCurrentPassword()) {
            Speaker.echo(text)
        }
    }
}
