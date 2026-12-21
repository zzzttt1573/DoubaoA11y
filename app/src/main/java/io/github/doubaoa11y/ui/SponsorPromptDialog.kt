package io.github.doubaoa11y.ui

import android.app.AlertDialog
import android.content.Intent
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.doubaoa11y.ModuleOpenSession
import io.github.doubaoa11y.SponsorPromptPolicy

/**
 * 首页温和赞赏提示弹窗：
 * - 严格让位于使用须知、异常状态弹窗、检查更新弹窗与推荐豆包布局弹窗；
 * - 满足活跃使用天数（3/7/15/30 天）或打开模块次数（10/50/100/150/200 次）里程碑时轻弹一次；
 * - 勾选“不再提示”后永久不再打扰；未勾选时在下一里程碑再温和提示。
 */
internal class SponsorPromptDialog(
    private val a: SettingsActivity,
    private val session: ModuleOpenSession,
    private val isOtherBusy: () -> Boolean,
) {
    private var homeNormal = false
    private var dialog: AlertDialog? = null

    fun invalidate() {
        homeNormal = false
        runCatching { dialog?.dismiss() }
        dialog = null
    }

    fun onNormalHome() {
        homeNormal = true
        tryShow()
    }

    fun tryShow() {
        if (!homeNormal || a.currentPage != SettingsActivity.HOME || a.isFinishing || a.isDestroyed) return
        if (!a.hasWindowFocus() || dialog?.isShowing == true) return
        val prefs = a.prefs
        val state = SponsorPromptPolicy.State(
            activeDays = prefs.getInt(SponsorPromptPolicy.PREF_ACTIVE_DAYS, 0),
            openCount = prefs.getInt(SponsorPromptPolicy.PREF_OPEN_COUNT, 0),
            lastPromptedDay = prefs.getInt(SponsorPromptPolicy.PREF_LAST_DAY_MILESTONE, 0),
            lastPromptedOpen = prefs.getInt(SponsorPromptPolicy.PREF_LAST_OPEN_MILESTONE, 0),
        )
        val gates = SponsorPromptPolicy.Gates(
            normalHome = homeNormal && prefs.getBoolean("moduleOn", true),
            agreed = Disclaimer.agreed(a),
            busy = Updater.showing(a) || isOtherBusy(),
            never = prefs.getBoolean(SponsorPromptPolicy.PREF_NEVER, false),
            shownThisSession = session.sponsorPromptShown,
        )
        val prompt = SponsorPromptPolicy.decide(state, gates) ?: return
        prefs.edit()
            .putInt(SponsorPromptPolicy.PREF_LAST_DAY_MILESTONE, prompt.nextPromptedDay)
            .putInt(SponsorPromptPolicy.PREF_LAST_OPEN_MILESTONE, prompt.nextPromptedOpen)
            .apply()
        session.markSponsorPromptShown()
        val content = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(a.pad, a.pad, a.pad, 0)
        }
        content.addView(TextView(a).apply {
            text = prompt.message()
            textSize = 15f
            isFocusable = true
            setLineSpacing(0f, 1.15f)
            setPadding(0, 0, 0, a.pad / 2)
        })
        val never = CheckBox(a).apply {
            text = "不再提示"
            isChecked = false
            content.addView(this)
        }
        fun remember() {
            if (never.isChecked) prefs.edit().putBoolean(SponsorPromptPolicy.PREF_NEVER, true).apply()
        }
        val d = AlertDialog.Builder(a)
            .setTitle(prompt.title())
            .setView(ScrollView(a).apply { addView(content) })
            .setNegativeButton("以后再说") { _, _ -> remember() }
            .setOnCancelListener { remember() }
            .setPositiveButton("去赞赏支持") { _, _ ->
                remember()
                a.startActivity(
                    Intent(a, SettingsActivity::class.java)
                        .putExtra(SettingsActivity.EXTRA_PAGE, SettingsActivity.SPONSOR)
                )
            }
            .create()
        d.setOnDismissListener { if (dialog === d) dialog = null }
        d.show()
        dialog = d
    }

    fun detach() {
        invalidate()
    }
}
