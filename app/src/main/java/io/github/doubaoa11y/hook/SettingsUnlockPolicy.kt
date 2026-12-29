package io.github.doubaoa11y.hook

/**
 * 豆包官方设置页「暂不支持设置」行解锁的纯判定（ours.6）。
 *
 * 官方 1.5.13 设置页白名单外行统一绑标签「××，暂不支持设置」且撤掉
 * ACTION_CLICK（work/composite6-official-unsupported.md §3.6，共 13 行：
 * 版式选择手写/笔画/五笔 3 行 + 设置主页 8 行 + 用户反馈 + 账号）。
 * :Setting 进程不压官方 Binding，这组标签在复合版里原样露出。
 * 解锁判定：标签带「暂不支持设置」后缀的剥掉后缀即正名（覆盖无 id 的
 * 版式行）；已知行 id 即使标签已被剥过/未绑，也用行内标题兜底，
 * 保证官方覆盖后能重绑。引导横幅官方故意隐藏，不解锁。
 */
object SettingsUnlockPolicy {
    private val UNSUPPORTED_SUFFIXES = listOf("暂不支持设置", "已停用")

    /** 官方故意隐藏、不用解锁的行。 */
    private val EXCLUDED_IDS = setOf(
        "settings_guide_banner",
    )

    /** 设置主页被官方标不支持的行 id（1.5.13 资源表实证，含 _list_item 全名与报告简称）。 */
    private val UNLOCK_IDS = setOf(
        // 设置主页 8 行
        "input_prediction_type_list_item", "input_prediction_type",
        "key_auxiliary_input_title_list_item", "key_auxiliary_input_title",
        "intelligent_association_list_item", "intelligent_association",
        "super_transfer_list_item", "super_transfer",
        "enable_sms_permission_list_item", "enable_sms_permission",
        "lexicon_management_list_item", "lexicon_management",
        "system_permission_list_item", "system_permission",
        "desktop_list_item", "desktop",
        // 用户反馈（两 id 同名）+ 账号
        "help_and_tips_view", "help_and_tips",
        "user_feedback_list_item", "user_feedback",
        "iv_right",
        // 版式选择：手写/笔画/五笔（设置页与向导共用 id 时命中；无 id 时靠标签后缀）
        "select_board_hand", "select_board_stroke", "select_board_wubi",
    )

    fun isUnlockId(idName: String?): Boolean =
        idName != null && idName !in EXCLUDED_IDS && idName in UNLOCK_IDS

    /**
     * 这行要不要解锁、解锁后读什么名；null = 不碰。
     * [contentDescription] 是控件当前描述（官方绑的或我方剥过的），
     * [rowTitle] 是行内现读标题。
     */
    fun unlockLabel(idName: String?, contentDescription: String?, rowTitle: String?): String? {
        if (idName != null && idName in EXCLUDED_IDS) return null
        val cd = contentDescription?.trim().orEmpty()
        for (suffix in UNSUPPORTED_SUFFIXES) {
            if (cd.contains(suffix)) {
                val stripped = cd.substringBefore(suffix)
                    .trim().trimEnd('，', ',', '、', '：', ':').trim()
                if (stripped.isNotEmpty()) return stripped
            }
        }
        if (!isUnlockId(idName)) return null
        return rowTitle?.trim()?.takeIf { it.isNotEmpty() }
            ?: cd.takeIf { it.isNotEmpty() }
    }
}
