package io.github.doubaoa11y.hook

import android.content.Context
import io.github.doubaoa11y.ConfigSpec
import io.github.doubaoa11y.SponsorPromptPolicy
import java.util.Calendar

/**
 * 宿主侧纯本地活跃使用天数统计（仅存 yyyyMMdd 日期，绝不记录输入内容，不联网）。
 * 每天首次有效弹出键盘时最多写入一次 SharedPreferences，随状态回执同步给模块设置页。
 */
internal object UsageTracker {
    private const val PREF_DATES = "usageActiveDates"

    @Volatile
    private var lastRecordedDay = 0
    @Volatile
    private var cachedCsv: String? = null

    private fun todayInt(): Int {
        val cal = Calendar.getInstance()
        return cal.get(Calendar.YEAR) * 10000 +
            (cal.get(Calendar.MONTH) + 1) * 100 +
            cal.get(Calendar.DAY_OF_MONTH)
    }

    fun recordToday(ctx: Context?) {
        if (ctx == null) return
        val today = todayInt()
        if (today == lastRecordedDay) return
        synchronized(this) {
            if (today == lastRecordedDay) return
            val todayStr = "%08d".format(today)
            val prefs = ctx.getSharedPreferences(ConfigSpec.PREFS_NAME, Context.MODE_PRIVATE)
            val existing = cachedCsv ?: prefs.getString(PREF_DATES, "").orEmpty()
            val merged = SponsorPromptPolicy.mergeDates(existing, 0, todayStr)
            cachedCsv = merged.csv
            lastRecordedDay = today
            if (merged.csv != existing) {
                prefs.edit().putString(PREF_DATES, merged.csv).apply()
                L.i("活跃统计：已记录日期 $todayStr（宿主侧累计 ${merged.totalDays} 天）")
            }
        }
    }

    fun datesCsv(ctx: Context): String {
        cachedCsv?.let { return it }
        return synchronized(this) {
            cachedCsv ?: run {
                val raw = try {
                    ctx.getSharedPreferences(ConfigSpec.PREFS_NAME, Context.MODE_PRIVATE)
                        .getString(PREF_DATES, "").orEmpty()
                } catch (_: Throwable) {
                    ""
                }
                cachedCsv = raw
                raw
            }
        }
    }
}
