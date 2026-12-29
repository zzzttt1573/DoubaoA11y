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
        // 子页同类不支持行（ours.10 深挖逐项：智能联想三行+联想栏卡、
        // 辅助输入四开关、键盘布局/按键反馈/语音子页开关与选择行）。
        // 后缀剥名本可覆盖，写进表是为官方覆盖后靠 id+标题重绑、
        // 以及 Binding update 前置中和时认得出（那时标签还没写上）。
        "intelligent_association_item", "bar_entries_card", "send_association_item",
        "enable_letter_digit_space", "english_auto_space",
        "enable_first_letter_capitalization", "enable_double_click_space",
        "key_feedback_response_speed", "key_feedback_repose_container",
        "key_enable_26key_bubble",
        "toolbox_style_settings_item", "kbd_pinyin_location_item",
        "settings_image_entrance_custom_symbol",
        "enable_key_fusiyin_list_item", "enable_key_enter_list_item",
        "offline_download_item", "enable_offline_asr_item", "enable_switch_cell_item",
    )

    /**
     * 解锁行分型（ours.10 根治假状态）：导航行行内埋着 GONE 的
     * item_switch_button 且无人赋值，旧版把它的默认值 false 报成
     * 「已关闭」，外面恒关闭、里面真开启。分型只认可见 toggle：
     *  - SWITCH：恰一个可见开关/复选且可点子项不多，报真状态、
     *    点击打开关本体；
     *  - CONTAINER：多个 toggle 或多个可点子项（如联想栏卡＝总开关
     *    +三档选项），容器只报名字不报状态、不冒充开关，子项各自成节点；
     *  - NAV：其余入口行，只报正名+可点击，绝不报状态。
     */
    enum class Kind { NAV, SWITCH, CONTAINER }

    fun classify(visibleToggleCount: Int, clickableDescendantCount: Int): Kind = when {
        visibleToggleCount >= 2 || clickableDescendantCount >= 3 -> Kind.CONTAINER
        visibleToggleCount == 1 -> Kind.SWITCH
        clickableDescendantCount >= 2 -> Kind.CONTAINER
        else -> Kind.NAV
    }

    fun reportsState(kind: Kind): Boolean = kind == Kind.SWITCH

    /**
     * 解锁开关行点后播报：读监听跑完后的真值报，值没变也报当前值
     * （让用户知道没生效/被压制）。[suppressedNote] 如发送后联想被
     * 智能联想总开关压住时附注原因。
     */
    fun announceText(
        label: String,
        checked: Boolean,
        isSwitch: Boolean,
        suppressedNote: String? = null,
    ): String {
        val state = if (isSwitch) SettingsLabelPolicy.switchState(checked)
        else SettingsLabelPolicy.checkState(checked, radio = true)
        val base = "$label，$state"
        return if (suppressedNote.isNullOrBlank()) base else "$base（$suppressedNote）"
    }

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
