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

    /**
     * 官方已绑的行不抢（ours.10）：白名单页开关/单选行官方 Binding
     * 已给名字+点后播报，模块换 delegate 会吃掉官方播报。只补官方
     * 没绑的行（白名单外页面、setItems 后建的新行）。
     */
    fun shouldAttachName(hasOfficialBinding: Boolean): Boolean = !hasOfficialBinding

    /** 点后播报统一口径：名字，已开启/已关闭（与官方 k6 同文案）。 */
    fun switchAnnounce(label: String, checked: Boolean): String =
        "$label，${switchState(checked)}"

    /** 复选/单选点后播报统一口径：名字，已选中/未选中（或已勾选/未勾选）。 */
    fun checkAnnounce(label: String, checked: Boolean, radio: Boolean): String =
        "$label，${checkState(checked, radio)}"

    /** 整页容器不算行；行内只有一个开关/复选时仍算一行。 */
    fun isLeafRow(clickableDescendantCount: Int, hasToggle: Boolean): Boolean =
        clickableDescendantCount == 0 || (hasToggle && clickableDescendantCount <= 1)
}
