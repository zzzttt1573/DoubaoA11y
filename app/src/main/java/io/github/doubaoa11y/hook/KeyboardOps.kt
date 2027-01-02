package io.github.doubaoa11y.hook

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputConnection
import android.view.inputmethod.ExtractedTextRequest
import io.github.doubaoa11y.AssistAccessibilityService
import io.github.doubaoa11y.ConfigSpec

/**
 * 全屏手势里跟“键盘”有关的动作：上屏候选、清空候选、发送、收起键盘、
 * 切键盘、剪贴板、常用语、菜单、编辑面板、语音输入、智能整理。
 *
 * 这些不走编辑框，走的是豆包键盘自己的按键和工具栏按钮，所以和 EditActions 分开两份。
 */
object KeyboardOps {
    private val main = Handler(Looper.getMainLooper())
    private var organizeToken = 0L
    private var organizeWatchUntil = 0L
    private var organizeBeforeText: String? = null
    private var organizeStartHintRunner: Runnable? = null
    private var organizePollRunner: Runnable? = null
    private var organizeDoneRunner: Runnable? = null
    private var lastOrganizeTip = ""
    private var lastOrganizeTipAt = 0L
    private fun root(): View? = try {
        ViewA11yHooks.service?.window?.window?.decorView
    } catch (t: Throwable) {
        null
    }

    private fun service() = try {
        ViewA11yHooks.service
    } catch (t: Throwable) {
        null
    }

    private fun ic() = try {
        ViewA11yHooks.service?.currentInputConnection
    } catch (t: Throwable) {
        null
    }

    /** 上屏：打拼音时点空格，把选中的候选写进编辑框 */
    fun commit(): Boolean {
        if (!Candidates.hasVisibleCandidates()) {
            Speaker.speak("现在没有候选")
            return false
        }
        return Candidates.commit() == Candidates.CommitResult.COMPLETED
    }

    /** 联想只点关闭按钮。1.5.8 组字使用原生滑删，旧版依次尝试上滑清空、组字退格及 preedit。 */
    fun clearCandidate(): Boolean {
        Candidates.exitSingleMode()
        val typing = Candidates.engineTyping() == true
        val assoc = Candidates.isAssociative
        if (!Candidates.hasVisibleCandidates() && !typing) {
            Speaker.speak("现在没有候选")
            return false
        }
        Candidates.cancelCommit()
        Candidates.suppressSpeakFor(350)
        TypingEcho.suppressDeleteFor(350)
        fun finish() {
            Candidates.reset(if (assoc) "已清除联想" else "已派发清空候选")
            Speaker.speak(if (assoc) "已清除联想" else "候选栏已清空")
        }
        val version = ServiceHooks.hostVersion
        if (!assoc && version >= 100508018L) {
            // 手势的 UP 派发后立即复位；提前复位会使后续 MOVE/UP 的输入会话校验失效。
            if (typing && VirtualKeys.swipeLeftDelete(::finish)) return true
        }
        val dispatched = when {
            assoc -> VirtualKeys.clickCandidateEnding() || closeAssociationFallback()
            else ->
                (typing && clearLegacyComposing() != null) || finishPreeditOnly() ||
                    (typing && ic()?.let { it.setComposingText("", 1) && it.finishComposingText() } == true)
        }
        if (!dispatched) { Speaker.speak(if (assoc) "未能清除联想" else "未能清空候选"); return false }
        finish()
        return true
    }

    private fun closeAssociationFallback(): Boolean {
        val c = JniHooks.jniClass ?: return false
        val j = JniHooks.jni() ?: return false
        val boolType = Boolean::class.javaPrimitiveType!!
        val close = de.robv.android.xposed.XposedHelpers.findMethodExactIfExists(c, "onCandidateBarCandidateClose", boolType)
        if (close != null) {
            try {
                close.invoke(j, false)
                return true
            } catch (t: Throwable) {
                L.hookError("KeyboardOps.closeAssociationFallback.close", t)
            }
        }
        return try {
            val toolbar = c.classLoader?.loadClass("${c.name}\$ToolbarState")?.getField("kToolbar")?.get(null) as? Enum<*>
                ?: return false
            val setState = de.robv.android.xposed.XposedHelpers.findMethodExactIfExists(
                c,
                "setToolbarState",
                Int::class.javaPrimitiveType!!,
            ) ?: return false
            setState.invoke(j, toolbar.ordinal)
            true
        } catch (t: Throwable) {
            L.hookError("KeyboardOps.closeAssociationFallback.toolbar", t)
            false
        }
    }

    private fun clearLegacyComposing(): String? {
        val c = JniHooks.jniClass
        val j = JniHooks.jni()

        if (c != null && j != null) {
            // 1) 优先在确认引擎组字中调用 doUpClearAction(1)（对应 SwipeUpClearInput，仅清组字不动已上屏正文）
            val intType = Int::class.javaPrimitiveType!!
            val upClear = de.robv.android.xposed.XposedHelpers.findMethodExactIfExists(c, "doUpClearAction", intType)
            if (upClear != null) {
                try {
                    upClear.invoke(j, 1)
                    if (Candidates.engineTyping() == false) return "原生doUpClearAction(1)"
                    L.w("清空候选：doUpClearAction(1) 后引擎仍在组字，继续尝试退格清理")
                } catch (t: Throwable) {
                    L.hookError("KeyboardOps.clearCandidate.upClear", t)
                }
            }

            // 2) 降级逐次退掉原生拼音缓冲：每次前检查 isTypingInput()，不可能误删已上屏文字
            if (Candidates.engineTyping() == true) {
                val bs = de.robv.android.xposed.XposedHelpers.findMethodExactIfExists(c, "handleJavaBackspaceClickEvent")
                if (bs != null) {
                    try {
                        var steps = 0
                        var stagnant = 0
                        var prevPy = Candidates.pinyin
                        var prevFirst = Candidates.current.firstOrNull().orEmpty()
                        while (steps < 64 && Candidates.engineTyping() == true) {
                            bs.invoke(j)
                            steps++
                            if (Candidates.engineTyping() != true) break
                            val nowPy = Candidates.pinyin
                            val nowFirst = Candidates.current.firstOrNull().orEmpty()
                            if (nowPy == prevPy && nowFirst == prevFirst) {
                                stagnant++
                                if (stagnant >= 2) break
                            } else {
                                stagnant = 0
                                prevPy = nowPy
                                prevFirst = nowFirst
                            }
                        }
                        if (Candidates.engineTyping() == false) return "原生退格${steps}次"
                        L.w("清空候选：handleJavaBackspaceClickEvent 执行 $steps 次后引擎仍在组字，转入旧版 preedit 清理")
                    } catch (t: Throwable) {
                        L.hookError("KeyboardOps.clearCandidate.backspace", t)
                    }
                }
            }
        }

        return null
    }

    private fun finishPreeditOnly(): Boolean {
        val c = JniHooks.jniClass ?: return false
        val j = JniHooks.jni() ?: return false
        val z = Boolean::class.javaPrimitiveType!!
        return try {
            val m1 = de.robv.android.xposed.XposedHelpers.findMethodExactIfExists(c, "finishPreeditNative", z)
            if (m1 != null) {
                m1.invoke(j, false)
                return true
            }
            val m2 = de.robv.android.xposed.XposedHelpers.findMethodExactIfExists(c, "finishPreeditNative", z, z)
            if (m2 != null) {
                m2.invoke(j, false, false)
                return true
            }
            false
        } catch (t: Throwable) {
            L.hookError("KeyboardOps.finishPreeditOnly", t)
            false
        }
    }

    /** null 表示由编辑框的原有删除逻辑处理。进入候选分支后，直接模拟点击键盘上的“删除”键，行为与手动按删除键一致。 */
    fun deleteCandidateLetter(): Boolean? {
        if (MicrosoftShuangpin.hasPendingZeroO()) return MicrosoftShuangpin.onDelete()
        if (Candidates.isAssociative) return clearCandidate()
        val typing = Candidates.engineTyping()
        if (!Candidates.composing && typing != true) return null
        if (typing == false) return false // 候选快照可能尚未反映组字结束
        return try {
            Candidates.exitSingleMode()
            Candidates.cancelCommit()
            VirtualKeys.pressCandidateDelete()
        } catch (t: Throwable) {
            L.hookError("KeyboardOps.deleteCandidateLetter", t)
            false
        }
    }

    private var pendingSend: Any? = null

    @Volatile
    private var assistSendInFlight = false
    @Volatile
    private var nativeSendDispatched = false
    @Volatile
    private var pendingSendIsNav = false
    @Volatile
    private var nativeSendEnabled: Boolean? = null
    @Volatile
    private var pendingRestartHandler: ((Boolean, Boolean) -> Unit)? = null

    fun onNativeSendStateChanged(enabled: Boolean?) {
        nativeSendEnabled = enabled
    }

    fun cancelPendingSend() {
        pendingSend = null
        assistSendInFlight = false
        nativeSendDispatched = false
        pendingSendIsNav = false
        pendingRestartHandler = null
    }

    fun isAssistSendInFlight(): Boolean = assistSendInFlight && pendingSend != null

    /**
     * 响应 onStartInputView：
     * QQ/拼多多/微信等聊天软件在原生发送成功后 100ms 内会立即 restartInput(restarting=true) 清空输入框并换新 InputConnection，
     * 绝不能此时直接取消待核验的发送任务，而应立刻核验草稿清空并播报“已发送：xxx”。
     */
    fun onStartInputView(sameEditor: Boolean, restarting: Boolean) {
        if (pendingSend == null) return
        if (assistSendInFlight) return
        val handler = pendingRestartHandler
        if (nativeSendDispatched && handler != null) {
            handler(sameEditor, restarting)
            return
        }
        if (!sameEditor || !restarting) {
            cancelPendingSend()
        }
    }

    /** 窗口收起时协调未完成的发送任务：辅助点击或原生发送刚派发导致的收起保留播报机会，普通手动收起则取消轮询。 */
    fun onWindowHidden() {
        if (pendingSend == null) return
        if (assistSendInFlight) {
            ServiceHooks.suppressHideSpeechOnce(1500L)
            return
        }
        if (nativeSendDispatched) {
            ServiceHooks.suppressHideSpeechOnce(1500L)
            return
        }
        if (!pendingSendIsNav) {
            cancelPendingSend()
        }
    }

    /** 监听键盘原生「发送」按键：点击后若编辑框清空或同框重启则补报“已发送”，未发送成功不报失败干扰原逻辑。 */
    fun watchExternalSend() {
        if (pendingSend != null) return
        val c = ic() ?: return
        if (draftEmpty(c) == true) return
        val token = Any()
        pendingSend = token
        assistSendInFlight = false
        nativeSendDispatched = true
        pendingSendIsNav = false

        fun finishSpoken() {
            if (pendingSend !== token) return
            cancelPendingSend()
            Speaker.speak("已发送")
        }

        fun check(attempt: Int) {
            if (pendingSend !== token) return
            val curIc = ic()
            if (curIc == null || draftEmpty(curIc) == true) {
                finishSpoken()
            } else if (attempt < 3) {
                main.postDelayed({ check(attempt + 1) }, 160L)
            } else {
                cancelPendingSend()
            }
        }

        pendingRestartHandler = { sameEditor, restarting ->
            if (pendingSend === token) {
                if (sameEditor && restarting) {
                    main.post { check(3) }
                } else {
                    cancelPendingSend()
                }
            }
        }
        main.postDelayed({ check(1) }, 150L)
    }

    /** 调用豆包原生工具栏发送入口（兼容回车键非发送的聊天框，如 QQ）；实际是否发送成功由后续草稿核验决定。 */
    private fun dispatchHostSend(): Boolean {
        val c = JniHooks.jniClass ?: return false
        val method = de.robv.android.xposed.XposedHelpers.findMethodExactIfExists(c, "doToolbarSendAction")
            ?: return false
        return try {
            method.invoke(null) != false
        } catch (t: Throwable) {
            L.hookError("KeyboardOps.dispatchHostSend", t)
            false
        }
    }

    /** 仅检查光标两侧是否有字。两侧都空时还要排除“全文被选中”。 */
    internal fun draftEmpty(c: InputConnection): Boolean? {
        if (!InputPrivacy.mayRead() || InputPrivacy.isCurrentPassword()) return null
        val before = c.getTextBeforeCursor(1, 0) ?: return null
        if (before.isNotEmpty()) return false
        val after = c.getTextAfterCursor(1, 0) ?: return null
        if (after.isNotEmpty()) return false
        return Candidates.editorSelectionEmpty ?: true
    }

    /** 发送前有界读取编辑框全文用于语音右上滑发送后的“已发送：xxx”播报（严守密码框隐私保护，避免无上限全文拷贝）。 */
    internal fun readDraftForSpeech(c: InputConnection): String {
        if (!InputPrivacy.mayRead() || InputPrivacy.isCurrentPassword()) return ""
        val extracted = try {
            val req = ExtractedTextRequest().apply {
                hintMaxChars = 2000
                hintMaxLines = 50
            }
            c.getExtractedText(req, 0)?.text?.toString()
        } catch (_: Throwable) {
            null
        }
        val raw = if (!extracted.isNullOrBlank()) {
            extracted
        } else {
            val before = runCatching { c.getTextBeforeCursor(1000, 0)?.toString().orEmpty() }.getOrDefault("")
            val after = runCatching { c.getTextAfterCursor(1000, 0)?.toString().orEmpty() }.getOrDefault("")
            before + after
        }
        val normalized = raw.trim()
        return if (normalized.length > 1000) normalized.take(1000) else normalized
    }

    /** 供语音输入收尾自动发送调用：复用超级发送全链路，发送成功后朗读编辑框全文。 */
    fun superSendFromVoice(
        spokenText: String,
        readFullText: Boolean = true,
        skipExplicit: Boolean = false,
        onComplete: ((Boolean, String) -> Unit)? = null,
    ): Boolean = superSend(
        hideAfter = false,
        fromToolbar = true,
        presetText = spokenText,
        readFullText = readFullText,
        skipExplicit = skipExplicit,
        retryNotFoundOnce = true,
        onComplete = onComplete,
    )

    /**
     * 超级发送动作（供工具栏按钮、手势“执行发送 / 发送并收起键盘”及语音说完后发送共用）：
     * 1. 先判断编辑框是否自带发送接口（EditorInfo 显式发送/搜索/前往动作，或豆包 onSendStateChanged 确认原生发送可用），
     *    可用时优先走自带原生接口并核验；
     * 2. 编辑框无发送接口或原生接口未生效时，再通过 AssistAccessibilityService 按提示词模拟点击附近发送/评论/搜索按钮；
     * 3. 语音输入后发送（readFullText=true，含右上滑发送与说完即发）播报“已发送：<编辑框全文>”，其余发送统一播报“已发送”。
     */
    fun superSend(
        hideAfter: Boolean,
        fromToolbar: Boolean = false,
        presetText: String = "",
        readFullText: Boolean = false,
        skipExplicit: Boolean = false,
        retryNotFoundOnce: Boolean = false,
        onComplete: ((Boolean, String) -> Unit)? = null,
    ): Boolean {
        if (pendingSend != null) return true
        val initialIc = ic()
        if (initialIc == null) {
            if (onComplete != null) {
                onComplete(false, "当前无法发送")
            } else if (fromToolbar) {
                Speaker.unmute()
                Sound.play("boundary")
                Speaker.speak("当前无法发送")
            }
            return false
        }
        val sessionGen = ServiceHooks.generation
        val token = Any()
        pendingSend = token
        assistSendInFlight = false
        nativeSendDispatched = false
        pendingSendIsNav = false
        pendingRestartHandler = null
        var sentPreview = if (readFullText) presetText.trim() else ""

        fun spokenSent(): String = if (readFullText && sentPreview.isNotEmpty()) "已发送：$sentPreview" else "已发送"

        fun failure(msg: String = "发送失败") {
            if (pendingSend !== token) return
            cancelPendingSend()
            if (onComplete != null) {
                onComplete(false, msg)
                return
            }
            Speaker.unmute()
            Sound.play("boundary")
            Speaker.speak(msg)
        }

        fun success(suppressHide: Boolean = false) {
            if (pendingSend !== token) return
            cancelPendingSend()
            val shouldHide = hideAfter && ServiceHooks.windowShown
            if (shouldHide || suppressHide) {
                ServiceHooks.suppressHideSpeechOnce(1500L)
            }
            if (shouldHide) {
                hide(announce = false)
            }
            Sound.play("gesture")
            val spoken = spokenSent()
            if (onComplete != null) {
                onComplete(true, spoken)
            } else if (fromToolbar || Config.b("fsSpeakAction")) {
                Speaker.speak(spoken)
            }
        }

        lateinit var triggerAssistFallback: (Boolean, Boolean) -> Unit
        var wasEmptyBeforeSend = false

        fun verify(attempt: Int, allowAssistFallback: Boolean, isNav: Boolean, failMsg: String) {
            if (pendingSend !== token) return
            try {
                val curIc = ic()
                val curInfo = service()?.currentInputEditorInfo
                val sessionAlive = ServiceHooks.windowShown && ServiceHooks.generation == sessionGen
                // 搜索/前往动作触发页面跳转，或原生发送后立即收起键盘，均视为成功
                if ((isNav || (!wasEmptyBeforeSend && nativeSendDispatched)) &&
                    (curIc == null || curInfo == null || curInfo.inputType == 0 || !sessionAlive)
                ) {
                    success(suppressHide = true)
                    return
                }
                if (!wasEmptyBeforeSend && curIc != null && draftEmpty(curIc) == true) {
                    success()
                } else if (curIc != null && sessionAlive && attempt < 3) {
                    main.postDelayed({ verify(attempt + 1, allowAssistFallback, isNav, failMsg) }, 200L)
                } else if (allowAssistFallback && Config.b("superSendFallback") && sessionAlive) {
                    nativeSendDispatched = false
                    pendingRestartHandler = null
                    triggerAssistFallback(false, retryNotFoundOnce)
                } else {
                    failure(failMsg)
                }
            } catch (t: Throwable) {
                L.hookError("KeyboardOps.verifySend", t)
                failure(failMsg)
            }
        }

        fun installNativeRestartHandler(isNav: Boolean) {
            pendingRestartHandler = { sameEditor, restarting ->
                if (pendingSend === token && nativeSendDispatched) {
                    if (sameEditor && restarting) {
                        // 同输入框 restartInput：多数聊天软件发完消息后立刻重启清空输入框，立即核验并播报“已发送：xxx”
                        main.post {
                            if (pendingSend !== token) return@post
                            val curIc = ic()
                            if (!wasEmptyBeforeSend && (curIc == null || draftEmpty(curIc) == true)) {
                                success()
                            }
                        }
                    } else if (!sameEditor && isNav) {
                        success(suppressHide = true)
                    } else if (!sameEditor) {
                        cancelPendingSend()
                    }
                }
            }
        }

        fun dispatchLegacyHost(allowAssistFallback: Boolean = false, failMsg: String = "发送失败") {
            if (pendingSend !== token) return
            pendingSendIsNav = false
            nativeSendDispatched = true
            installNativeRestartHandler(isNav = false)
            if (dispatchHostSend()) {
                main.postDelayed({ verify(1, allowAssistFallback = allowAssistFallback, isNav = false, failMsg = failMsg) }, 150L)
            } else if (allowAssistFallback && Config.b("superSendFallback")) {
                nativeSendDispatched = false
                pendingRestartHandler = null
                triggerAssistFallback(false, retryNotFoundOnce)
            } else {
                failure(failMsg)
            }
        }

        triggerAssistFallback = { allowLegacyRetry, allowNotFoundRetry ->
            val ctx = ServiceHooks.appContext ?: service()
            if (ctx == null) {
                if (allowLegacyRetry) dispatchLegacyHost() else failure()
            } else {
                assistSendInFlight = true
                // 超时看门狗：防止极端情况下跨进程 IPC 阻塞导致 pendingSend 永久占位
                main.postDelayed({
                    if (pendingSend === token && assistSendInFlight) {
                        assistSendInFlight = false
                        failure("超级发送超时")
                    }
                }, 2500L)
                SuperSendClient.requestSuperSend(
                    ctx = ctx,
                    wordsRaw = Config.s("superSendWords"),
                ) { res ->
                    assistSendInFlight = false
                    if (pendingSend !== token) return@requestSuperSend
                    L.i("超级发送辅助结果：status=${res.status}${if (res.diag.isNotEmpty()) " (${res.diag})" else ""}")
                    when (res.status) {
                        AssistAccessibilityService.STATUS_OK -> {
                            success(suppressHide = true)
                        }
                        AssistAccessibilityService.STATUS_NOT_ENABLED -> {
                            val hint = "发送失败，请先在超级功能里开启无障碍服务"
                            if (allowLegacyRetry) dispatchLegacyHost(allowAssistFallback = false, failMsg = hint) else failure(hint)
                        }
                        AssistAccessibilityService.STATUS_NOT_CONNECTED -> {
                            val hint = "辅助服务未连接，请在系统无障碍中重新开启"
                            if (allowLegacyRetry) dispatchLegacyHost(allowAssistFallback = false, failMsg = hint) else failure(hint)
                        }
                        AssistAccessibilityService.STATUS_NOT_FOUND -> {
                            if (allowNotFoundRetry && ServiceHooks.windowShown && ServiceHooks.generation == sessionGen) {
                                // 语音刚上屏时部分 App 需短暂切出“发送”按钮（如“+”号变“发送”），延迟 250ms 补查一次
                                main.postDelayed({
                                    if (pendingSend === token) triggerAssistFallback(allowLegacyRetry, false)
                                }, 250L)
                            } else {
                                // 辅助服务已就绪且确认未找到发送按钮：不再盲调 doToolbarSendAction，避免向多行框塞入多余换行
                                failure("未找到可点击的发送按钮")
                            }
                        }
                        else -> {
                            if (allowLegacyRetry) dispatchLegacyHost(allowAssistFallback = false) else failure()
                        }
                    }
                }
            }
        }

        main.post {
            if (pendingSend !== token) return@post
            try {
                val curIc = ic()
                val info = service()?.currentInputEditorInfo
                if (curIc == null || curIc !== initialIc || !A11yState.recording || ServiceHooks.generation != sessionGen) {
                    cancelPendingSend()
                    return@post
                }
                if (Candidates.composing || Candidates.engineTyping() == true) {
                    failure("请先上屏后再发送")
                    return@post
                }
                if (readFullText) {
                    val liveDraft = readDraftForSpeech(curIc)
                    if (liveDraft.isNotEmpty()) {
                        sentPreview = liveDraft
                    }
                }
                val isEmpty = draftEmpty(curIc) == true
                wasEmptyBeforeSend = isEmpty
                if (info == null) {
                    failure()
                    return@post
                }
                if (isEmpty) {
                    failure("编辑框为空")
                    return@post
                }
                val noEnterAction = (info.imeOptions and android.view.inputmethod.EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
                val imeAction = info.imeOptions and android.view.inputmethod.EditorInfo.IME_MASK_ACTION
                val explicitAction = when {
                    skipExplicit -> null
                    info.actionId != 0 -> info.actionId
                    !noEnterAction && (imeAction == android.view.inputmethod.EditorInfo.IME_ACTION_SEND ||
                        imeAction == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH ||
                        imeAction == android.view.inputmethod.EditorInfo.IME_ACTION_GO) -> imeAction
                    else -> null
                }
                val isNav = explicitAction == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH ||
                    explicitAction == android.view.inputmethod.EditorInfo.IME_ACTION_GO
                pendingSendIsNav = isNav

                // 1. 优先判断编辑框自带的标准发送/搜索/前往接口
                if (explicitAction != null) {
                    nativeSendDispatched = true
                    installNativeRestartHandler(isNav = isNav)
                    if (curIc.performEditorAction(explicitAction)) {
                        main.postDelayed({ verify(1, allowAssistFallback = true, isNav = isNav, failMsg = "发送失败") }, 150L)
                    } else {
                        nativeSendDispatched = false
                        pendingRestartHandler = null
                        if (nativeSendEnabled == true) {
                            dispatchLegacyHost(allowAssistFallback = true)
                        } else if (Config.b("superSendFallback")) {
                            triggerAssistFallback(true, retryNotFoundOnce)
                        } else {
                            dispatchLegacyHost(allowAssistFallback = false)
                        }
                    }
                } else if (nativeSendEnabled == true && !skipExplicit) {
                    // 2. 豆包已确认当前编辑框支持原生发送（如 QQ 等聊天框）：先走原生发送，未生效再降级辅助点击
                    dispatchLegacyHost(allowAssistFallback = true)
                } else if (Config.b("superSendFallback")) {
                    // 3. 编辑框未提供自带发送接口：直接走辅助服务模拟点击，失败再兜底尝试原生入口
                    triggerAssistFallback(true, retryNotFoundOnce)
                } else {
                    dispatchLegacyHost(allowAssistFallback = false)
                }
            } catch (t: Throwable) {
                L.hookError("KeyboardOps.superSend", t)
                failure()
            }
        }
        return true
    }

    /** 返回：先收起豆包自己开着的面板（菜单、剪贴板、常用语），都没有就收起键盘 */
    fun back(): Boolean {
        if (EditPanel.isOpen) {
            EditPanel.close()
            Speaker.speak("已返回键盘")
            return true
        }
        if (CustomToolbar.editing()) {
            EditPanel.closeToolboxThenOpen()
            return true
        }
        if (StretchPanel.isOpen) {
            StretchPanel.close()
            Speaker.speak("已返回键盘")
            return true
        }
        return hide()
    }

    /** 收起键盘 */
    fun hide(announce: Boolean = true): Boolean {
        val svc = service() ?: return false
        return try {
            svc.requestHideSelf(0)
            if (announce && !Config.b("announceHide")) {
                Speaker.speak("键盘已收起")
            }
            true
        } catch (t: Throwable) {
            L.hookError("KeyboardOps.hide", t)
            false
        }
    }

    /** 切到某种键盘：按按键名找，找不到就报没有 */
    fun switchTo(names: List<String>, what: String): Boolean {
        for (name in names) {
            if (VirtualKeys.tapKeyNamed(name)) {
                L.i("全屏手势：切到$what（$name）")
                return true
            }
        }
        Speaker.speak("没找到${what}的按键")
        return false
    }

    /** 打开工具栏上的某个按钮（剪贴板、常用语、菜单） */
    private fun tapToolbar(name: String, what: String): Boolean {
        if (VirtualKeys.tapKeyNamed(name)) return true
        val r = root() ?: return false
        val v = findByName(r, name) ?: run {
            Speaker.speak("没找到" + what + "按钮")
            return false
        }
        L.i("全屏手势：打开$what")
        VirtualKeys.tapViewOnScreen(r, v)
        return true
    }

    fun clipboard(): Boolean = tapToolbar("剪贴板", "剪贴板")

    fun phrases(): Boolean = tapToolbar("常用语", "常用语")

    fun menu(): Boolean = tapToolbar("菜单", "菜单")

    /** 编辑面板：菜单开着时先关菜单 */
    fun editPanel(): Boolean {
        if (EditPanel.isOpen) {
            EditPanel.close()
            Speaker.speak("已返回键盘")
            return true
        }
        if (CustomToolbar.editing()) {
            EditPanel.closeToolboxThenOpen()
            return true
        }
        val ok = EditPanel.open()
        if (!ok) Speaker.speak("打不开编辑面板")
        return ok
    }

    /** 正在用豆包原生语音说话（下一次执行就是结束） */
    @Volatile
    private var voiceOn = false

    /** 键盘收起时清掉语音与智能整理监听状态 */
    fun resetVoice() {
        voiceOn = false
        cancelOrganizeWatch()
    }

    /** 豆包那边语音真的停了（用户自己点麦克风停的、或者豆包自己结束的）：状态对齐 */
    fun onVoiceStopped() {
        voiceOn = false
    }

    /** 当前是否处于语音输入激活态（供手势层判断是否已发起起录，避免普通手势音效覆盖起录提示声） */
    fun isVoiceActive(): Boolean = voiceOn || Voice.isRecording()

    /**
     * 语音输入：调豆包自己的语音输入，不再模拟“长按空格”。
     *
     * 反编译核出来的入口：
     * - 开始：KeyboardJni.DoFunctionKey(KEY_START_SPEECH = 6)
     * - 结束：优先 KeyboardJni.DoFunctionKey(KEY_STOP_SPEECH_WAIT = 36)（对应 AsrManager.a0("keyUp", noWaitResult=false)），
     *   其次 KeyboardJni.AsrStopCommand(false, "tool")。
     *   ★ 不能用 KEY_STOP_SPEECH = 7：7 会走 noWaitResult=true 立刻强杀 ASR 并提前结束组字，导致尾句 2~6 个字丢失；
     *   36 会先停麦并进入 KStoping 等待豆包服务端返回完整尾字后再结束组字，与松开空格键行为一致。
     */
    private fun doubaoVoice(start: Boolean): Boolean {
        val c = JniHooks.jniClass ?: return false
        return try {
            if (start) {
                val startKey = staticIntField(c, "KEY_START_SPEECH") ?: 6
                de.robv.android.xposed.XposedHelpers.callStaticMethod(c, "DoFunctionKey", startKey)
                L.i("语音：调用豆包 DoFunctionKey($startKey)")
                return true
            }
            val stopWaitKey = staticIntField(c, "KEY_STOP_SPEECH_WAIT")
            if (stopWaitKey != null) {
                de.robv.android.xposed.XposedHelpers.callStaticMethod(c, "DoFunctionKey", stopWaitKey)
                L.i("语音：调用豆包 DoFunctionKey($stopWaitKey)（等待尾字识别完成）")
                return true
            }
            // 降级 1：调用非立即强停的 AsrStopCommand(false, "tool")
            try {
                de.robv.android.xposed.XposedHelpers.callStaticMethod(c, "AsrStopCommand", false, "tool")
                L.i("语音：调用豆包 AsrStopCommand(false, tool)（降级等待尾字）")
                return true
            } catch (_: Throwable) {
            }
            // 降级 2：旧版豆包无等待停止入口时退回 KEY_STOP_SPEECH = 7
            val stopKey = staticIntField(c, "KEY_STOP_SPEECH") ?: 7
            de.robv.android.xposed.XposedHelpers.callStaticMethod(c, "DoFunctionKey", stopKey)
            L.i("语音：调用豆包 DoFunctionKey($stopKey)（旧版降级）")
            true
        } catch (t: Throwable) {
            L.w("语音：调用豆包语音入口失败：${t.javaClass.simpleName}")
            false
        }
    }

    private fun staticIntField(cls: Class<*>, name: String): Int? = try {
        val f = cls.getDeclaredField(name)
        f.isAccessible = true
        (f.get(null) as? Number)?.toInt()
    } catch (_: Throwable) {
        null
    }

    fun voice(): Boolean {
        // 该开始还是该结束，以“豆包是不是真的在录音”为准：
        // 用户自己点键盘上的麦克风时模块不知道，只看 voiceOn 会出现“第一下反而是停止”
        val start = !Voice.isRecording() && !voiceOn
        if (start) Speaker.stop()
        if (doubaoVoice(start)) {
            voiceOn = start
            // ★ 开始说话时**绝对不能出声**（不发播报、不调语音库）：
            // 播报要过 TTS，TTS 一出声就抢音频焦点，豆包的识别当场就停——
            // 这里由 Voice.onStart() 播放用户设置的“语音开始”音效（SoundPool 通道，不抢音频焦点）。
            // 结束说话也不再朗读“结束语音”，避免与即将上屏的识别结果播报冲突。
            return true
        }
        // 豆包版本对不上时退回老办法（按住空格）
        val on = VirtualKeys.toggleVoice()
        voiceOn = on
        return true
    }

    /**
     * 智能整理：直接对接豆包底层智能整理功能，不展开菜单、不模拟点击按钮。
     *
     * 提示与反馈链路：
     * 1. 触发后立即监听工具栏提示条（ImeTooltipView / showToast），若豆包在 120ms 内直接弹出
     *    “请先输入内容再整理”等即时提示，直接朗读该提示不重复播报；
     * 2. 若 120ms 内未报错（说明已发起异步整理），播报“正在智能整理”；
     * 3. 整理过程中工具栏弹出任意结果提示（如“表达清晰，无需整理”“整理超时”“整理失败”等），
     *    第一时间抓取并朗读原话；
     * 4. 若豆包成功替换了编辑框正文，播报“整理完成，[整理后的文字]”。
     */
    fun smartOrganize(): Boolean {
        if (!A11yState.recording) return false
        cancelOrganizeWatch()
        val before = readEditorText()
        val now = SystemClock.uptimeMillis()
        val tok = ++organizeToken
        organizeWatchUntil = now + 15_000L
        organizeBeforeText = before
        val ok = when {
            ToolbarInject.triggerToolbarAction("btn_toolbar_text_organize") -> {
                L.i("全屏手势：直接触发智能整理（工具栏底层分发）")
                true
            }
            EditHooks.triggerToolboxAction("TEXT_ORGANIZE") -> {
                L.i("全屏手势：直接触发智能整理（工具箱底层分发）")
                true
            }
            else -> false
        }
        if (!ok) {
            cancelOrganizeWatch()
            L.w("全屏手势：当前豆包版本未能直连智能整理入口")
            Speaker.speak("当前豆包版本无法直接执行智能整理")
            return false
        }
        val startHint = Runnable {
            if (tok != organizeToken || SystemClock.uptimeMillis() > organizeWatchUntil) return@Runnable
            organizeStartHintRunner = null
            Speaker.speak("正在智能整理")
        }
        organizeStartHintRunner = startHint
        main.postDelayed(startHint, 80L)
        if (before != null) {
            scheduleOrganizePoll(tok)
        }
        return true
    }

    /**
     * 收到工具栏提示条（ImeTooltipView / showToast）文案：
     * - 语音输入期间（或刚结束语音的保护期、语音来源提示）绝不抓取朗读，避免干扰语音输入；
     * - 其他工具栏功能提示（如翻译、智能整理、剪贴板等）即时朗读，并做短时防重。
     */
    fun onToolbarTip(raw: String, fromVoice: Boolean = false) {
        val text = raw.trim()
        if (text.isEmpty()) return
        if (!A11yState.recording) return
        if (fromVoice || Voice.isVoiceBusy() || isVoiceActive() || VirtualKeys.voiceHeld()) {
            L.i("语音输入期间忽略工具栏提示：「$text」")
            return
        }
        val now = SystemClock.uptimeMillis()
        if (text == lastOrganizeTip && now - lastOrganizeTipAt < 800L) return
        lastOrganizeTip = text
        lastOrganizeTipAt = now
        if (now <= organizeWatchUntil) {
            organizeStartHintRunner?.let { main.removeCallbacks(it) }
            organizeStartHintRunner = null
            organizeDoneRunner?.let { main.removeCallbacks(it) }
            organizeDoneRunner = null
            val inProgress = text.contains("正在") || text.contains("整理中")
            if (!inProgress) {
                organizePollRunner?.let { main.removeCallbacks(it) }
                organizePollRunner = null
                organizeWatchUntil = 0L
            }
            L.i("智能整理工具栏提示：「$text」")
        } else {
            L.i("工具栏功能提示：「$text」")
        }
        Speaker.echo(text)
    }

    /** 收到豆包 1.5.7 原生智能整理失败/降级原因，立即结束 15 秒盲等并播报明确提示 */
    fun onOrganizeFallback(reason: String, message: String?) {
        val now = SystemClock.uptimeMillis()
        if (now > organizeWatchUntil) return
        L.i("智能整理原生回退：reason=$reason -> ${message ?: "静默取消"}")
        cancelOrganizeWatch()
        if (!message.isNullOrBlank()) Speaker.echo(message)
    }

    /** 结束当前智能整理监听（收到其他手势、用户手动按键或收起键盘时调用） */
    fun cancelOrganizeWatch() {
        organizeToken++
        organizeWatchUntil = 0L
        organizeBeforeText = null
        organizeStartHintRunner?.let { main.removeCallbacks(it) }
        organizeStartHintRunner = null
        organizePollRunner?.let { main.removeCallbacks(it) }
        organizePollRunner = null
        organizeDoneRunner?.let { main.removeCallbacks(it) }
        organizeDoneRunner = null
    }

    /** 当前是否正在等待智能整理结果（供 InputHooks / ServiceHooks 零开销快速判断） */
    val isWatchingOrganize: Boolean get() = organizeWatchUntil > 0L

    /** 编辑器发生文本或选区变化时提前唤醒智能整理核验，不等 1000ms 兜底轮询 */
    fun onEditorTextMayHaveChanged() {
        val tok = organizeToken
        if (organizeWatchUntil <= 0L || organizeDoneRunner != null) return
        if (SystemClock.uptimeMillis() > organizeWatchUntil) {
            cancelOrganizeWatch()
            return
        }
        organizePollRunner?.let { main.removeCallbacks(it) }
        val r = Runnable { checkOrganizeNow(tok) }
        organizePollRunner = r
        main.post(r)
    }

    private fun checkOrganizeNow(tok: Long) {
        if (tok != organizeToken) return
        if (SystemClock.uptimeMillis() > organizeWatchUntil) {
            cancelOrganizeWatch()
            return
        }
        val nowText = readEditorText()
        val before = organizeBeforeText
        if (nowText != null && before != null && nowText != before) {
            organizeStartHintRunner?.let { main.removeCallbacks(it) }
            organizeStartHintRunner = null
            organizePollRunner = null
            val done = Runnable {
                if (tok != organizeToken) return@Runnable
                organizeDoneRunner = null
                organizeWatchUntil = 0L
                val trimmed = nowText.trim()
                val msg = if (trimmed.isEmpty()) "整理完成" else "整理完成，$trimmed"
                L.i("智能整理完成，编辑框字数 ${before.length} → ${nowText.length}")
                Speaker.echo(msg)
            }
            organizeDoneRunner = done
            // 留 90ms 让可能同时到达的工具栏提示或编辑框事件先落地
            main.postDelayed(done, 90L)
            return
        }
        scheduleOrganizePoll(tok)
    }

    private fun scheduleOrganizePoll(tok: Long) {
        val runner = Runnable { checkOrganizeNow(tok) }
        organizePollRunner = runner
        main.postDelayed(runner, 1000L)
    }

    private fun readEditorText(): String? {
        return try {
            val c = ic() ?: return null
            if (!InputPrivacy.mayRead()) return null
            c.getExtractedText(ExtractedTextRequest(), 0)?.text?.toString()
        } catch (_: Throwable) {
            null
        }
    }

    fun handles(a: Int): Boolean = when (a) {
        ConfigSpec.ACT_COMMIT, ConfigSpec.ACT_CLEAR_CANDIDATE, ConfigSpec.ACT_SEND, ConfigSpec.ACT_SEND_AND_HIDE,
        ConfigSpec.ACT_HIDE, ConfigSpec.ACT_SWITCH_SCREEN,
        ConfigSpec.ACT_BACK,
        ConfigSpec.ACT_SYMBOL, ConfigSpec.ACT_ENGLISH, ConfigSpec.ACT_CHINESE, ConfigSpec.ACT_NUMBER,
        ConfigSpec.ACT_CLIPBOARD, ConfigSpec.ACT_PHRASES, ConfigSpec.ACT_MENU,
        ConfigSpec.ACT_EDIT_PANEL, ConfigSpec.ACT_VOICE, ConfigSpec.ACT_SMART_ORGANIZE,
        -> true
        else -> false
    }

    fun run(a: Int): Boolean = try {
        when (a) {
            ConfigSpec.ACT_COMMIT -> commit()
            ConfigSpec.ACT_CLEAR_CANDIDATE -> clearCandidate()
            ConfigSpec.ACT_SEND -> superSend(hideAfter = false, fromToolbar = false)
            ConfigSpec.ACT_SEND_AND_HIDE -> superSend(hideAfter = true, fromToolbar = false)
            ConfigSpec.ACT_SWITCH_SCREEN -> FullscreenMode.toggleScreenMode()
            ConfigSpec.ACT_HIDE -> hide()
            ConfigSpec.ACT_BACK -> back()
            ConfigSpec.ACT_SYMBOL -> switchTo(listOf("符号", "符号键盘"), "符号键盘")
            ConfigSpec.ACT_ENGLISH -> switchTo(listOf("英文输入", "英文", "英文键盘"), "英文键盘")
            ConfigSpec.ACT_CHINESE -> switchTo(listOf("中文输入", "中文", "中文键盘"), "中文键盘")
            ConfigSpec.ACT_NUMBER -> switchTo(listOf("数字", "数字键盘", "123"), "数字键盘")
            ConfigSpec.ACT_CLIPBOARD -> clipboard()
            ConfigSpec.ACT_PHRASES -> phrases()
            ConfigSpec.ACT_MENU -> menu()
            ConfigSpec.ACT_EDIT_PANEL -> editPanel()
            ConfigSpec.ACT_VOICE -> voice()
            ConfigSpec.ACT_SMART_ORGANIZE -> smartOrganize()
            else -> false
        }
    } catch (t: Throwable) {
        L.hookError("KeyboardOps.run($a)", t)
        false
    }

    private fun findByName(v: View, name: String): View? {
        if (v.visibility != View.VISIBLE) return null
        if (ViewA11yHooks.spokenName(v) == name && (v.isClickable || v.isLongClickable)) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) {
            findByName(v.getChildAt(i), name)?.let { return it }
        }
        return null
    }
}
