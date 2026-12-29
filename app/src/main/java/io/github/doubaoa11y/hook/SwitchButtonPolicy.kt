package io.github.doubaoa11y.hook

/**
 * 整行工具栏宿主纯逻辑（复合版段3，自我方 fork SwitchButtonPolicy
 * 移植小改）。
 *
 * 复合版单宿主：整行是 IME decor 的子 View（与上半屏手势层同级、
 * z 序在其上），行底贴键盘顶边（含工具栏/候选栏的板顶），右缘对齐。
 * 我方原双宿主（半屏 panel 小窗＋全屏覆盖层）不搬：半屏下整行落在
 * 键盘触摸区之外，靠 onComputeInsets 把行矩形并入触摸区域（见
 * SwitchButton.onComputeInsets），触摸/悬停在根视图路由层 hit-test
 * 转发（KeyboardViewHooks Owner.TOOLBAR）。
 *
 * 显隐：键盘未显示/整行开关关→不挂；模块面板开（编辑面板/定制
 * 工具栏编辑态/读屏面板）→藏。录音中整行不隐藏（段3 定死：
 * 语音输入开关/语音条芯片在录音中要摸得到、能停录）；我方原
 * 「超级联想开藏行」信号上游无对应物，丢弃（行在候选栏之上，
 * 与联想条不冲突，真机验收看遮挡）。
 * 切换芯片标签取目标状态语义：当前上半屏始终时读「上半屏仅候选」，
 * 反之读「上半屏始终」——标签跟将要切到的状态，不跟瞬时立态。
 */
object SwitchButtonPolicy {

    /** 芯片高（dp）：标准触摸目标 44–48dp 级，取 48 */
    const val BUTTON_HEIGHT_DP = 48

    /** 芯片横向内边距（dp）：一行六颗，内容宽＝文字＋内边距 */
    const val BUTTON_PADDING_X_DP = 8

    /** 芯片文字大小（sp）：一行六颗 */
    const val BUTTON_TEXT_SP = 11f

    /** 整行是否应显示。信号读不到时调用方按 false 传（fail-open 面板信号除外，见 SwitchButton）。 */
    fun shouldShow(
        keyboardVisible: Boolean,
        rowOn: Boolean,
        modulePanelOpen: Boolean,
    ): Boolean {
        if (!keyboardVisible || !rowOn) return false
        if (modulePanelOpen) return false
        return true
    }

    /** 切换芯片标签：目标状态语义 */
    fun label(upperAlways: Boolean): String =
        if (upperAlways) "上半屏仅候选" else "上半屏始终"

    /**
     * decor 子 View 的 topMargin：行底贴键盘顶边。
     * keyboardTopInWindow 是键盘顶边在 decor 窗口坐标里的 y；
     * 放不下（顶边之上不够一行高）或尺寸未知返回 null，调用方不挂/保持。
     */
    /**
     * 整行锚点顶边（屏幕坐标，ours.8 两行共存）：取 InputView 顶与
     * 原生候选/工具栏带顶中更靠上者，行底贴锚点——原生带无论在
     * InputView 内还是其上，整行都不压原生工具栏。两者都拿不到回 null。
     */
    fun anchorTop(inputTop: Int?, barTop: Int?): Int? = when {
        inputTop == null -> barTop
        barTop == null -> inputTop
        else -> minOf(inputTop, barTop)
    }

    fun rowTopMargin(keyboardTopInWindow: Int, rowHeight: Int): Int? {
        if (rowHeight <= 0 || keyboardTopInWindow < rowHeight) return null
        return keyboardTopInWindow - rowHeight
    }
}
