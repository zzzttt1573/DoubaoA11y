package io.github.doubaoa11y.hook

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory

/**
 * 撤销历史记录侧（复合版 ours.2 解耦自 fork TextDeleteObserver，
 * ours.8 补回解耦时漏掉的语音首句三件套）：onUpdateSelection 驱动，
 * 后台单线程异步提取全文快照，与基线差值喂 [UndoHistory.recordChange]。
 *
 * ours.8 病根：ours.2 只搬了快照差值，漏了旧模块 0.7.40/0.7.41 的
 * 首句修——primeBaseline 从没被调用、reset 后首快照无条件吞、语音
 * 定稿后无补提。语音落字正好撞基线重建（键盘收起/重开、会话开始），
 * 第一句被当「本来就有的字」吞掉，后续每句同理（每轮语音都经历
 * 一次 reset/首快照）。修法照旧模块：
 * - 同框 reset 保留旧基线（PendingBaseline），首快照拿它作 old 补记；
 *   换框丢弃并清双栈，同框保留双栈。
 * - 会话开始主动立基线（primeBaselineIfNeeded），在用户能动手之前
 *   把当前文本立为基线；有保留基线时不立（防消费补记）。
 * - 语音定稿后 500ms 补提一次（requestPostFinalCapture）：落字未必
 *   触发 onUpdateSelection，补提把落字抓进快照差值记账。
 *
 * 其余口径不变：撤销/恢复回声跳过 1000ms、提取过期丢弃补提、
 * 密码框不读、全文超上限按截断不记。
 */
object UndoRecorder {

    private const val MAX_TEXT = 20_000
    private const val ECHO_SKIP_MS = 1000L

    /** 定稿后补提延迟（0.7.41）：500ms 两头盖住落字与整理回填。 */
    const val POST_FINAL_CAPTURE_DELAY_MS = 500L

    private val main = Handler(Looper.getMainLooper())
    private val extractor = Executors.newSingleThreadExecutor(ThreadFactory { r ->
        Thread(r, "UndoRecorder").apply { isDaemon = true }
    })

    private data class Baseline(
        val text: String,
        val compStart: Int,
        val compEnd: Int,
        val truncated: Boolean = false,
    )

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
    @Volatile
    private var lastCompStart = -1
    @Volatile
    private var lastCompEnd = -1

    /** reset 后首快照的基线保留（0.7.40 首句修） */
    private val pendingBaseline = PendingBaseline()

    /** 编辑器身份跟踪（0.7.40 同框判定） */
    private val inputIdentity = InputIdentityTracker()

    /**
     * onStartInputView 到达：记编辑器身份，返回同框裁决
     * （restarting＋身份比对，任一说不同即算换框，安全方向）。
     */
    fun noteInputStart(
        packageName: String?,
        fieldId: Int,
        fieldName: String?,
        inputType: Int,
        restarting: Boolean,
    ): SameEditorVerdict = inputIdentity.noteStart(
        InputIdentity(packageName, fieldId, fieldName, inputType),
        restarting,
    )

    /**
     * 基线重置（换输入框/键盘收起）：同框保留旧基线与双栈，
     * 换框丢弃保留并清双栈。键盘收起传 sameEditor=true 乐观保留，
     * 下一次换输入框时再裁决。
     */
    fun reset(sameEditor: Boolean = false) {
        pendingBaseline.onReset(
            sameEditor,
            baseline?.let { PendingBaseline.Old(it.text, it.compStart, it.compEnd, it.truncated) },
        )
        baseline = null
        echoSkipArmed = false
        lastCompStart = -1
        lastCompEnd = -1
        latestGen++
        if (!sameEditor) UndoHistory.clear()
    }

    /**
     * 会话开始主动立基线（0.7.41 首句捕获）：基线未立且无保留时
     * 立即提取一次，只立基线不记账；有保留时不立，防消费补记。
     */
    fun primeBaselineIfNeeded() {
        if (!shouldPrimeBaseline(baseline != null, pendingBaseline.hasPending(), Config.b("moduleOn"))) return
        if (extractionQueued) return
        val (cs, ce) = UndoRecorderPolicy.captureComp(lastCompStart, lastCompEnd)
        submit(latestGen, cs, ce)
    }

    /**
     * 语音定稿后补提（0.7.41）：500ms 后主动提取一次，把落字抓进
     * 快照差值；重复快照差值为空即不记，整理回填由并栈接住。
     */
    fun requestPostFinalCapture() {
        if (!Config.b("moduleOn")) return
        L.a("撤销定稿补提 延迟=${POST_FINAL_CAPTURE_DELAY_MS}ms")
        main.postDelayed({ captureWithRetry(3) }, POST_FINAL_CAPTURE_DELAY_MS)
    }

    private fun captureWithRetry(left: Int) {
        if (!extractionQueued) {
            val (cs, ce) = UndoRecorderPolicy.captureComp(lastCompStart, lastCompEnd)
            submit(latestGen, cs, ce)
        } else if (left > 0) {
            L.a("撤销补提排队重试 剩=$left")
            main.postDelayed({ captureWithRetry(left - 1) }, 300L)
        } else {
            L.a("撤销补提放弃 提取一直排队")
        }
    }

    /** 撤销/恢复执行前武装回声跳过（UndoHistory onBeforeExecute 调）。 */
    fun armEchoSkip() {
        echoSkipArmed = true
        echoSkipUntil = SystemClock.uptimeMillis() + ECHO_SKIP_MS
    }

    /** onUpdateSelection 到达：组词区随回调参数传入，提取快照差值记账。 */
    fun onSelection(candStart: Int, candEnd: Int) {
        val (cs, ce) = UndoRecorderPolicy.captureComp(candStart, candEnd)
        lastCompStart = cs
        lastCompEnd = ce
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
            try {
                val et = ic.getExtractedText(ExtractedTextRequest(), 0)
                val text = et?.text?.toString()
                if (text != null) {
                    val truncated = text.length > MAX_TEXT ||
                        (et.partialStartOffset ?: 0) > 0
                    snap = Baseline(text, candStart, candEnd, truncated)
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
                if (old == null) {
                    // 首句修（0.7.40）：同框保留的旧基线作 old 补记一次；
                    // 换框无保留，仍只立基线。
                    val pending = pendingBaseline.takeOld()
                    L.a("撤销首快照 pending=${pending != null} new=${s.text.length} comp=${s.compStart}-${s.compEnd}")
                    if (pending != null) {
                        record(
                            Baseline(pending.text, pending.compStart, pending.compEnd, pending.truncated),
                            s,
                        )
                    }
                    return@post
                }
                record(old, s)
            }
        }
    }

    private fun record(old: Baseline, s: Baseline) {
        if (!UndoRecorderPolicy.shouldForward(
                old.text, old.compStart, old.compEnd, s.text, s.compStart, s.compEnd
            )
        ) return
        if (echoSkipArmed && SystemClock.uptimeMillis() <= echoSkipUntil) {
            echoSkipArmed = false
            L.a("撤销记账跳过 回声窗 old=${old.text.length} new=${s.text.length}")
            return
        }
        echoSkipArmed = false
        val recorded = UndoHistory.recordChange(
            UndoHistory.HistoryChange(
                oldText = old.text,
                oldCompStart = old.compStart,
                oldCompEnd = old.compEnd,
                newText = s.text,
                newCompStart = s.compStart,
                newCompEnd = s.compEnd,
                truncated = s.truncated || old.truncated,
            )
        )
        L.a(
            "撤销记账 old=${old.text.length} new=${s.text.length} " +
                "oldComp=${old.compStart}-${old.compEnd} newComp=${s.compStart}-${s.compEnd} 入账=$recorded"
        )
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
