package io.github.doubaoa11y.hook

/** 豆包原生设置页补标签的纯判定（ours.3 全页扫漏）。 */
object SettingsLabelPolicy {
    fun titleOf(candidates: List<String?>): String? =
        candidates.firstNotNullOfOrNull { it?.trim()?.takeIf { s -> s.isNotEmpty() } }

    fun switchState(checked: Boolean) = if (checked) "已开启" else "已关闭"

    fun checkState(checked: Boolean, radio: Boolean) = when {
        radio && checked -> "已选中"
        radio -> "未选中"
        checked -> "已勾选"
        else -> "未勾选"
    }

    /** 单选组选项带组名：焦点落在选项行也知道是哪组（口水词去除，保留原文）。 */
    fun groupLabel(section: String?, option: String?): String? {
        val o = option?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val g = section?.trim()?.takeIf { it.isNotEmpty() && it != o } ?: return o
        return "$g，$o"
    }

    /** 可点行自己没文字没标签、行内有文字时才补，避免盖掉已有名字。 */
    fun needsRowLabel(
        clickable: Boolean,
        ownText: String?,
        contentDescription: String?,
        descendantText: String?,
    ): Boolean = clickable &&
        ownText.isNullOrBlank() &&
        contentDescription.isNullOrBlank() &&
        !descendantText.isNullOrBlank()

    /** 整页容器不算行；行内只有一个开关/复选时仍算一行。 */
    fun isLeafRow(clickableDescendantCount: Int, hasToggle: Boolean): Boolean =
        clickableDescendantCount == 0 || (hasToggle && clickableDescendantCount <= 1)
}
