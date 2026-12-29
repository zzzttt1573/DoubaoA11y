package io.github.doubaoa11y.hook

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory

/**
 * 撤销历史记录侧（复合版 ours.2，解耦自 fork TextDeleteObserver 的
 * 历史监听）：onUpdateSelection 驱动，后台单线程异步提取全文快照，
 * 与基线差值喂 [UndoHistory.recordChange]。组词/截断/回声裁决在
 * UndoHistory 与本类 echoSkip，不碰上游删字播报（TypingEcho 独立）。
 *
 * - 首快照只立基线不记账；换输入框清双栈并重立基线。
 * - 撤销/恢复执行前武装 echoSkip：下一次文本变化只更新基线不记账，
 *   1000ms 未消耗自动解除（执行失败不吞随后真实编辑）。
 * - 提取过期（代际落后）丢弃并补提一次最新，防连打丢账。
 * - 密码框不读（InputPrivacy 门），全文超上限按截断不记。
 */
object UndoRecorder {

    private const val MAX_TEXT = 20_000
    private const val ECHO_SKIP_MS = 1000L

    private val main = Handler(Looper.getMainLooper())
    private val extractor = Executors.newSingleThreadExecutor(ThreadFactory { r ->
        Thread(r, "UndoRecorder").apply { isDaemon = true }
    })

    private data class Baseline(val text: String, val compStart: Int, val compEnd: Int)

    @Volatile
    private var baseline: Baseline? = null
    @Volatile
    private var latestGen = 0L
    @Volatile
    private var extractionQueued = false
    @Volatile
    private var echoSkipArmed = false
    @Volatile
    private var echoSkipUntil = 0L

    /** 换输入框：清双栈、清基线、清回声武装。 */
    fun reset() {
        UndoHistory.clear()
        baseline = null
        echoSkipArmed = false
        latestGen++
    }

    /** 会话开始立基线（基线未立时提取一次，只立不记）。 */
    fun primeBaseline() {
        if (baseline != null || extractionQueued) return
        submit(latestGen)
    }

    /** 撤销/恢复执行前武装回声跳过（UndoHistory onBeforeExecute 调）。 */
    fun armEchoSkip() {
        echoSkipArmed = true
        echoSkipUntil = SystemClock.uptimeMillis() + ECHO_SKIP_MS
    }

    /** onUpdateSelection 到达：组词区随回调参数传入，提取快照差值记账。 */
    fun onSelection(candStart: Int, candEnd: Int) {
        if (!InputPrivacy.mayRead() || InputPrivacy.isCurrentPassword()) return
        val gen = ++latestGen
        submit(gen, candStart, candEnd)
    }

    private fun submit(gen: Long, candStart: Int = -1, candEnd: Int = -1) {
        if (extractionQueued) return
        val ic = ViewA11yHooks.service?.currentInputConnection ?: return
        extractionQueued = true
        extractor.execute {
            var snap: Baseline? = null
            var truncated = false
            try {
                val et = ic.getExtractedText(ExtractedTextRequest(), 0)
                val text = et?.text?.toString()
                if (text != null) {
                    truncated = text.length > MAX_TEXT ||
                        (et.partialStartOffset ?: 0) > 0
                    snap = Baseline(text, candStart, candEnd)
                }
            } catch (t: Throwable) {
                L.hookError("UndoRecorder.extract", t)
            }
            main.post {
                extractionQueued = false
                if (gen != latestGen) {
                    // 过期快照丢弃，补提最新一次防丢账
                    submit(latestGen, candStart, candEnd)
                    return@post
                }
                val s = snap ?: return@post
                val old = baseline
                baseline = s
                if (old == null) return@post
                if (old.text == s.text) return@post
                if (echoSkipArmed && SystemClock.uptimeMillis() <= echoSkipUntil) {
                    echoSkipArmed = false
                    return@post
                }
                echoSkipArmed = false
                UndoHistory.recordChange(
                    UndoHistory.HistoryChange(
                        oldText = old.text,
                        oldCompStart = old.compStart,
                        oldCompEnd = old.compEnd,
                        newText = s.text,
                        newCompStart = s.compStart,
                        newCompEnd = s.compEnd,
                        truncated = truncated,
                    )
                )
            }
        }
    }

    /** 当前全文长（撤销边界校验用）；读不到返回 null 跳过校验。 */
    fun textLength(ic: InputConnection?): Int? {
        if (ic == null || !InputPrivacy.mayRead() || InputPrivacy.isCurrentPassword()) return null
        return try {
            ic.getExtractedText(ExtractedTextRequest(), 0)?.text?.length
        } catch (_: Throwable) {
            null
        }
    }
}
