package io.github.doubaoa11y.hook

/**
 * 联想栏功能入口三选一的正名白名单（0.6.3，乙项）：
 * 豆包 1.5.5 设置「智能联想」页三档行内自带文本（资源实值，aapt2 核过）：
 * 语音／超级联想／语音 + 超级联想。用户真机实证三档在读屏只读到无名
 * 的「样式一」（来源未能从包内钉死，疑节点标签被别处缺省串污染）。
 *
 * 补名铁则：行内 check_box_text 现读文本必须逐字恰为白名单之一才绑，
 * 否则静默不绑——宁可不补，也不许把别的名字误标到别的控件上。
 * 「语音 + 超级联想」的空格是官方文本的一部分，缺空格的近似名拒绝。
 */
object AssoEntryPolicy {

    /** 三档官方文本（与 fragment 绑定顺序无关，认文本不认位置） */
    val ENTRY_LABELS: List<String> = listOf("语音", "超级联想", "语音 + 超级联想")

    /** 行内文本校验：trim 后逐字命中白名单才返回正名，否则 null（不绑） */
    fun labelFor(rawText: String?): String? {
        val t = rawText?.trim().orEmpty()
        return if (t in ENTRY_LABELS) t else null
    }

    /** 选中态读屏文案（单选项口径，与通法二 RadioButton 分支一致） */
    fun stateText(checked: Boolean): String = if (checked) "已选中" else "未选中"
}
