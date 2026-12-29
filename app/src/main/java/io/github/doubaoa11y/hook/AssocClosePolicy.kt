package io.github.doubaoa11y.hook

/**
 * 超级联想面板关闭入口的命中映射裁决（ours.10 搬旧模块丁项；
 * 1.5.13 构造未变，30dp 关闭小盒仍被满幅标题盖死）：
 * 命中层把标题行**最左一段**整体映射为关闭目标，段宽＝行宽 15%，
 * 认领条件全是行内实况逐字核对（标题「超级联想」、同行关闭图标描述
 * 「关闭超级联想」、行属 SuperAssociationView 在 VirtualKeys 查）。
 *
 * 关闭转调按形状定位，不写死混淆名：InputViewRoot 上
 * (boolean, SuperAssociationCloseReason) 两参形（1.5.7 及以前）或
 * (boolean, SuperAssociationCloseReason, Function1) 三参形（1.5.9 起，
 * 回调传 null 与真按钮同款）。形状多命中不猜，返回 null 回退真按钮
 * 合成点击；转调后还须验面板真脱附（焦点标志门会让转调空转）。
 */
object AssocClosePolicy {

    /** 标题行左段占行宽比例（可达域放大口径） */
    const val LEFT_FRACTION = 0.15f

    /** 面板标题文本（资源实值，逐字为准） */
    const val TITLE_TEXT = "超级联想"

    /** 关闭图标的官方描述（资源实值，逐字为准） */
    const val CLOSE_LABEL = "关闭超级联想"

    private const val REASON_SUFFIX = "SuperAssociationCloseReason"
    private const val FUNCTION1 = "kotlin.jvm.functions.Function1"

    /** 点在标题行左段内（relX 为点相对行左缘的横坐标，单位与行宽同为 px） */
    fun isCloseSegment(relX: Float, rowWidth: Int): Boolean =
        rowWidth > 0 && relX >= 0f && relX < rowWidth * LEFT_FRACTION

    fun isTitleText(text: CharSequence?): Boolean = text?.toString() == TITLE_TEXT

    fun isCloseDesc(desc: CharSequence?): Boolean = desc?.toString() == CLOSE_LABEL

    fun isDismissShape(paramTypeNames: List<String>): Boolean {
        if (paramTypeNames.size !in 2..3) return false
        if (paramTypeNames[0] != "boolean") return false
        if (!paramTypeNames[1].endsWith(REASON_SUFFIX)) return false
        if (paramTypeNames.size == 3 && paramTypeNames[2] != FUNCTION1) return false
        return true
    }

    /** 候选方法参数表里唯一命中的关闭形状参数个数；零命中/多命中返回 null 不猜。 */
    fun chooseDismissArity(candidates: List<List<String>>): Int? {
        val hits = candidates.filter { isDismissShape(it) }
        return if (hits.size == 1) hits[0].size else null
    }
}
