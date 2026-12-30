package io.github.doubaoa11y.hook

import android.os.Handler
import android.os.Looper
import io.github.doubaoa11y.Han

/**
 * 候选栏：打拼音时朗读第一个候选。
 * 数据来自 KeyboardJni.notifyCandidateBarSnapshot：第一个 String[] 是候选词，第一个 String 是拼音串，
 * 第 9 个参数（int[]）是引擎序号，-1 表示不是候选（如“手写找字”入口）。
 */
object Candidates {
    private val main = Handler(Looper.getMainLooper())
    private var last = ""
    private val token = Any()

    @Volatile
    var current: List<String> = emptyList()
        private set

    /** current 里每个候选在豆包引擎里的序号（selectCand 用） */
    @Volatile
    private var engineIdx: List<Int> = emptyList()

    @Volatile
    var pinyin: String = ""
        private set

    /** 逗号、句号选到的候选（下标，0 是第一个） */
    @Volatile
    var sel = 0
        private set
    internal data class RawSnapshot @JvmOverloads constructor(
        val pinyin: String,
        val items: List<String>,
        val engineIdx: List<Int>,
        val hasMore: Boolean? = null,
        val positions: List<Int> = emptyList(),
        val rawSize: Int = items.size
    ) {
        companion object {
            @JvmStatic
            fun parseHasMore(args: Array<Any?>): Boolean? {
                // 豆包 1.5.7 notifyCandidateBarSnapshot 完整 36 参签名：args[19]=append, args[20]=hasMore, args[21]=showMore, args[22]=showClose
                if (args.size < 26) return null
                if (args[19] !is Boolean || args[20] !is Boolean || args[21] !is Boolean || args[22] !is Boolean) return null
                return args[20] as Boolean
            }
        }
    }
    private var lastSnapshot: RawSnapshot? = null
    @Volatile private var lastSnapshotAt = 0L
    @Volatile private var pyBeforeLastSnapshot = ""
    fun wordAtHostPosition(pos: Int): String? =
        hostPositions.indices.firstOrNull { hostPositions[it] == pos }?.let { current.getOrNull(it) }
    @Volatile
    private var hasMore: Boolean? = null

    private val origin = CandidateOriginState()
    @Volatile
    private var lastTypingAt = 0L
    @Volatile
    private var lastCommitAt = 0L
    @Volatile
    private var suppressSpeakUntil = 0L
    /** 必须属于当前输入会话；无拼音串仅凭手写/实际组字或按键+引擎证据兜底。 */
    val composing: Boolean get() = origin.isComposing() && current.any { it.isNotBlank() }
    /** 当前候选栏是否为上屏后的联想候选 */
    val isAssociative: Boolean get() = origin.isAssociative() && current.any { it.isNotBlank() }
    /** 上半屏候选手势在组字时接管；开启“使用候选词手势选择联想词”后也接管联想词。 */
    fun hasCandidates(): Boolean = composing || (Config.b("fsAssociateCandidate") && isAssociative)
    fun hasVisibleCandidates(): Boolean = origin.isOpen() && current.any { it.isNotBlank() }
    fun suppressSpeakFor(ms: Long) { suppressSpeakUntil = android.os.SystemClock.uptimeMillis() + ms }
    fun prev(): Boolean { if (!hasCandidates() || (!isAssociative && isEnglishBoard())) return false; move(-1); return true }
    fun next(): Boolean { if (!hasCandidates() || (!isAssociative && isEnglishBoard())) return false; move(1); return true }
    enum class CommitResult { NATIVE_SPACE, FAILED, PENDING, COMPLETED }
    private enum class Phase { UNDISPATCHED, DISPATCHED, COMPLETED }
    private data class Identity(val word: String, val engineIndex: Int)
    private data class CommitRequest(
        val editorSessionSeq: Long, val snapshotSeq: Long, val candIdentity: Identity,
        val requestSeq: Long, val connection: android.view.inputmethod.InputConnection,
        var phase: Phase = Phase.UNDISPATCHED
    )
    @Volatile var editorSessionSeq = 0L
        private set
    @Volatile var snapshotSeq = 0L
        private set
    @Volatile var inputSeq = 0L
        private set
    fun cancelCommit() { request = null }
    private val incomingSnapshots = java.util.concurrent.atomic.AtomicLong()
    private var appliedSnapshot = 0L
    private var rawPositions = emptyMap<String, Int>()
    private var requestSeq = 0L
    private var request: CommitRequest? = null
    private var selectionLost = false
    private var navigated = false
    var singleMode = false
        private set
    private var singlePages = 0
    private var hostPositions = emptyList<Int>()
    private var hostSize = 0
    private var engineIdsKnown = false
    val needsExplicitCommit get() = singleMode || (composing && (request != null || selectionLost || sel > 0)) ||
        (isAssociative && FullscreenMode.active && Config.b("fsCandidateFirst") &&
            Config.b("fsAssociateCandidate") && !isEnglishBoard())
    private val connection get() = ViewA11yHooks.service?.currentInputConnection

    private fun failed(): CommitResult {
        Speaker.speak("未上屏，请重试")
        return CommitResult.FAILED
    }

    fun commitTouched(word: String?, editor: Long, snapshot: Long): CommitResult {
        Voice.onManualInput()
        if (!CandidateCommitPolicy.acceptTouched(
                editorSame = editorSessionSeq == editor,
                snapshotSame = snapshotSeq == snapshot,
                wordPresent = word != null && word in current,
            ) || !hasVisibleCandidates()) {
            L.a("候选摸选失败 editorSame=${editorSessionSeq == editor} snapshotSame=${snapshotSeq == snapshot} wordPresent=${word != null && word in current} visible=${hasVisibleCandidates()} pyLen=${pinyin.length} cand=${current.size}")
            return failed()
        }
        if (request?.phase == Phase.DISPATCHED) return CommitResult.PENDING
        val position = current.indices.singleOrNull { current[it] == word } ?: return failed()
        exitSingleMode()
        cancelCommit()
        sel = position
        navigated = true
        selectionLost = false
        return commit(gesture = false, touched = true)
    }

    fun commit(gesture: Boolean = true, touched: Boolean = false): CommitResult {
        if (singleMode && !Han.isSingleHan(current.getOrNull(sel).orEmpty())) {
            Speaker.speak(if (loadingFrom != null) "正在查找单字" else "没有单字候选")
            return CommitResult.FAILED
        }
        if (CandidateCommitPolicy.recoverSelectionLost(selectionLost, hasVisibleCandidates())) {
            L.a("候选上屏：selectionLost 自愈 sel=$sel cand=${current.size}")
            selectionLost = false
        }
        if (selectionLost || !hasVisibleCandidates() || appliedSnapshot != incomingSnapshots.get()) {
            L.a("候选上屏失败 selectionLost=$selectionLost visible=${hasVisibleCandidates()} applied=$appliedSnapshot incoming=${incomingSnapshots.get()} pyLen=${pinyin.length} cand=${current.size} sel=$sel")
            return failed()
        }
        val explicit = singleMode || touched || sel > 0 || isAssociative
        if (!gesture && !touched && !needsExplicitCommit) return CommitResult.NATIVE_SPACE
        val i = sel.coerceAtLeast(0)
        val word = current.getOrNull(i) ?: return failed()
        val id = Identity(word, engineIdx.getOrNull(i) ?: return failed())
        if (singleMode && loadingFrom != null) {
            loadingFrom = null
            main.removeCallbacksAndMessages(loadToken)
        }
        val ic = connection ?: return failed()
        request?.let {
            if (it.editorSessionSeq == editorSessionSeq && it.connection === ic &&
                (it.phase == Phase.DISPATCHED || (it.snapshotSeq == snapshotSeq && it.candIdentity == id)))
                return CommitResult.PENDING
        }
        val req = CommitRequest(editorSessionSeq, snapshotSeq, id, ++requestSeq, ic)
        request = req
        fun valid() = request === req && req.requestSeq == requestSeq && req.editorSessionSeq == editorSessionSeq &&
            appliedSnapshot == incomingSnapshots.get() && req.snapshotSeq == snapshotSeq && ic === connection && current.getOrNull(i) == word &&
            engineIdx.getOrNull(i) == id.engineIndex && i == sel.coerceAtLeast(0) && VirtualKeys.enabled
        fun dispatch(click: () -> Boolean) {
            if (req.phase != Phase.UNDISPATCHED) return
            if (!valid()) {
                if (request === req) { request = null; failed() }
                return
            }
            req.phase = Phase.DISPATCHED // commitText 可能在 click 返回前同步确认
            val accepted = try { click() } catch (t: Throwable) {
                L.hookError("Candidates.dispatch", t)
                false
            }
            if (req.phase == Phase.COMPLETED || request !== req) return
            if (!accepted) {
                request = null
                failed()
            } else main.postDelayed({
                if (request === req && editorSessionSeq == req.editorSessionSeq && req.phase == Phase.DISPATCHED) {
                    request = null
                    Speaker.speak("尚未确认上屏，请核对后重试")
                }
            }, 600)
        }
        val j = JniHooks.jni()
        val method = if (!touched && j != null && ServiceHooks.hostVersion in io.github.doubaoa11y.ConfigSpec.SUPPORTED_VERSIONS &&
            ServiceHooks.hostVersion < 100508018L && !isAssociative && (i > 0 || singleMode) &&
            (!singleMode || (engineIdsKnown && engineIdx.count { it == id.engineIndex } == 1)))
            de.robv.android.xposed.XposedHelpers.findMethodExactIfExists(j.javaClass, "selectCand", Int::class.javaPrimitiveType!!)
        else null
        when {
            !explicit -> dispatch { VirtualKeys.pressCandidateSpace() }
            method != null -> dispatch { method.invoke(j, id.engineIndex); true }
            singleMode -> VirtualKeys.clickBoundCandidate(word, hostPositions[i], ::valid, ::dispatch, exactPosition = true) {
                if (request === req) { request = null; failed() }
            }
            CandidateCommitPolicy.route(current.count { it == word }, rawPositions[word] ?: -1,
                hostPositions.getOrElse(i) { -1 }) == CandidateCommitPolicy.Route.EXACT_POSITION ->
                VirtualKeys.clickBoundCandidate(word, hostPositions[i], ::valid, ::dispatch, exactPosition = true) {
                    if (request === req && req.phase == Phase.UNDISPATCHED) {
                        request = null
                        if (editorSessionSeq == req.editorSessionSeq && ic === connection && VirtualKeys.enabled) failed()
                    }
                }
            else -> VirtualKeys.clickBoundCandidate(word, hostPositions.getOrElse(i) { rawPositions[word] ?: i }, ::valid, ::dispatch) {
                if (request === req && req.phase == Phase.UNDISPATCHED) {
                    request = null
                    if (editorSessionSeq == req.editorSessionSeq && ic === connection && VirtualKeys.enabled) failed()
                }
            }
        }
        return when {
            req.phase == Phase.COMPLETED -> CommitResult.COMPLETED
            request === req -> CommitResult.PENDING
            else -> CommitResult.FAILED
        }
    }
    fun markTyping() {
        exitSingleMode()
        inputSeq++
        request = null
        selectionLost = false
        navigated = false
        expectedCursor = -1
        lastTypingAt = android.os.SystemClock.uptimeMillis()
        suppressSpeakUntil = 0L
        main.removeCallbacksAndMessages(token)
        Voice.onManualInput()
        origin.input(CandidateOriginState.Input.KEY)
    }
    fun markHandwriting() {
        exitSingleMode()
        inputSeq++
        request = null
        expectedCursor = -1
        lastTypingAt = android.os.SystemClock.uptimeMillis()
        suppressSpeakUntil = 0L
        Voice.onManualInput()
        origin.input(CandidateOriginState.Input.HANDWRITING)
    }
    fun onCursorMove() { inputSeq++; origin.cursorMoved(); clearView("光标移动") }
    fun manualDelete() { inputSeq++; onDelete() }
    fun onDelete() { clearSession("删除候选"); MicrosoftShuangpin.noteHostDelete() }
    fun isEnglishBoard(): Boolean =
        KeyboardState.boardName == "英文键盘" || (KeyboardState.boardName.isEmpty() && JniHooks.isEnglish)
    private var expectedCursor = -1
    private var selectionStart = -1
    private var selectionEnd = -1
    val editorSelectionEmpty: Boolean? get() =
        if (selectionStart < 0 || selectionEnd < 0) null else selectionStart == selectionEnd
    private var compositionStart = -1
    fun editorChanged(start: Int = -1, end: Int = -1) {
        VirtualKeys.cancelDigitSpeech()
        editorSessionSeq++
        expectedCursor = -1
        selectionStart = start
        selectionEnd = end
        compositionStart = -1
        lastTypingAt = 0
        lastCommitAt = 0
        reset("编辑器会话变化")
    }
    fun onExternalSelection(start: Int, end: Int, candStart: Int, candEnd: Int) {
        val changed = start != selectionStart || end != selectionEnd
        selectionStart = start
        selectionEnd = end
        compositionStart = candStart
        if (!changed) return
        if (expectedCursor >= 0 && start == expectedCursor && end == start &&
            android.os.SystemClock.uptimeMillis() - lastCommitAt <= 450) {
            expectedCursor = -1
            return
        }
        if (start == end && candStart >= 0 && end == candEnd && !origin.awaitingAssociation() &&
            !isAssociative && android.os.SystemClock.uptimeMillis() - lastTypingAt < 250) return
        expectedCursor = -1
        onCursorMove()
    }
    private var queryFailureLogged = false
    fun engineTyping(): Boolean? = try {
        val j = JniHooks.jni()
        if (j == null) null else de.robv.android.xposed.XposedHelpers.callMethod(j, "isTypingInput") as? Boolean
    } catch (t: Throwable) {
        if (!queryFailureLogged) { queryFailureLogged = true; L.hookError("Candidates.isTypingInput", t) }
        null
    }
    private fun waitingForAssociation() = origin.awaitingAssociation() &&
        android.os.SystemClock.uptimeMillis() - lastCommitAt in 0L..450L

    fun onPinyinCleared() {
        // 手写本来没有拼音串，空拼音通知不能当成取消手写候选；刚上屏后的联想候选同样没有拼音串，绝不能误清！
        if (waitingForAssociation() || (isAssociative && VirtualKeys.candidateBarVisible())) return
        if (pinyin.isBlank() && origin.fromHandwriting()) return
        if (engineTyping() == false) clearSession("拼音栏已空")
    }

    private val navMode: Int
        get() = Config.i("candidateNavMode").coerceIn(
            io.github.doubaoa11y.ConfigSpec.CAND_NAV_OFF,
            io.github.doubaoa11y.ConfigSpec.CAND_NAV_ALL,
        )

    private val navOn: Boolean
        get() = VirtualKeys.enabled && navMode != io.github.doubaoa11y.ConfigSpec.CAND_NAV_OFF && composing && !isEnglishBoard()

    private val ENTER_NAMES = setOf(
        "回车", "换行", "发送", "搜索", "完成", "下一项", "前往",
        "确定", "确认", "提交", "下一步", "发布", "评论", "进入",
    )

    /**
     * 有候选时哪些键用来左移、右移候选（英文键盘除外，英文键盘空格两侧保持原生功能）：
     * - CAND_NAV_OFF：关闭；
     * - CAND_NAV_PUNCT：仅底行空格左侧逗号为左移、右侧句号为右移；
     * - CAND_NAV_ALL_NO_ENTER：底行空格左侧所有按键为左移，右侧按键为右移（排除回车/发送/确定等最右下角动作键）；
     * - CAND_NAV_ALL：底行空格左右侧所有按键（含回车/动作键）；
     * - 排除竖排符号栏（inColumn）与横排分类栏（inRow）；
     * - 若无法定位空格键，则降级回退到按名称映射（全键逗号/句号，九键 123/中英）。
     * 返回 -1 左移，1 右移，0 不是这些键。
     */
    private fun navDir(k: Key, keys: List<Key> = emptyList()): Int {
        if (!navOn) return 0
        if (k.inColumn || k.inRow) return 0
        val m = k.mainName()
        if (m == "空格") return 0
        val mode = navMode
        val punctOnly = mode == io.github.doubaoa11y.ConfigSpec.CAND_NAV_PUNCT
        val allowEnter = mode == io.github.doubaoa11y.ConfigSpec.CAND_NAV_ALL
        if (punctOnly && m != "逗号" && m != "句号") return 0
        if (!allowEnter && m in ENTER_NAMES) return 0

        if (keys.isNotEmpty()) {
            val space = keys.firstOrNull { it.mainName() == "空格" && !it.inColumn && !it.inRow }
            if (space != null) {
                fun sameBottomRow(item: Key): Boolean {
                    if (item.inColumn || item.inRow) return false
                    val overlap = minOf(item.rect.bottom, space.rect.bottom) - maxOf(item.rect.top, space.rect.top)
                    val minH = minOf(item.rect.height(), space.rect.height())
                    return minH > 0 && overlap * 2 >= minH
                }
                if (sameBottomRow(k)) {
                    val cx = k.rect.centerX()
                    if (cx < space.rect.left) return if (!punctOnly || m == "逗号") -1 else 0
                    if (cx > space.rect.right) {
                        if (punctOnly) return if (m == "句号") 1 else 0
                        if (!allowEnter) {
                            val rightmost = keys
                                .filter { sameBottomRow(it) && it.rect.centerX() > space.rect.right }
                                .maxByOrNull { it.rect.right }
                            if (rightmost != null && k.rect == rightmost.rect) return 0
                        }
                        return 1
                    }
                }
                return 0
            }
        }

        // 兜底：拿不到空格键位置时按原有键名映射
        if (!punctOnly && KeyboardState.boardName == "九键拼音") {
            if (m == "123") return -1
            if (m == "中" || k.speakable() == "英文键盘") return 1
            return 0
        }
        when (m) {
            "逗号" -> return -1
            "句号" -> return 1
        }
        return 0
    }

    /** 有候选时左移、右移键的读法；不是这些键返回 null */
    fun navName(k: Key, keys: List<Key> = emptyList()): String? = when (navDir(k, keys)) {
        -1 -> "左移"
        1 -> "右移"
        else -> null
    }

    /** 抬手（或双击）输入一个键之前问这里；返回 true 表示模块已处理，不再把键交给豆包 */
    fun onKey(k: Key, keys: List<Key> = emptyList()): CommitResult {
        if (k.mainName() == "空格" && needsExplicitCommit) return commit(false)
        val d = navDir(k, keys)
        if (d == 0) {
            exitSingleMode()
            return CommitResult.NATIVE_SPACE
        }
        move(d)
        return CommitResult.COMPLETED
    }

    /** 候选栏快照序号（notifyCandidateBarSnapshot 第 1 个参数），加载更多时交给豆包 */
    @Volatile
    private var snapId = 0L

    /** 正在等豆包加载更多候选：等到的新快照里，选中第一个新候选 */
    private var loadingFrom: List<String>? = null
    private val loadToken = Any()

    fun exitSingleMode(keepSelection: Boolean = false) {
        if (!singleMode) return
        singleMode = false
        loadingFrom = null
        main.removeCallbacksAndMessages(loadToken)
        cancelCommit()
        if (!keepSelection || sel < 0) {
            sel = 0
            navigated = false
            selectionLost = false
            VirtualKeys.clearCandidateHighlight()
        }
    }

    fun toggleSingles() {
        if (request?.phase == Phase.DISPATCHED) return
        if (singleMode) {
            exitSingleMode(keepSelection = false)
            if (current.isNotEmpty()) {
                VirtualKeys.scrollCandidateBarTo(hostPositions.getOrElse(0) { 0 }, current[0])
                Speaker.speak("全部候选，" + CharWords.candidate(current[0]))
            }
            return
        }
        singleMode = true
        loadingFrom = null
        main.removeCallbacksAndMessages(loadToken)
        main.removeCallbacksAndMessages(token)
        cancelCommit()
        navigated = true
        selectionLost = false
        sel = -1
        VirtualKeys.clearCandidateHighlight()
        singlePages = 0
        seekSingle(1)
    }

    private fun seekSingle(direction: Int, allowLoad: Boolean = true) {
        val next = CandidatePages.nextSingle(current, sel, direction)
        if (next >= 0) {
            val prefix = if (sel < 0) "单字候选，" else ""
            sel = next
            VirtualKeys.scrollCandidateBarTo(hostPositions[next], current[next])
            Sound.play("scroll")
            Speaker.speak(prefix + CharWords.candidate(current[next]))
        } else if (allowLoad && direction > 0 && hasMore != false && singlePages < 6) {
            singlePages++
            loadMore(current, sel)
        } else {
            Sound.play("boundary")
            Speaker.speak(if (sel < 0) "没有单字候选" else "已到头，" + CharWords.candidate(current[sel]))
        }
    }

    private fun move(d: Int) {
        if (request?.phase == Phase.DISPATCHED) return
        request = null
        navigated = true
        selectionLost = false
        if (singleMode) {
            if (loadingFrom != null) {
                Speaker.speak("正在查找单字")
                return
            }
            singlePages = 0
            seekSingle(d)
            return
        }
        val list = current
        if (list.isEmpty()) return
        val now = sel.coerceIn(0, list.size - 1)
        val n = now + d
        if (d > 0 && n >= list.size) {
            if (hasMore == false) {
                Sound.play("boundary")
                Speaker.speak("已到本批末尾，" + CharWords.candidate(list[now]))
                return
            }
            loadMore(list, now)
            return
        }
        if (n < 0 || n >= list.size || list[n].isBlank()) {
            Sound.play("boundary")
            Speaker.speak("已到头，" + CharWords.candidate(list[now]))
            return
        }
        sel = n
        main.removeCallbacksAndMessages(token)
        VirtualKeys.scrollCandidateBarTo(hostPositions[n], list[n])
        Sound.play("scroll")
        L.i("候选切换到第${n + 1}个「${list[n]}」")
        Speaker.speak(CharWords.candidate(list[n]))
    }

    /** 翻页：让豆包加载更多候选（和手指把候选栏划到最后一样） */
    private fun loadMore(list: List<String>, now: Int) {
        if (loadingFrom != null) return
        fun unavailable(reason: String) {
            Speaker.speak(if (singleMode && now < 0) "没有单字候选" else reason + CharWords.candidate(list[now]))
        }
        val j = JniHooks.jni()
        if (j == null) {
            Sound.play("boundary")
            unavailable("当前无法加载更多候选，")
            return
        }
        try {
            L.i("候选到最后一个，加载更多（快照 $snapId，现有 ${list.size} 个，hasMore=$hasMore）")
            loadingFrom = list
            main.removeCallbacksAndMessages(loadToken)
            main.postAtTime({
                if (loadingFrom != null) {
                    loadingFrom = null
                    L.i("加载更多候选超时（1500ms 无可用新结果）")
                    Sound.play("boundary")
                    unavailable("暂未取得更多候选，")
                }
            }, loadToken, android.os.SystemClock.uptimeMillis() + 1500)
            de.robv.android.xposed.XposedHelpers.callMethod(j, "onCandidateBarCandidateLoadMore", snapId)
        } catch (t: Throwable) {
            loadingFrom = null
            L.hookError("Candidates.loadMore", t)
            Sound.play("boundary")
            unavailable("当前无法加载更多候选，")
        }
    }

    /** 新快照到了：如果在等加载更多，选中第一个新候选并朗读 */
    private fun afterLoad(old: List<String>, list: List<String>, firstNew: Int) {
        loadingFrom = null
        main.removeCallbacksAndMessages(loadToken)
        if (firstNew < 0 || firstNew >= list.size) {
            L.i("加载更多后没有新候选（${list.size} 个，hasMore=$hasMore）")
            Sound.play("boundary")
            if (old.isNotEmpty()) {
                val prefix = if (hasMore == false) "已到本批末尾，" else "暂未取得更多候选，"
                Speaker.speak(prefix + CharWords.candidate(old[old.size - 1]))
            }
            sel = (list.size - 1).coerceAtLeast(0)
            return
        }
        sel = firstNew
        VirtualKeys.scrollCandidateBarTo(hostPositions[firstNew], list[firstNew])
        Sound.play("scroll")
        L.i("加载更多后切换到第${firstNew + 1}个「${list[firstNew]}」，共 ${list.size} 个（引擎序号 ${engineIdx.firstOrNull()}..${engineIdx.lastOrNull()}）")
        Speaker.speak(CharWords.candidate(list[firstNew]))
    }

    /**
     * 上屏、收起键盘、换输入框时清掉候选状态。豆包上屏后不一定再送一份空的候选栏，
     * 不清的话模块一直以为还在打拼音：空格不能语音，逗号句号还在切换候选。
     * 上屏后还剩拼音的（只选了前半截），豆包会紧接着送新的候选栏，状态会再设回来。
     */
    private fun forEditor(ic: android.view.inputmethod.InputConnection, action: () -> Unit) {
        val editor = editorSessionSeq
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (ic === connection) action()
        } else main.post { if (editor == editorSessionSeq && ic === connection) action() }
    }

    fun install() {
        InputHooks.onCommit { ic, value, cursor -> forEditor(ic) {
            inputSeq++
            request?.takeIf { it.phase == Phase.DISPATCHED && it.connection === ic &&
                it.editorSessionSeq == editorSessionSeq && it.candIdentity.word == value }?.let {
                it.phase = Phase.COMPLETED
                Sound.play("gesture")
            }
            val base = if (compositionStart >= 0) compositionStart else minOf(selectionStart, selectionEnd)
            expectedCursor = if (base >= 0 && cursor == 1) base + value.length else -1
            lastCommitAt = android.os.SystemClock.uptimeMillis()
            val keepResidual = CandidateCommitPolicy.keepResidual(
                pinyin = pinyin, prevPinyin = pyBeforeLastSnapshot,
                snapshotAgeMs = lastCommitAt - lastSnapshotAt,
                dispatched = request?.phase == Phase.DISPATCHED,
            ) && current.any { it.isNotBlank() }
            if (keepResidual) {
                // 部分上屏残余组字：快照已装好，commitText 后到不能抹掉
                L.a("候选部分上屏保留残余 pyLen=${pinyin.length} cand=${current.size}")
                request = null
                navigated = false
                selectionLost = false
                sel = 0
                FullscreenMode.onCandidateStateChanged("残余候选")
            } else {
                origin.committed(forceResidual = value.isNotEmpty() && !Voice.isRecording())
                clearView("上屏")
            }
        } }
        InputHooks.onComposing { ic, text -> forEditor(ic) {
            if (text.isBlank()) { if (!origin.awaitingAssociation() && !isAssociative) clearSession("拼音删空") }
            else if (!Voice.isRecording() && !origin.isMoved()) {
                // 英文键盘若近期未发生真实按键输入（光标落入已有单词触发的重新组字/联想），不误开启候选态
                val recentlyTyped = android.os.SystemClock.uptimeMillis() - lastTypingAt < 1500L
                if (!isEnglishBoard() || recentlyTyped) {
                    origin.input(CandidateOriginState.Input.COMPOSING)
                }
            }
        } }
        InputHooks.onFinishComposing { ic -> forEditor(ic) {
            if (!isAssociative && !waitingForAssociation() && request?.phase != Phase.DISPATCHED) clearSession("结束组字")
        } }
        InputHooks.onDelete { ic -> forEditor(ic) { onDelete() } }
    }

    /** 工具栏恢复闲置。豆包在短信快捷输入等场景可能忽略切换，先核对引擎确实已退出组字。 */
    fun onToolbarIdle() {
        if (pinyin.isEmpty() && current.isEmpty()) return
        val j = JniHooks.jni() ?: return
        try {
            val typing = de.robv.android.xposed.XposedHelpers.callMethod(j, "isTypingInput") as? Boolean ?: return
            L.i("工具栏恢复闲置：引擎组字=$typing")
            if (!typing && !origin.fromHandwriting() && !isAssociative && !origin.awaitingAssociation()) clearSession("工具栏恢复，拼音已清空")
        } catch (t: Throwable) {
            L.hookError("Candidates.toolbarIdle", t)
        }
    }

    /** 清理候选会话但保留“刚移过光标”标记（用于删空/重框旧组字等非键盘输入回调） */
    private fun clearSession(why: String) { origin.clearSession(); clearView(why) }

    fun reset(why: String) { inputSeq++; origin.clear(); clearView(why) }

    private val emptyPinyinReasons = setOf("拼音栏已空", "无当前输入会话的候选", "拼音删空")

    private fun clearView(why: String) {
        exitSingleMode()
        hostPositions = emptyList()
        hostSize = 0
        engineIdsKnown = false
        if (pinyin.isNotEmpty() || current.isNotEmpty()) L.i("候选状态清空（$why）")
        request = null
        rawPositions = emptyMap()
        snapshotSeq++
        navigated = false
        selectionLost = false
        current = emptyList()
        engineIdx = emptyList()
        pinyin = ""
        sel = 0
        lastSnapshot = null
        hasMore = null
        last = ""
        loadingFrom = null
        main.removeCallbacksAndMessages(token)
        main.removeCallbacksAndMessages(loadToken)
        if (!MicrosoftShuangpin.hasPendingZeroO() || why !in emptyPinyinReasons)
            MicrosoftShuangpin.reset()
        VirtualKeys.clearCandidateHighlight()
        FullscreenMode.onCandidateStateChanged(why)
    }

    fun onSnapshot(args: Array<Any?>) {
        val serial = incomingSnapshots.incrementAndGet()
        val editor = editorSessionSeq
        val input = inputSeq
        if (Looper.myLooper() != Looper.getMainLooper()) {
            val copy = Array(args.size) { i -> when (val a = args[i]) {
                is Array<*> -> a.clone()
                is IntArray -> a.clone()
                else -> a
            } }
            main.post {
                if (editor == editorSessionSeq && input == inputSeq && serial == incomingSnapshots.get())
                    applySnapshot(copy, serial)
                else if (serial > appliedSnapshot) {
                    // 被顶掉的快照不能让 applied 永久落后 incoming，否则上屏门粘死
                    appliedSnapshot = serial
                    L.a("候选快照被顶掉 applied 追平 serial=$serial incoming=${incomingSnapshots.get()}")
                }
            }
            return
        }
        applySnapshot(args, serial)
    }

    private fun applySnapshot(args: Array<Any?>, serial: Long) {
        appliedSnapshot = serial
        @Suppress("UNCHECKED_CAST")
        val raw = (args.firstOrNull { it is Array<*> && it.isArrayOf<String>() } as? Array<String>).orEmpty()
        val py = args.firstOrNull { it is String } as? String ?: ""
        // 第 9 个参数是每项在引擎里的序号；“手写找字”这类入口不是候选，序号是 -1，跳过
        val idx = (args.getOrNull(8) as? IntArray)?.takeIf { it.size == raw.size }
        val list = ArrayList<String>()
        val eng = ArrayList<Int>()
        val rawIndices = ArrayList<Int>()
        for (k in raw.indices) {
            val e = idx?.get(k) ?: k
            if (e < 0) continue
            list.add(raw[k])
            eng.add(e)
            rawIndices.add(k)
        }
        val positions = mutableMapOf<String, Int>()
        for ((position, word) in raw.withIndex()) {
            positions[word] = if (word in positions || (idx?.get(position) ?: position) < 0) -1 else position
        }
        rawPositions = positions
        if (!waitingForAssociation() && origin.awaitingAssociation()) origin.clearSession()
        // 删空时可能收到空数组或 null；也可能仅剩“手写找字”等非候选入口。
        // 必须同时撤掉翻页等待和延迟朗读，避免旧候选继续影响空格、标点。
        val typingNow = engineTyping()
        if (isEnglishBoard() && origin.isMoved()) {
            if (py.isNotBlank() || list.any { it.isNotBlank() }) {
                L.i("英文键盘光标移动后的联想候选，忽略（py=$py，首项=${list.firstOrNull().orEmpty()}）")
            }
            clearView("英文键盘移光标联想")
            return
        }
        if (!origin.snapshot(py.isNotBlank(), list.any { it.isNotBlank() }, typingNow)) {
            if (py.isNotBlank() || list.any { it.isNotBlank() }) {
                L.i("忽略非当前输入会话候选（py=$py，首项=${list.firstOrNull().orEmpty()}，引擎组字=$typingNow）")
            }
            clearView("无当前输入会话的候选")
            return
        }
        (args.getOrNull(0) as? Long)?.let { snapId = it }
        MicrosoftShuangpin.alignWithPinyin(py)
        val oldPy = pinyin
        val prevList = current
        val prevEng = engineIdx
        val partialCommitted = request?.takeIf {
            it.phase == Phase.DISPATCHED && it.editorSessionSeq == editorSessionSeq &&
                it.connection === connection && py != oldPy &&
                (py.isNotBlank() || list.isNotEmpty())
        }
        if (partialCommitted != null) {
            partialCommitted.phase = Phase.COMPLETED
            request = null
            navigated = false
            selectionLost = false
            Sound.play("gesture")
        }
        val moreFlag = RawSnapshot.parseHasMore(args)
        val snapshot = RawSnapshot(py, list, eng, moreFlag, rawIndices, raw.size)
        if (snapshot != lastSnapshot) {
            snapshotSeq++
            pyBeforeLastSnapshot = oldPy
            lastSnapshotAt = android.os.SystemClock.uptimeMillis()
        }
        if (singleMode && (py != oldPy || isEnglishBoard() || !hasCandidates())) exitSingleMode()
        val waiting = loadingFrom
        if (snapshot != lastSnapshot) {
            lastSnapshot = snapshot
            hasMore = moreFlag
            if (waiting != null && py == oldPy) {
                val merged = CandidatePages.merge(prevList, prevEng, list, eng, hasEngineIdx = idx != null)
                // 累计快照沿用原始下标；增量快照以重叠项或上一页末尾定位。
                if (merged.items == list && merged.engineIdx == eng) {
                    hostPositions = rawIndices
                    hostSize = raw.size
                    engineIdsKnown = idx != null
                } else if (merged.firstNew >= 0) {
                    val previous = prevEng.indices.associateBy { Identity(prevList[it], prevEng[it]) }
                    val incoming = eng.indices.associateBy { Identity(list[it], eng[it]) }
                    val anchor = eng.indices.firstOrNull { Identity(list[it], eng[it]) in previous }
                    val offset = anchor?.let {
                        hostPositions[previous.getValue(Identity(list[it], eng[it]))] - rawIndices[it]
                    } ?: hostSize
                    hostPositions = hostPositions + (merged.firstNew until merged.items.size).map {
                        offset + rawIndices[incoming.getValue(Identity(merged.items[it], merged.engineIdx[it]))]
                    }
                    hostSize = maxOf(hostSize, offset + raw.size)
                    engineIdsKnown = false // 增量页可能复用序号，改走位置和词文校验。
                }
                current = merged.items
                engineIdx = merged.engineIdx
                pinyin = py
                if (singleMode) {
                    // 推迟下一页请求，允许输入事件取消，并避免同步回调递归。
                    main.removeCallbacksAndMessages(loadToken)
                    main.postAtTime({
                        if (singleMode && loadingFrom === waiting) {
                            loadingFrom = null
                            ServiceHooks.guarded("单字候选翻页") {
                                if (VirtualKeys.enabled && hasCandidates()) seekSingle(1) else exitSingleMode()
                            }
                        }
                    }, loadToken, android.os.SystemClock.uptimeMillis())
                } else if (hasCandidates()) afterLoad(waiting, merged.items, merged.firstNew) else loadingFrom = null
            } else {
                if (waiting != null) {
                    loadingFrom = null
                    main.removeCallbacksAndMessages(loadToken)
                }
                val oldWord = prevList.getOrNull(sel)
                val relocated = if (navigated && oldPy == py && prevList.count { it == oldWord } == 1)
                    list.indices.singleOrNull { list[it] == oldWord } else null
                hostPositions = rawIndices
                hostSize = raw.size
                engineIdsKnown = idx != null
                current = list
                engineIdx = eng
                pinyin = py
                if (singleMode) {
                    sel = list.indices.firstOrNull { list[it] == oldWord && eng[it] == prevEng.getOrNull(sel) } ?: -1
                    if (sel >= 0) VirtualKeys.scrollCandidateBarTo(hostPositions[sel], list[sel])
                    else seekSingle(1, allowLoad = false)
                } else if (relocated != null) {
                    selectionLost = false
                    sel = relocated
                    VirtualKeys.scrollCandidateBarTo(hostPositions[sel], list[sel])
                } else if (oldPy != py) {
                    navigated = false
                    selectionLost = false
                    sel = 0
                    if (origin.isAssociative() && Config.b("fsAssociateCandidate") && list.isNotEmpty() && hostPositions.isNotEmpty()) {
                        VirtualKeys.scrollCandidateBarTo(hostPositions[0], list[0])
                    } else {
                        VirtualKeys.clearCandidateHighlight()
                    }
                } else {
                    selectionLost = navigated
                    sel = 0
                    if (origin.isAssociative() && Config.b("fsAssociateCandidate") && list.isNotEmpty() && hostPositions.isNotEmpty()) {
                        VirtualKeys.scrollCandidateBarTo(hostPositions[0], list[0])
                    } else {
                        VirtualKeys.clearCandidateHighlight()
                    }
                }
            }
        }
        FullscreenMode.onCandidateStateChanged(if (origin.isAssociative()) "联想候选" else "候选快照")
        if (singleMode) {
            return
        }
        if (origin.isAssociative() && !Config.b("fsAssociateCandidate")) {
            // 未开启候选手势选联想时，纯联想态不自动朗读联想首项，避免确认候选后多念一句干扰输入
            return
        }
        if (waiting != null && py == oldPy) return
        if (!VirtualKeys.enabled || (!origin.isAssociative() && !Config.b("speakCandidate"))) return
        if (android.os.SystemClock.uptimeMillis() < suppressSpeakUntil) return
        val first = list.firstOrNull { it.isNotBlank() } ?: return
        val key = if (origin.isAssociative()) "assoc|$first" else "$py|$first"
        if (key == last) return
        last = key
        val text = CharWords.candidate(first)
        main.removeCallbacksAndMessages(token)
        // 这期间手指已经摸到下一个键：不读了，免得插在下一个键的朗读后面
        if (VirtualKeys.movedOnSinceTap()) {
            L.i("已摸到下一个键，不读候选「$first」")
            return
        }
        val tag = if (origin.isAssociative()) "联想候选" else "候选"
        if (Looper.myLooper() == Looper.getMainLooper()) {
            L.i("朗读${tag}「$first」（py=$py）")
            Speaker.speak(text)
        } else {
            main.postAtTime({
                if (android.os.SystemClock.uptimeMillis() < suppressSpeakUntil) return@postAtTime
                if (VirtualKeys.movedOnSinceTap()) L.i("已摸到下一个键，不读${tag}「$first」")
                else {
                    L.i("朗读${tag}「$first」（py=$py）")
                    Speaker.speak(text)
                }
            }, token, android.os.SystemClock.uptimeMillis())
        }
    }
}
