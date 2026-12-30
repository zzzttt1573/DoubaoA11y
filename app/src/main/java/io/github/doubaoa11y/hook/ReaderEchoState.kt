package io.github.doubaoa11y.hook

/** 只比较已成功操作前后的文本；相同字符的两次真实插入仍是两次事件。 */
object EchoTextChange {
    data class Change(val removed: String, val inserted: String)
    fun between(before: String, after: String): Change {
        var first = 0
        while (first < before.length && first < after.length && before[first] == after[first]) first++
        // 不把代理对拆成两个不合法的字符。
        if (first > 0 && first < before.length && Character.isLowSurrogate(before[first]) && Character.isHighSurrogate(before[first - 1])) first--
        var oldEnd = before.length
        var newEnd = after.length
        while (oldEnd > first && newEnd > first && before[oldEnd - 1] == after[newEnd - 1]) { oldEnd--; newEnd-- }
        if (oldEnd > first && oldEnd < before.length && Character.isLowSurrogate(before[oldEnd]) && Character.isHighSurrogate(before[oldEnd - 1])) { oldEnd++; newEnd++ }
        return Change(before.substring(first, oldEnd), after.substring(first, newEnd))
    }

    /** 空 commitText("", 1) 是否应按删除回声播报（豆包在有选区时按键盘删除键会走 commitText("", 1)）。 */
    fun shouldEchoEmptyCommit(
        hadSelection: Boolean,
        hadComposing: Boolean,
        engineTyping: Boolean?,
        removed: String,
        inserted: String,
    ): Boolean {
        if (hadSelection) return true
        if (hadComposing || engineTyping == true) return false
        return removed.isNotEmpty() && inserted.isEmpty()
    }
}

/** 每次录音是独立事务，只对同一录音的已写入结果去重，不按字符串/时间吞掉正常重复输入。 */
class VoiceEchoGate {
    private var generation = 0L
    private var delivered = false
    fun begin(): Long { generation++; delivered = false; return generation }
    fun accept(token: Long): Boolean {
        if (token != generation || delivered) return false
        delivered = true
        return true
    }
    fun cancel() { generation++; delivered = true }
}

/** 候选的输入来源与组字会话，没有“几秒后自动过期”的猜测。 */
class CandidateOriginState {
    enum class Input { KEY, HANDWRITING, COMPOSING }
    private var pending: Input? = null
    private var open = false
    private var residual = false
    private var moved = false
    private var associative = false
    fun input(source: Input) {
        // 光标移动之后（例如英文键盘光标移进已有单词内部，豆包自动重新组字并弹联想），
        // 被动回调的 COMPOSING 不能解除“刚移过光标”的隔离，必须由真实按键或手写重新开启会话。
        if (moved && source == Input.COMPOSING) return
        if (associative) open = false // 等待本次输入的快照，旧联想不能变成组字候选
        residual = false
        // 手写识别后宿主可能同步写入 setComposingText，保留 HANDWRITING 来源以免后续空拼音/闲置回调误清会话
        pending = if (pending == Input.HANDWRITING && source == Input.COMPOSING) Input.HANDWRITING else source
        moved = false
        associative = false
    }
    fun awaitingAssociation(): Boolean = residual && !moved
    fun isMoved(): Boolean = moved
    fun isAssociative(): Boolean = open && associative && !moved
    fun cursorMoved() { clearSession(); moved = true }
    /** 只清本次组字会话，保留 moved（防止移光标期间豆包先发空组字再重框单词时把 moved 洗掉） */
    fun clearSession() { pending = null; open = false; residual = false; associative = false }
    fun clear() { pending = null; open = false; residual = false; moved = false; associative = false }
    @JvmOverloads fun committed(forceResidual: Boolean = false) {
        residual = residual || open || forceResidual
        pending = null
        open = false
        associative = false
        if (forceResidual) moved = false
    }
    fun snapshot(hasPinyin: Boolean, hasCandidates: Boolean, engineTyping: Boolean?): Boolean {
        if (!hasCandidates) { open = false; associative = false; return false }
        if (moved) return false
        val typingEvidence = hasPinyin || pending == Input.HANDWRITING || pending == Input.COMPOSING ||
            (pending == Input.KEY && engineTyping == true) || ((open && !associative || residual) && engineTyping == true)
        if (typingEvidence) {
            open = true
            associative = false
            residual = false
            return true
        }
        // 刚上屏后（未移光标）豆包推出来的联想候选：pinyin 为空且 engineTyping=false，保留联想词供朗读和直接点选
        val assocEvidence = !hasPinyin && engineTyping == false && (residual || (open && associative))
        if (assocEvidence) {
            open = true
            associative = true
            residual = false
            return true
        }
        open = false
        associative = false
        if (engineTyping == false) { residual = false; if (pending == Input.KEY) pending = null }
        return false
    }
    fun fromHandwriting(): Boolean = pending == Input.HANDWRITING
    fun isOpen(): Boolean = open && !moved
    fun isComposing(): Boolean = isOpen() && !associative
}

/**
 * 选区增量差分：比较上一次与本次选区区间，只提取新扩选或刚缩回的那一段文字。
 * 无论编辑框是否把反向选区 (anchor > end) 规范化成 (lo <= hi)，都按区间端点变化计算。
 */
object SelectionDelta {
    enum class Kind { NONE, EXPANDED, SHRUNK, CLEARED }
    data class Result(val kind: Kind, val text: String)

    fun between(text: String, prevStart: Int, prevEnd: Int, newStart: Int, newEnd: Int): Result {
        val len = text.length
        val oldLo = minOf(prevStart, prevEnd).coerceIn(0, len)
        val oldHi = maxOf(prevStart, prevEnd).coerceIn(0, len)
        val newLo = minOf(newStart, newEnd).coerceIn(0, len)
        val newHi = maxOf(newStart, newEnd).coerceIn(0, len)

        if (newLo == newHi) {
            return if (oldLo != oldHi) Result(Kind.CLEARED, "") else Result(Kind.NONE, "")
        }
        if (oldLo == newLo && oldHi == newHi) {
            return Result(Kind.NONE, "")
        }
        if (oldLo == oldHi) {
            return Result(Kind.EXPANDED, sliceSafe(text, newLo, newHi))
        }
        // 跨越锚点选到了另一侧（新旧区间没有正长度交集）
        if (newHi <= oldLo || newLo >= oldHi) {
            return Result(Kind.EXPANDED, sliceSafe(text, newLo, newHi))
        }
        // 左端移动、右端不变
        if (oldHi == newHi) {
            return if (newLo < oldLo) {
                Result(Kind.EXPANDED, sliceSafe(text, newLo, oldLo))
            } else {
                Result(Kind.SHRUNK, sliceSafe(text, oldLo, newLo))
            }
        }
        // 右端移动、左端不变
        if (oldLo == newLo) {
            return if (newHi > oldHi) {
                Result(Kind.EXPANDED, sliceSafe(text, oldHi, newHi))
            } else {
                Result(Kind.SHRUNK, sliceSafe(text, newHi, oldHi))
            }
        }
        // 两端同时变化且有交集（如全选或外部跳选）
        val kind = if (newHi - newLo >= oldHi - oldLo) Kind.EXPANDED else Kind.SHRUNK
        return Result(kind, sliceSafe(text, newLo, newHi))
    }

    private fun sliceSafe(text: String, from: Int, to: Int): String {
        val len = text.length
        var a = from.coerceIn(0, len)
        var b = to.coerceIn(a, len)
        if (a > 0 && a < len && Character.isLowSurrogate(text[a]) && Character.isHighSurrogate(text[a - 1])) a--
        if (b > a && b < len && Character.isLowSurrogate(text[b]) && Character.isHighSurrogate(text[b - 1])) b++
        return text.substring(a, b)
    }
}

/**
 * 选区/编辑动作的限时防重标记：动作自己明确播报过结果后，
 * 消费并跳过紧随其后的一次 onUpdateSelection 内部回声，避免同一动作重复播报。
 */
class SelectionSpeechGate {
    private var skipUntil = 0L

    fun markSkipNext(nowMs: Long, ttlMs: Long = 1000L) {
        skipUntil = nowMs + ttlMs.coerceAtLeast(0L)
    }

    fun consumeSkipNext(nowMs: Long): Boolean {
        val until = skipUntil
        if (until <= 0L) return false
        skipUntil = 0L
        return nowMs < until
    }

    fun reset() {
        skipUntil = 0L
    }
}

/**
 * 方案 A 下的读屏对齐缓冲：
 * - 天坦读屏全屏屏蔽生效 时不走延迟（0ms 立即播报）；
 * - 解说/保益/点明下，单字移动与单字选字让位给读屏，多字跳转与文本变更动作使用短落地缓冲避开竞态；
 * - 取消选择 / 选区收拢 / 单字句段跳转可能落入解说 100ms 的 8192 位差<=1 播报（含文字解释），
 *   用 [cancelSelectionDelayMs] 在其开口后干净覆盖。
 */
object SelectionOverrideTiming {
    fun selectionDelayMs(readerPackage: String): Long = 30L

    fun cancelSelectionDelayMs(readerPackage: String): Long =
        if (ReaderDetection.isTalkman(readerPackage) || readerPackage.isEmpty()) 140L else 45L

    fun textChangeDelayMs(readerPackage: String): Long = 55L

    fun fallbackMs(afterSelMs: Long): Long = afterSelMs + 90L
}

/** 手势反馈统一文案格式：涉及文字的操作一律先念完整文字，再念“已xx”。 */
object GestureSpeechFormat {
    fun selected(text: String): String = if (text.isEmpty()) "" else "${text}已选中"
    fun deselected(text: String): String = if (text.isEmpty()) "" else "${text}已取消"
    fun deleted(text: String, count: Int): String = when {
        text.isNotEmpty() -> "${text}已删除"
        count > 0 -> "${count}个字已删除"
        else -> "已删除"
    }
    fun copied(text: String, count: Int): String = if (text.isEmpty()) "已复制" else "${text}已复制"
    fun cut(text: String, count: Int): String = if (text.isEmpty()) "已剪切" else "${text}已剪切"
    fun pasted(text: String, count: Int): String = if (text.isEmpty()) "已粘贴" else "${text}已粘贴"
    fun committed(text: String, count: Int): String = if (text.isEmpty()) "已上屏" else "${text}已上屏"
    fun cleared(): String = "编辑框已清空"

    fun formatRemoved(removed: String, spokenSingle: (String) -> String): String {
        if (removed.isEmpty()) return ""
        val n = removed.codePointCount(0, removed.length)
        if (n == 1 && removed.length == 1) {
            return when (val ch = removed[0]) {
                ' ' -> "空格"
                '\n' -> "换行"
                else -> spokenSingle(ch.toString())
            }
        }
        if (removed.all { it == ' ' }) return "${n}个空格"
        if (removed.all { it == '\n' || it == '\r' }) {
            val lines = removed.replace("\r\n", "\n").count { it == '\n' }.coerceAtLeast(1)
            return "${lines}个换行"
        }
        return removed.replace("\r\n", "\n").replace("\n", "换行")
    }
}

/**
 * 极速连滑防漏读检测器（仅用于解说/保益/点明等由读屏念单字的场景）：
 * - 正常逐字滑动（相邻两次间隔 > [maxGapMs]）每次都让读屏稳定念出，绝不抢麦补念；
 * - 只有相邻两次滑动间隔 <= [maxGapMs]（落入读屏 100ms 8192 去抖窗口，读屏会因位差 >1 静默漏念）
 *   才在停手后补念最后一格。
 */
class RapidMoveDetector(private val maxGapMs: Long = 150L) {
    private var lastStepAt = 0L
    private var rapidCount = 0
    private var pendingText = ""

    fun record(nowMs: Long, text: String): Boolean {
        val consecutiveRapid = lastStepAt > 0L && nowMs >= lastStepAt && (nowMs - lastStepAt) <= maxGapMs
        lastStepAt = nowMs
        if (consecutiveRapid) {
            rapidCount = if (rapidCount < 2) 2 else rapidCount + 1
            pendingText = text
            return true
        }
        rapidCount = 1
        pendingText = ""
        return false
    }

    fun consumePending(): Pair<Int, String> {
        val count = rapidCount
        val text = pendingText
        rapidCount = 0
        pendingText = ""
        lastStepAt = 0L
        return if (count >= 2 && text.isNotEmpty()) count to text else 0 to ""
    }

    fun reset() {
        lastStepAt = 0L
        rapidCount = 0
        pendingText = ""
    }
}

/**
 * 候选栏翻页合并器：
 * 豆包触发加载更多候选时，快照可能返回“全量累计列表”（如 0..39），也可能只返回“新一页或滑动窗口”（如 20..39）。
 * 统一按引擎序号（或文本去重）保留之前已加载的页，确保翻到下一页后向左滑能无缝回到上一页。
 */
object CandidatePages {
    /** 返回未筛选候选表中的下标，-1 表示该方向没有单汉字。 */
    fun nextSingle(items: List<String>, selected: Int, direction: Int): Int {
        val range = if (direction > 0) (selected + 1)..items.lastIndex else (selected - 1) downTo 0
        return range.firstOrNull { io.github.doubaoa11y.Han.isSingleHan(items[it]) } ?: -1
    }

    data class Merged(val items: List<String>, val engineIdx: List<Int>, val firstNew: Int)

    fun merge(
        prevItems: List<String>,
        prevEng: List<Int>,
        incomingItems: List<String>,
        incomingEng: List<Int>,
        hasEngineIdx: Boolean = true,
    ): Merged {
        if (prevItems.isEmpty()) {
            return Merged(incomingItems, incomingEng, if (incomingItems.isEmpty()) -1 else 0)
        }
        if (incomingItems.isEmpty()) {
            return Merged(prevItems, prevEng, -1)
        }
        // 全量累计列表：新快照直接以旧列表开头且更长
        if (incomingItems.size > prevItems.size && incomingItems.subList(0, prevItems.size) == prevItems) {
            return Merged(incomingItems, incomingEng, prevItems.size)
        }
        val outItems = ArrayList<String>(prevItems.size + incomingItems.size)
        val outEng = ArrayList<Int>(prevItems.size + incomingItems.size)
        outItems.addAll(prevItems)
        outEng.addAll(prevEng)
        var firstNew = -1
        if (hasEngineIdx && prevEng.size == prevItems.size && incomingEng.size == incomingItems.size) {
            val seen = HashSet<Int>(prevEng)
            for (i in incomingItems.indices) {
                val e = incomingEng[i]
                if (seen.add(e)) {
                    if (firstNew < 0) firstNew = outItems.size
                    outItems.add(incomingItems[i])
                    outEng.add(e)
                }
            }
            if (firstNew >= 0) return Merged(outItems, outEng, firstNew)
        }
        // 降级：没有引擎序号或序号重叠但出现了全新候选词时，按词去重追加
        val seenText = HashSet<String>(prevItems)
        for (i in incomingItems.indices) {
            val w = incomingItems[i]
            if (seenText.add(w)) {
                if (firstNew < 0) firstNew = outItems.size
                outItems.add(w)
                outEng.add(incomingEng.getOrElse(i) { outItems.size - 1 })
            }
        }
        return Merged(outItems, outEng, firstNew)
    }
}

/**
 * 候选栏条目文本匹配：
 * 豆包候选栏对长常用语（CandidateItemCommonPhraseView）和超长候选词会直接截断 TextView 文案并拼接“...”/“…”
 * （例如完整内容「https://jieshuo.ltd/」在候选栏里显示为「https://ji...」），也可能折叠换行/连续空白。
 * 这里区分精确匹配与截断匹配，既允许常用语/长候选正常命中，又避免把普通短候选误判为长词的前缀。
 */
object CandidateTextMatch {
    enum class Kind { NONE, TRUNCATED, EXACT }

    private val whitespaceRegex = Regex("\\s+")
    private val lineBreakRegex = Regex("[\\r\\n]+")

    fun match(displayed: String?, word: String): Kind {
        val rawShown = displayed?.trim().orEmpty()
        val rawWord = word.trim()
        if (rawShown.isEmpty() || rawWord.isEmpty()) return Kind.NONE
        if (rawShown == rawWord) return Kind.EXACT

        val shownNormSpace = rawShown.replace(whitespaceRegex, " ")
        val wordNormSpace = rawWord.replace(whitespaceRegex, " ")
        val wordNoBreaks = rawWord.replace(lineBreakRegex, "")
        if (shownNormSpace == wordNormSpace || rawShown == wordNoBreaks) return Kind.EXACT

        if (matchesEllipsis(rawShown, rawWord) ||
            matchesEllipsis(shownNormSpace, wordNormSpace) ||
            matchesEllipsis(rawShown, wordNoBreaks)
        ) {
            return Kind.TRUNCATED
        }
        return Kind.NONE
    }

    private fun matchesEllipsis(shown: String, word: String): Boolean {
        val tailPrefix = stripTrailingEllipsis(shown)
        if (tailPrefix != null) {
            if (tailPrefix.isNotEmpty() && word.length > tailPrefix.length && word.startsWith(tailPrefix)) return true
            val pTrim = tailPrefix.trimEnd()
            if (pTrim.isNotEmpty() && word.length > pTrim.length && word.startsWith(pTrim)) return true
        }
        val sep = when {
            "..." in shown -> "..."
            "…" in shown -> "…"
            else -> return false
        }
        val idx = shown.indexOf(sep)
        if (idx <= 0 || idx + sep.length >= shown.length) return false
        val prefix = shown.substring(0, idx)
        val suffix = shown.substring(idx + sep.length)
        if (prefix.isEmpty() || suffix.isEmpty()) return false
        return word.length > prefix.length + suffix.length &&
            word.startsWith(prefix) && word.endsWith(suffix)
    }

    private fun stripTrailingEllipsis(s: String): String? = when {
        s.endsWith("...") -> s.dropLast(3)
        s.endsWith("…") -> s.dropLast(1)
        else -> null
    }
}

/**
 * 双指单击/双击与滑/拖判定纯逻辑策略：
 * - 双指双击窗口以“第 1 拍抬手到第 2 拍按下”的空中间隔衡量，避免第 2 拍按住耗时吃掉窗口；
 * - 拖动开启且当前方向绑定了拖动动作时，先挂起普通滑动，短按抬手走普通滑动、按住超过进入阈值走拖动，绝不同时触发两次。
 */
object TwoFingerTapPolicy {
    fun doubleGapMs(sensitivity: Int): Long = when (sensitivity) {
        0 -> 440L
        2 -> 340L
        else -> 380L
    }

    fun isDoubleTap(
        pending: Boolean,
        firstUpAt: Long,
        secondDownAt: Long,
        dx: Float,
        dy: Float,
        radius: Float,
        gapMs: Long,
    ): Boolean {
        if (!pending || firstUpAt <= 0L) return false
        val dt = secondDownAt - firstUpAt
        if (dt < 0L || dt > gapMs) return false
        return kotlin.math.abs(dx) <= radius && kotlin.math.abs(dy) <= radius
    }

    fun shouldDeferSlideForDrag(dragEnabled: Boolean, dragAction: Int): Boolean =
        dragEnabled && dragAction != 0
}

/** 常用语手势导航与 owner 参数提取纯逻辑策略（供单元测试与 PhraseNav 共用）。 */
object PhraseNavPolicy {
    const val BOUNDARY_NONE = 0
    const val BOUNDARY_FIRST = -1
    const val BOUNDARY_LAST = 1

    data class StepOutcome(val index: Int, val hitBoundary: Boolean, val boundaryKind: Int)

    fun extractOwnerArg(args: Array<Any?>): String? {
        val candidate = (args.getOrNull(3) as? String)?.takeIf { it.contains(".dict/user") }
            ?: args.firstOrNull { it is String && it.contains(".dict/user") } as? String
            ?: return null
        return candidate.trimEnd('/').takeIf { it.isNotEmpty() }
    }

    fun computeStep(size: Int, active: Boolean, currentCursor: Int, dir: Int): StepOutcome? {
        if (size <= 0) return null
        if (!active || currentCursor !in 0 until size) {
            return StepOutcome(0, hitBoundary = false, boundaryKind = BOUNDARY_NONE)
        }
        val nextIdx = currentCursor + dir
        return when {
            nextIdx < 0 -> StepOutcome(0, hitBoundary = true, boundaryKind = BOUNDARY_FIRST)
            nextIdx >= size -> StepOutcome(size - 1, hitBoundary = true, boundaryKind = BOUNDARY_LAST)
            else -> StepOutcome(nextIdx, hitBoundary = false, boundaryKind = BOUNDARY_NONE)
        }
    }

    /** 朗读格式：“1. 内容”（全文不截断） */
    fun formatItem(zeroBasedIndex: Int, text: String): String {
        val normalized = text.replace("\r\n", "\n").trim()
        val body = if (normalized.isEmpty()) "空白" else normalized.replace('\n', '，')
        return "${zeroBasedIndex + 1}. $body"
    }

    fun formatCommitLabel(raw: String): String {
        val normalized = raw.replace("\r\n", "\n").trim()
        if (normalized.isEmpty()) return "空白"
        return normalized.replace('\n', '，')
    }
}

/** 工具栏提示条来源分类：排除「说完即发」开关提示，仅将语音录音/识别引导来源视为语音期提示。 */
object ToolbarTooltipPolicy {
    fun isVoiceTooltipSource(sourceName: String): Boolean {
        if (sourceName.isEmpty()) return false
        val upper = sourceName.uppercase()
        if (upper == "VOICE_SEND_MODE") return false
        return upper.contains("VOICE") || upper.contains("ASR") || upper.contains("SPEECH")
    }
}

/** 工具栏「说完即发」状态文案：悬停/聚焦朗读与点击切换反馈共用。 */
object VoiceSendPolicy {
    fun buttonLabel(enabled: Boolean?): String = when (enabled) {
        true -> "说完即发，已开启"
        false -> "说完即发，已关闭"
        null -> "说完即发"
    }
}

/**
 * 撤销核验策略：
 * - 只有完整快照（未截断）且前后均可读取、明确未变化时，才允许对 ctxOk==true 的编辑框补发一次 Ctrl+Z，
 *   避免慢响应或超长文本截断导致“一次撤销发两次”的双重撤销；
 * - 不可读（如密码框）时仅在系统撤销或 Ctrl+Z 至少有一项派发成功时才报已撤销，避免失败仍误报。
 */
object UndoVerifyPolicy {
    enum class Outcome { UNDONE, NO_EFFECT, UNSUPPORTED }

    fun shouldFallbackCtrlZ(
        ctxOk: Boolean,
        beforePresent: Boolean,
        beforeComplete: Boolean,
        afterPresent: Boolean,
        changed: Boolean,
    ): Boolean = ctxOk && beforePresent && beforeComplete && afterPresent && !changed

    fun decide(
        ctxOk: Boolean,
        ctrlZSent: Boolean,
        beforePresent: Boolean,
        beforeComplete: Boolean,
        afterPresent: Boolean,
        changed: Boolean,
    ): Outcome {
        if (changed) return Outcome.UNDONE
        if (!beforePresent || !afterPresent || !beforeComplete) {
            return if (ctxOk || ctrlZSent) Outcome.UNDONE else Outcome.UNSUPPORTED
        }
        return if (ctxOk) Outcome.NO_EFFECT else Outcome.UNSUPPORTED
    }
}

/**
 * 语音开始提示音状态机：
 * 豆包自绘空格长按在 100ms 先通过 KEY_START_RECORD(32) 预启动 AudioRecord（此时尚未进入 ASR），
 * 175ms 才通过 StartAsrOnSpaceLPress 真正进入语音识别。
 * 预录音阶段挂起提示音，待真正进入 ASR 再播；若在预录音阶段被取消则永不播报“幽灵提示音”。
 */
class VoiceStartSoundGate {
    private var preRecordUntil = 0L
    private var soundPending = false
    private var soundPlayed = false

    fun notePreRecord(nowMs: Long, windowMs: Long = 450L) {
        preRecordUntil = nowMs + windowMs.coerceAtLeast(0L)
    }

    /** AudioRecord 开始录音时调用；返回 true 表示应立即播放语音开始提示音。 */
    fun onRecordStart(nowMs: Long): Boolean {
        val inPreRecord = preRecordUntil > 0L && nowMs < preRecordUntil
        if (inPreRecord) {
            soundPending = true
            soundPlayed = false
            return false
        }
        preRecordUntil = 0L
        soundPending = false
        soundPlayed = true
        return true
    }

    /** StartAsrOnSpaceLPress 未被拦截且真正进入 ASR 时调用；返回 true 表示应补播此前挂起的提示音。 */
    fun onSpaceAsrEntered(recording: Boolean): Boolean {
        preRecordUntil = 0L
        if (recording && soundPending && !soundPlayed) {
            soundPending = false
            soundPlayed = true
            return true
        }
        soundPending = false
        return false
    }

    fun onStopOrDiscard() {
        preRecordUntil = 0L
        soundPending = false
        soundPlayed = false
    }
}

/**
 * 录音实例跟踪策略（ours.14）：ours.13 实例比对新开卡死路——迟到的预录音实例
 * start 覆盖 active 指针，真 ASR 的 stop 被当旧实例忽略，泄漏实例永不 stop，
 * recording/buffering 永久卡死，组字全被吞进 held，候选不上屏、打字不行。
 * 裁决一律以 active 实例的真实 recordingState 为准，不只认指针相等。
 */
object RecorderTrackPolicy {
    enum class Start { ADOPT, IGNORE_REENTRY }
    enum class Stop { CLEAR, IGNORE }

    /**
     * ours.15：正常时序是预录音 A（100ms）先 start、ASR B（175ms）后 start，
     * 后到者必须接管，否则 B 的 stop 被忽略、死活押在 A 会不会自己停上（ours.14 先到赢之病）。
     * 只有「ASR 已进入、且这次 start 带着未消费的预录音标记」才是迟到的预录音实例，忽略它
     * （ours.13 后到赢之病）。无标记的后到实例（工具栏语音等）一律接管。
     */
    fun decideStart(
        recording: Boolean,
        sameInstance: Boolean,
        activeStillRecording: Boolean,
        asrEntered: Boolean = false,
        preRecordPending: Boolean = false,
    ): Start = when {
        !recording -> Start.ADOPT
        sameInstance -> Start.IGNORE_REENTRY
        asrEntered && preRecordPending && activeStillRecording -> Start.IGNORE_REENTRY
        else -> Start.ADOPT
    }

    fun decideStop(recording: Boolean, sameInstance: Boolean, activeStillRecording: Boolean): Stop = when {
        !recording -> Stop.IGNORE
        sameInstance -> Stop.CLEAR
        // 旧实例 stop、active 还在录：忽略（预录音先停、ASR 继续）
        activeStillRecording -> Stop.IGNORE
        // active 已死却没清标志：任何 stop 都清，防 stale 卡死
        else -> Stop.CLEAR
    }

    fun shouldHealOnManualInput(recording: Boolean, activeStillRecording: Boolean): Boolean =
        recording && !activeStillRecording

    /** 手动打字一律结束说完再上屏缓冲：组字绝不能被语音缓冲吞，哪怕 recording 标志还亮着。 */
    fun shouldEndBufferingOnManualInput(buffering: Boolean, recording: Boolean): Boolean = buffering
}

/** ours.15 候选上屏潜伏门策略：长组字才触发的五道门统一裁决。 */
object CandidateCommitPolicy {
    enum class Route { BOUND, EXACT_POSITION }

    /** 部分上屏：残余拼音快照先到、commitText 后到时保留残余候选，不被 clearView 抹掉。 */
    fun keepResidual(pinyin: String, prevPinyin: String, snapshotAgeMs: Long, dispatched: Boolean): Boolean =
        pinyin.isNotBlank() && prevPinyin.length > pinyin.length &&
            prevPinyin.endsWith(pinyin) && snapshotAgeMs in 0L..600L

    /** selectionLost 不再硬失败：有候选就清标志、按当前 sel 上屏。 */
    fun recoverSelectionLost(selectionLost: Boolean, hasCandidates: Boolean): Boolean =
        selectionLost && hasCandidates

    /** 重复词/rawPosition=-1 不再硬失败：有确切宿主位置就按位置精确点击消歧。 */
    fun route(wordCount: Int, rawPosition: Int, hostPosition: Int): Route =
        if ((wordCount != 1 || rawPosition == -1) && hostPosition >= 0) Route.EXACT_POSITION else Route.BOUND

    /** 摸选期间快照更新：词还在当前表里就接受，不因序号变化判死。 */
    fun acceptTouched(editorSame: Boolean, snapshotSame: Boolean, wordPresent: Boolean): Boolean =
        editorSame && wordPresent

    enum class Dispatch { TOUCH_INNER, TOUCH_ITEM }

    /**
     * ours.16：候选上屏绝不走 wrapper performClick。1.5.13 wrapper 的
     * OnClickListener（lm.g）守无障碍焦点状态（isAccessibilityFocused/
     * CandidateDrawRecyclerView.f/g/h/j），模块手势路不给候选无障碍焦点，
     * performClick 被静默吞（日志无失败行、commit 永不落字；emoji 类
     * 型豁免所以偶能成）。官方自己的点击路（views.f.invoke）是校验后对
     * 内层 CandidateItemView dispatchTouchEvent DOWN/UP，触发
     * OnCandidateButtonDown/Up 原生对。照官方路走内层触摸。
     */
    fun dispatch(hasInnerChild: Boolean, wrapperClickable: Boolean): Dispatch =
        if (hasInnerChild) Dispatch.TOUCH_INNER else Dispatch.TOUCH_ITEM
}
