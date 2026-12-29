package io.github.doubaoa11y.hook

/**
 * TX4 剪贴板同步纯逻辑：发送门控、发送结果分类、记账行格式。
 * binder transact 本身无单测宿主（见 TatansBridge.sendClipPush）。
 *
 * 来源：我方 fork（foundation/fullscreen）ClipPushPolicy＋ClipProbePolicy
 * 的 Outcome/classify 半部；探针件（标记/回执/播报）不移植。复合版与
 * fork 的差别：多一道开关门控（clipPushTiantan，默认关，关时不推）。
 *
 * 记账行绝不含文本内容本身（剪贴板可能含敏感文本），只记长度＋结果。
 * 门控顺序：开关关＞桥未连＞读不到＞与上次相同＞与基线相同（一次性）＞推。
 */
object ClipPushPolicy {

    /** 一次监听回调的裁决。 */
    sealed class Decision {
        /** 推：开关开、桥连着、有新文本。 */
        object Push : Decision()

        /** 开关关（clipPushTiantan 或模块总开关）：不推。 */
        object SkipDisabled : Decision()

        /** 桥没连（含仅代理连接、直连 binder 不在手）：跳过、不排队、不重试。 */
        object SkipBridgeDown : Decision()

        /** 剪贴板无文本（null／空／非文本项）：跳过。 */
        object SkipNoText : Decision()

        /** 与上次已推文本相同（重复回调／重复复制）：跳过，读屏侧去重。 */
        object SkipSameAsLast : Decision()

        /**
         * 与注册时基线相同（一次性基线）：注册前已有的内容，第一次
         * 回调跳过一次；基线由调用方在第一次回调后即消耗，此后相同文本
         * 的真实重抄照常推（旧写法把基线记进 lastPushed，重启后重抄
         * 同一段会被永久判相同跳过）。
         */
        object SkipBaseline : Decision()
    }

    /** 发送结果：发出层面的结论，与读屏是否记账无关。 */
    sealed class Outcome {
        /** transact 接受且无异常回执：只证明发出，不证明记账。 */
        object Sent : Outcome()

        /** 桥未连：未尝试 transact。 */
        object NotConnected : Outcome()

        /** transact 返回 false：binder 死亡或服务端无此事务。 */
        object Rejected : Outcome()

        /** transact/readException 抛异常：kind＝异常类简单名。 */
        class Error(val kind: String) : Outcome()
    }

    /**
     * 门控：开关优先（关时不读不发）；桥未连跳过；文本为空跳过；与上次
     * 已推相同跳过（防同一变化回调两次重复推）；与基线相同跳过一次
     * （调用方须在第一次回调后消耗基线，见 ClipPushWire）；其余推。
     */
    fun decide(
        enabled: Boolean,
        bridgeConnected: Boolean,
        text: CharSequence?,
        lastPushed: String?,
        baseline: String? = null
    ): Decision {
        if (!enabled) return Decision.SkipDisabled
        if (!bridgeConnected) return Decision.SkipBridgeDown
        if (text.isNullOrEmpty()) return Decision.SkipNoText
        if (text.toString() == lastPushed) return Decision.SkipSameAsLast
        if (baseline != null && text.toString() == baseline) return Decision.SkipBaseline
        return Decision.Push
    }

    /**
     * 结果分类：未连＞异常＞transact 返回。errorKind 非空即 Error（异常优先
     * 于返回值——transact 抛异常时返回值无意义）；transactOk==false 即
     * Rejected；其余为 Sent。
     */
    fun classify(connected: Boolean, transactOk: Boolean?, errorKind: String?): Outcome {
        if (!connected) return Outcome.NotConnected
        if (errorKind != null) return Outcome.Error(errorKind)
        if (transactOk == false) return Outcome.Rejected
        return Outcome.Sent
    }

    /** 跳过标签：记账行用，与发送结果标签同口径。 */
    fun skipLabel(decision: Decision): String = when (decision) {
        is Decision.SkipDisabled -> "开关关"
        is Decision.SkipBridgeDown -> "桥没连"
        is Decision.SkipNoText -> "读不到"
        is Decision.SkipSameAsLast -> "与上次相同"
        is Decision.SkipBaseline -> "与基线相同"
        is Decision.Push -> "已发出"
    }

    /** 发送结果标签。 */
    fun resultLabel(outcome: Outcome): String = when (outcome) {
        is Outcome.Sent -> "已发出"
        is Outcome.NotConnected -> "桥没连"
        is Outcome.Rejected -> "未接受"
        is Outcome.Error -> "失败(${outcome.kind})"
    }

    /**
     * 记账行：只记文本长度＋发送前后桥状态＋结果，不记文本内容。
     * 跳过行同样走此格式（result 取跳过标签）。
     */
    fun pushLine(textLen: Int, result: String, bridgeBefore: Boolean, bridgeAfter: Boolean): String =
        "TX4 push len=$textLen bridgeBefore=$bridgeBefore bridgeAfter=$bridgeAfter result=$result"
}
