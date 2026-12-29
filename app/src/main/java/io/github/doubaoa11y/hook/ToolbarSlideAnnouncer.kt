package io.github.doubaoa11y.hook
// 复合版段3：自我方 fork（foundation/fullscreen）整行工具栏移植，纯逻辑未改语义。

/**
 * 工具栏触摸流 MOVE 播报纯逻辑（0.7.52，病根 A）。
 *
 * 行内换芯片报芯片名；行下报手指下名字（原生栏项→键盘键，统一查表，
 * 不再只查键盘键——滑过豆包原生栏不再静默）；行上静默；同名不重复报；
 * 离行清芯片记忆，滑回行内重报芯片名。只算播报名，不碰 View、不报不点。
 * 调用方（installToolbarTouch 的 MOVE 分支）按返回值播报。
 */
class ToolbarSlideAnnouncer {

    private var lastChipIndex: Int = -1
    private var lastName: String? = null

    /**
     * MOVE 播报：返回要报的名字，null＝静默。
     * @param leftDown 手指当前在行下；leftUp 手指当前在行上
     * @param chipIndex 行内芯片下标（-1＝不在芯片上）；chipName 其名字
     * @param underFingerName 行下手指下的名字（原生栏项／键，调用方统
     *   一查表得到；行内时忽略）
     */
    /** DOWN 时记下起始芯片（DOWN 已报过名，MOVE 停在同一颗不重报）。 */
    fun seed(chipIndex: Int) {
        lastChipIndex = chipIndex
        lastName = null
    }

    fun onMove(
        leftDown: Boolean,
        leftUp: Boolean,
        chipIndex: Int,
        chipName: String?,
        underFingerName: String?,
    ): String? {
        // 离行：清芯片记忆，滑回行内重报芯片名（0.7.52；旧代码不清，
        // 滑回同一颗芯片不报）。
        if (leftDown || leftUp) lastChipIndex = -1
        if (leftDown) {
            // 行下：报手指下名字（原生栏项／键，调用方统一查表得到），
            // 换名才报；手指下没东西（缝隙）静默。
            if (underFingerName != null && underFingerName != lastName) {
                lastName = underFingerName
                return underFingerName
            }
            return null
        }
        if (leftUp) return null
        // 行内：换芯片才报芯片名；缝隙（不在芯片上）保持，不报。
        if (chipIndex >= 0 && chipIndex != lastChipIndex) {
            lastChipIndex = chipIndex
            lastName = null
            return chipName
        }
        return null
    }

    /** 新触摸流开始：清全部记忆。 */
    fun reset() {
        lastChipIndex = -1
        lastName = null
    }
}
