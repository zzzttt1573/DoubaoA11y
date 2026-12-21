package io.github.doubaoa11y

/**
 * 温和赞赏提示的纯策略与状态管理（不依赖 Xposed，供设置页与离线检查共用）：
 * - 按真实活跃使用天数（3、7、15、30 天）或前台打开模块次数（10、50、100、150、200 次）触发；
 * - 同一次打开同时跨过多个里程碑时合并为一次弹窗，不连环打扰；
 * - 仅在首页正常生效、无其他高优先级弹窗（须知/异常/推荐布局/更新）且未勾选“不再提示”时出现。
 */
object SponsorPromptPolicy {
    val DAY_MILESTONES: List<Int> = listOf(3, 7, 15, 30)
    val OPEN_MILESTONES: List<Int> = listOf(10, 50, 100, 150, 200)

    const val EXTRA_ACTIVE_DATES = "usageActiveDates"
    const val PREF_NEVER = "sponsorPromptNever"
    const val PREF_OPEN_COUNT = "sponsorOpenCount"
    const val PREF_ACTIVE_DAYS = "sponsorActiveDays"
    const val PREF_USAGE_DATES = "sponsorUsageDates"
    const val PREF_LAST_DAY_MILESTONE = "sponsorLastDayMilestone"
    const val PREF_LAST_OPEN_MILESTONE = "sponsorLastOpenMilestone"

    private const val MAX_STORED_DATES = 90
    private val DATE_RE = Regex("^20[2-9][0-9](0[1-9]|1[0-2])(0[1-9]|[12][0-9]|3[01])$")

    data class MergeResult(val csv: String, val totalDays: Int)

    /**
     * 合并已保存日期与新同步日期（均以 yyyyMMdd 逗号分隔），去重保序并单调累加总天数。
     * 即使日期列表按上限截断或豆包重装清空了宿主侧记录，累计活跃天数也不会倒退。
     */
    fun mergeDates(existingCsv: String?, existingTotal: Int, incomingCsv: String?): MergeResult {
        val existing = parseDates(existingCsv)
        val incoming = parseDates(incomingCsv)
        var added = 0
        val merged = LinkedHashSet<String>(existing)
        for (d in incoming) {
            if (merged.add(d)) added++
        }
        val sorted = merged.sorted()
        val kept = if (sorted.size > MAX_STORED_DATES) sorted.takeLast(MAX_STORED_DATES) else sorted
        val total = maxOf(existingTotal + added, sorted.size)
        return MergeResult(kept.joinToString(","), total)
    }

    private fun parseDates(csv: String?): List<String> {
        if (csv.isNullOrBlank()) return emptyList()
        val out = ArrayList<String>()
        for (part in csv.split(',')) {
            val s = part.trim()
            if (DATE_RE.matches(s)) out.add(s)
        }
        return out
    }

    data class State(
        val activeDays: Int,
        val openCount: Int,
        val lastPromptedDay: Int,
        val lastPromptedOpen: Int,
    )

    data class Gates(
        val normalHome: Boolean,
        val agreed: Boolean,
        val busy: Boolean,
        val never: Boolean,
        val shownThisSession: Boolean,
    )

    data class Prompt(
        val activeDays: Int,
        val openCount: Int,
        val dayMilestone: Int,
        val openMilestone: Int,
        val nextPromptedDay: Int,
        val nextPromptedOpen: Int,
    ) {
        fun title(): String = "感谢支持豆包输入法无障碍"

        fun message(): String {
            val lead = when {
                dayMilestone > 0 && openMilestone > 0 ->
                    "豆包输入法无障碍已陪伴你顺畅使用 $activeDays 天，并已打开模块 $openCount 次。"
                dayMilestone > 0 ->
                    "豆包输入法无障碍已陪伴你顺畅使用 $activeDays 天。"
                activeDays > 0 ->
                    "你已打开豆包输入法无障碍 $openCount 次，模块已陪伴你顺畅使用 $activeDays 天。"
                else ->
                    "你已打开豆包输入法无障碍 $openCount 次。"
            }
            return "$lead\n\n本模块完全免费、开源维护，持续跟进新版豆包输入法与各款读屏适配。如果它确实帮到了你，欢迎请作者喝杯水，鼓励继续维护更新！"
        }
    }

    fun decide(state: State, gates: Gates): Prompt? {
        if (!gates.normalHome || !gates.agreed || gates.busy || gates.never || gates.shownThisSession) {
            return null
        }
        val highestDay = DAY_MILESTONES.lastOrNull { state.activeDays >= it } ?: 0
        val highestOpen = OPEN_MILESTONES.lastOrNull { state.openCount >= it } ?: 0
        val dayDue = highestDay > state.lastPromptedDay
        val openDue = highestOpen > state.lastPromptedOpen
        if (!dayDue && !openDue) return null
        return Prompt(
            activeDays = state.activeDays,
            openCount = state.openCount,
            dayMilestone = if (dayDue) highestDay else 0,
            openMilestone = if (openDue) highestOpen else 0,
            nextPromptedDay = maxOf(state.lastPromptedDay, highestDay),
            nextPromptedOpen = maxOf(state.lastPromptedOpen, highestOpen),
        )
    }
}

/** 跟踪模块前台打开会话：页内子页跳转与屏幕旋转不重复计为“打开模块”。 */
internal class ModuleOpenSession {
    private var pages = 0
    private var rotating = false
    var sponsorPromptShown = false
        private set

    /** 进入前台页面时调用；返回 true 表示是一次新的“打开模块”会话。 */
    fun startPage(): Boolean {
        val freshLaunch = pages == 0 && !rotating
        pages++
        rotating = false
        return freshLaunch
    }

    fun markSponsorPromptShown() {
        sponsorPromptShown = true
    }

    fun stopPage(changingConfiguration: Boolean) {
        pages = (pages - 1).coerceAtLeast(0)
        if (pages == 0) {
            if (changingConfiguration) {
                rotating = true
            } else {
                rotating = false
                sponsorPromptShown = false
            }
        }
    }
}
