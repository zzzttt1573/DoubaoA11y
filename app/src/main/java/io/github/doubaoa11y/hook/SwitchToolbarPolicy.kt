package io.github.doubaoa11y.hook

import io.github.doubaoa11y.ConfigSpec

/**
 * 键盘上方整行工具栏纯逻辑（复合版段3，自我方 fork SwitchToolbarPolicy
 * 移植小改）。
 *
 * 行底贴键盘顶边，切换芯片恒在末行最右、工具往左排；默认三项工具＋
 * 切换＝一行四个（撤销、收起键盘、无障碍设置）。半屏上半屏都显示，
 * 芯片直接调动作、不经过手势。可自定义增/删/顺序，存串走 ConfigSpec
 * 的 toolbarTools（逗号拼 key，空＝默认三项，整行永不为空）。
 *
 * 功能池 76 项全集的 key/标签/路由表在 ConfigSpec.TOOLBAR_ROW_TOOLS
 * （纯数据，设置页与 hook 共用一份）；本文件的 Tool 由它构建。
 * REDO 出池（上游无恢复），存串含 REDO 时解析自动丢弃。
 * 芯片尺寸向豆包原生工具栏看齐（48dp 高、11sp 字、8dp 横内边距、
 * 4dp 间距，一行约六颗），超出换行、行数不限。标签全池唯一，
 * 布局层凭标签认芯片（切换芯片两标签与池标签互不相同）。
 */
object SwitchToolbarPolicy {

    /** 工具表存串键（ConfigSpec strItems 同名） */
    const val SP_KEY = "toolbarTools"

    /** 芯片间距（dp）：向原生工具栏看齐、一行六颗 */
    const val GAP_DP = 4

    /** 工具执行路由：ACT 派生 / 原生 Q 键 / 额外直调 */
    enum class Route { ACT, NATIVE, EXTRA }

    class Tool internal constructor(
        val key: String,
        val label: String,
        val act: Int,
        val nativeKey: String?,
        val fallbackAct: Int,
    ) {
        companion object {
            /** 存串键名 → 池中工具；未知键名 null（脏数据丢弃） */
            fun fromKey(key: String): Tool? = SwitchToolbarPolicy.POOL.firstOrNull { it.key == key }
        }

        override fun toString(): String = key
    }

    /** 工具池 76 项（添加页顺序即 ConfigSpec 表序） */
    val POOL: List<Tool> = ConfigSpec.TOOLBAR_ROW_TOOLS.map {
        Tool(it.key, it.label, it.act, it.nativeKey, it.fallbackAct)
    }

    /** 默认工具（左→右，切换芯片是宿主固有项、不在表里） */
    val DEFAULT: List<Tool> = ConfigSpec.TOOLBAR_ROW_DEFAULT_KEYS.mapNotNull { Tool.fromKey(it) }

    fun routeKind(tool: Tool): Route = when {
        tool.nativeKey != null -> Route.NATIVE
        tool.act != ConfigSpec.ACT_NONE -> Route.ACT
        else -> Route.EXTRA
    }

    /**
     * ACT 项中不走 GestureMap.run 通用路的三项：收起键盘走静默
     * KeyboardOps.hide(false)；执行发送/发送并收起走放宽
     * FullscreenMode.active 门的工具栏发送路（半屏芯片也要能发）。
     */
    fun isSpecialAct(tool: Tool): Boolean = tool.key in SPECIAL_ACT_KEYS

    private val SPECIAL_ACT_KEYS = setOf("HIDE_IME", "EXECUTE_SEND", "SEND_AND_HIDE")

    /** 解析存串：空/全未知＝默认，未知丢弃、重复首赢（语义在 ConfigSpec） */
    fun parse(raw: String?): List<Tool> =
        ConfigSpec.parseToolbarToolKeys(raw).mapNotNull { Tool.fromKey(it) }

    /** 序列化：逗号拼键名，顺序即行上顺序 */
    fun serialize(tools: List<Tool>): String = tools.joinToString(",") { it.key }

    /** 增/删一处：增附末尾，删整项去掉；删最后一个工具时拒绝（至少留一项） */
    fun withVisibility(tools: List<Tool>, tool: Tool, visible: Boolean): List<Tool> {
        val keys = ConfigSpec.withToolbarToolKey(tools.map { it.key }, tool.key, visible)
        return keys.mapNotNull { Tool.fromKey(it) }
    }

    /** 换位：越界无操作，原表不动 */
    fun reorder(tools: List<Tool>, fromIndex: Int, toIndex: Int): List<Tool> =
        ConfigSpec.moveToolbarToolKey(tools.map { it.key }, fromIndex, toIndex)
            .mapNotNull { Tool.fromKey(it) }

    /**
     * 换行布局：工具按配置顺序、切换芯片恒在最后；逐项累加占宽，
     * 超行宽即另起一行（切换芯片恒在末行最右）。measure 返回该项占宽
     * （芯片宽＋右侧间距；末项尾间距多算一个、无害）。单项超行宽也
     * 独占一行（不丢项）。返回标签行（标签唯一，布局层凭标签认芯片）。
     */
    fun layoutRows(
        tools: List<Tool>,
        switchLabel: String,
        maxRowWidthPx: Int,
        measure: (String) -> Int,
    ): List<List<String>> {
        val items = tools.map { it.label } + switchLabel
        val rows = mutableListOf<MutableList<String>>()
        var current = mutableListOf<String>()
        var currentWidth = 0
        for (item in items) {
            val w = measure(item)
            if (current.isNotEmpty() && currentWidth + w > maxRowWidthPx) {
                rows.add(current)
                current = mutableListOf()
                currentWidth = 0
            }
            current.add(item)
            currentWidth += w
        }
        if (current.isNotEmpty()) rows.add(current)
        return rows
    }

    /**
     * 中文单字占宽系数（我方 0.7.51 真机校准：1em 模型与实测窗宽
     * 分毫不差，系数取 1.0）。buildRow 量的是真 TextView，本函数只供
     * 单测估计一行占宽；真机分行以实测为准。
     */
    const val CJK_WIDTH_FACTOR = 1.0f

    /** 单颗芯片占宽估计（px）：字数×字号×密度×系数＋两侧内边距，不含间距 */
    fun chipWidthPx(label: String, textSp: Float, padDp: Float, density: Float): Int {
        val textPx = label.length * textSp * density * CJK_WIDTH_FACTOR
        val padPx = 2f * padDp * density
        return (textPx + padPx + 0.5f).toInt()
    }

    /** 一行总占宽估计（px）：各芯片宽＋芯片间间距（末项后无间距） */
    fun rowWidthPx(
        labels: List<String>,
        textSp: Float,
        padDp: Float,
        gapDp: Float,
        density: Float,
    ): Int {
        if (labels.isEmpty()) return 0
        var total = 0
        for (label in labels) total += chipWidthPx(label, textSp, padDp, density)
        total += (labels.size - 1) * (gapDp * density + 0.5f).toInt()
        return total
    }
}
