package io.github.doubaoa11y.hook

/**
 * 超级联想播报的纯裁决（ours.10 搬旧模块丙项，判据按 1.5.13 重写；
 * 开关 superAssocSpeak 默认关）：
 *  - 到达播报：面板候选项数 >0 才成句「超级联想 共 N 条」；
 *  - 上屏确认：旧判据靠 commitText 调用链特征帧，1.5.13 里
 *    commitSuperAssociation 只剩合成引用元数据、不在真实栈帧上，已失效。
 *    新判据三条全立才播：面板开着、近期有来源串逐字 super_association
 *    的 KeyboardJni.commitString 请求（记账在 SuperAssocAnnounce）、
 *    落字文本与请求文本一致。以落字为准，请求本身不播，native 失败
 *    不会播假确认；来源串改名时静默不播、不误播。
 * 截断口径沿旧模块：≤48 字全播；更长取头 32 字＋尾 8 字＋总字数。
 */
object AssocAnnouncePolicy {

    /** 上屏确认全播上限（字） */
    const val CONFIRM_FULL_LEN = 48
    const val CONFIRM_HEAD_LEN = 32
    const val CONFIRM_TAIL_LEN = 8

    /** commitString 请求记账的有效窗（请求→异步切焦点→落字，留足余量） */
    const val REQUEST_WINDOW_MS = 10_000L

    /** 超级联想上屏的来源串（1.5.13 ASC 实证逐字值） */
    const val SUPER_ASSOC_SOURCE = "super_association"

    fun arrivalText(count: Int): String? =
        if (count > 0) "超级联想 共 $count 条" else null

    fun isSuperAssocSource(source: String?): Boolean = source == SUPER_ASSOC_SOURCE

    /** 上屏确认文案：面板未开/无请求/文本不一致/请求过期/空文本任一 → null 不播 */
    fun confirmationText(
        text: String,
        panelOpen: Boolean,
        requestText: String?,
        requestAgeMs: Long,
    ): String? {
        if (!panelOpen) return null
        if (requestText == null || requestAgeMs < 0 || requestAgeMs > REQUEST_WINDOW_MS) return null
        val t = text.trim()
        if (t.isEmpty() || t != requestText.trim()) return null
        return "已上屏：" + clipCommit(t)
    }

    fun clipCommit(t: String): String =
        if (t.length <= CONFIRM_FULL_LEN) t
        else t.substring(0, CONFIRM_HEAD_LEN) + "…" +
            t.substring(t.length - CONFIRM_TAIL_LEN) + "，共 ${t.length} 字"
}
