package io.github.doubaoa11y

internal enum class LayoutItem(val bit: Int, val label: String, val shortName: String) {
    TOOLBAR(1, "定制工具栏：只保留剪贴板、上半屏手势、清空编辑框、撤销、收起键盘", "定制工具栏"),
    PINYIN(2, "拼音显示在候选栏（防止读屏重复播报）", "候选栏显示拼音"),
    SYMBOLS(4, "26 键布局：逗号句号分开显示", "逗号句号分开显示"),
    ENTER(8, "回车键发送（部分软件可直接发送，长按换行）", "回车键发送"),
    SPELL(16, "双拼方案设为自然码（保留你当前使用的键盘）", "自然码双拼方案");
}

internal object LayoutPreset {
    const val ALL = 31
    const val NEVER = "layoutPresetNever"
    const val TOKEN = "layoutPresetToken"
    const val MASK = "layoutPresetMask"
    const val MISMATCH = "layoutPresetMismatch"
    const val KNOWN = "layoutPresetKnown"
    const val DONE = "layoutPresetDone"
    const val TIMEOUT = 5000L
    val toolbarKeys = setOf("screenToolbar", "clearToolbar", "undoToolbar")
    val toolbarOrder = listOf("btn_toolbar_clipboard", "btn_a11y_upper_gesture", "btn_a11y_clear_text", "btn_a11y_undo", "btn_hide")

    // 至少有一项已确认不符合推荐配置，且回执字段有效（拒绝越界位与旧协议空回执）。
    fun hasMismatch(known: Int, mismatch: Int): Boolean =
        known in 1..ALL && mismatch in 1..ALL && (mismatch and known.inv()) == 0

    fun mayOffer(known: Int, mismatch: Int, connectedHome: Boolean, agreed: Boolean, busy: Boolean,
                 never: Boolean, shown: Boolean): Boolean =
        hasMismatch(known, mismatch) && connectedHome && agreed && !busy && !never && !shown
}

/** 首页和各级设置是不同 Activity。只在最后一页离开前台时结束会话。 */
internal class LayoutPresetSession {
    private var pages = 0
    var shown = false
        private set

    fun startPage() { pages++ }
    fun markShown() { shown = true }

    fun stopPage(changingConfiguration: Boolean) {
        pages--
        if (pages == 0 && !changingConfiguration) shown = false
    }
}
