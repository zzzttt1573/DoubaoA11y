package io.github.doubaoa11y.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import io.github.doubaoa11y.ConfigSpec
import io.github.doubaoa11y.LayoutItem
import io.github.doubaoa11y.LayoutPreset
import io.github.doubaoa11y.LayoutPresetSession
import io.github.doubaoa11y.SettingsProvider

internal class LayoutPresetDialog(private val a: SettingsActivity, private val session: LayoutPresetSession) {
    private var version = 0L
    private var needsCheck = false
    private var token: String? = null
    private var applying = false
    private var dialog: AlertDialog? = null
    private var deferredResult: String? = null
    private val main = Handler(Looper.getMainLooper())

    private fun ready(defaults: Int, known: Int = LayoutPreset.ALL, showingOwnDialog: Boolean = false) = LayoutPreset.mayOffer(
        known, defaults, version > 0L && a.currentPage == SettingsActivity.HOME &&
            !a.isDestroyed && !a.isFinishing && a.prefs.getBoolean("moduleOn", true),
        Disclaimer.agreed(a), Updater.showing(a) || (!showingOwnDialog && !a.hasWindowFocus()),
        a.prefs.getBoolean(LayoutPreset.NEVER, false), session.shown && !showingOwnDialog
    )

    private fun toolbarMatches(recommended: Boolean): Boolean {
        val keys = if (recommended) LayoutPreset.toolbarKeys else emptySet()
        val order = if (recommended) LayoutPreset.toolbarOrder.joinToString(",") else ""
        return ConfigSpec.TOOLBAR_TOGGLE_KEYS.all { a.prefs.getBoolean(it, false) == (it in keys) } &&
            a.prefs.getString("toolbarCustomOrder", "") == order
    }

    fun invalidate() {
        version = 0
        needsCheck = false
        if (!applying) cancelRequest()
        dialog?.dismiss()
        dialog = null
    }

    fun connected(versionCode: Long) {
        version = versionCode
        needsCheck = true
        onFocus()
    }

    fun onFocus() {
        if (!a.hasWindowFocus() || a.isFinishing || a.isDestroyed) return
        deferredResult?.let {
            deferredResult = null
            AlertDialog.Builder(a).setTitle("布局更改结果").setMessage(it).setPositiveButton("知道了", null).show()
            return
        }
        if (!needsCheck || token != null || !ready(LayoutPreset.ALL)) return
        needsCheck = false
        request(0) { reply ->
            val defaults = reply?.getInt(LayoutPreset.DEFAULTS, -1) ?: -1
            if (ready(defaults, reply?.getInt(LayoutPreset.KNOWN, -1) ?: -1)) show()
            else if (defaults == LayoutPreset.ALL && !a.hasWindowFocus()) needsCheck = true
        }
    }

    private fun show() {
        val content = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(a.pad, a.pad, a.pad, 0)
        }
        content.addView(a.note("检测到豆包输入法目前还是默认布局，无障碍体验不佳，是否一键更改为作者推荐布局？"))
        fun box(label: String, checked: Boolean) = CheckBox(a).apply {
            text = label
            isChecked = checked
            content.addView(this)
        }
        val boxes = LayoutItem.entries.associateWith { box(it.label, true) }
        val never = box("不再提示", false)
        fun remember() {
            if (never.isChecked) a.prefs.edit().putBoolean(LayoutPreset.NEVER, true).apply()
        }
        val prompt = AlertDialog.Builder(a).setTitle("推荐优化豆包输入法布局")
            .setView(ScrollView(a).apply { addView(content) })
            .setNegativeButton("暂不更改") { _, _ -> remember() }
            .setOnCancelListener { remember() }
            .setPositiveButton("应用更改") { _, _ ->
                remember()
                val mask = boxes.filterValues { it.isChecked }.keys.sumOf { it.bit }
                when {
                    mask == 0 -> a.toast("没有选择要更改的项目。")
                    else -> request(mask) { result -> report(resultText(mask, result)) }
                }
            }.create()
        prompt.setOnDismissListener { if (dialog === prompt) dialog = null }
        prompt.show()
        dialog = prompt
        session.markShown()
    }

    private fun resultText(mask: Int, reply: Bundle?): String {
        if (reply == null) return "没有收到豆包的有效回执，无法确认哪些更改已生效。请打开豆包设置核对。"
        if (!reply.containsKey(LayoutPreset.DONE)) return "豆包的版本、布局或连接状态已改变，本次没有更改。"
        var done = reply.getInt(LayoutPreset.DONE) and mask
        if (done and LayoutItem.TOOLBAR.bit != 0 && !toolbarMatches(recommended = true)) {
            done = done and LayoutItem.TOOLBAR.bit.inv()
        }
        fun names(bits: Int) = LayoutItem.entries.filter { it.bit and bits != 0 }.joinToString("、") { it.shortName }
        return listOfNotNull(
            if (done != 0) "已生效：${names(done)}。" else null,
            if (done != mask) "未能确认：${names(mask xor done)}。请在豆包设置中核对。若五项仍是默认布局，可重新打开模块再试。" else null
        ).joinToString("\n")
    }

    private fun report(message: String) {
        deferredResult = message
        onFocus()
    }

    private fun request(mask: Int, callback: (Bundle?) -> Unit) {
        val id = SettingsProvider.issueLayoutRequest(mask)
        token = id
        applying = mask != 0
        val until = SystemClock.elapsedRealtime() + LayoutPreset.TIMEOUT
        fun finish(reply: Bundle?) {
            if (token != id) return
            cancelRequest()
            applying = false
            if (!a.isFinishing && !a.isDestroyed) callback(reply)
        }
        main.postDelayed({ finish(null) }, LayoutPreset.TIMEOUT)
        try {
            val cmd = if (applying) ConfigSpec.CMD_LAYOUT_PRESET_APPLY else ConfigSpec.CMD_LAYOUT_PRESET_CHECK
            val intent = Intent(ConfigSpec.ACTION_CONFIG).setPackage(ConfigSpec.TARGET_PACKAGE)
                .putExtra(ConfigSpec.EXTRA_CMD, cmd).putExtra(LayoutPreset.TOKEN, id)
                .putExtra("layoutPresetUntil", until)
                .putExtra("moduleVersion", ConfigSpec.MODULE_VERSION_CODE).putExtra("doubaoVersion", version)
            a.applicationContext.sendOrderedBroadcast(intent, null, object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    val reply = runCatching { getResultExtras(false)?.takeIf {
                        resultCode == Activity.RESULT_OK && it.getString(LayoutPreset.TOKEN) == id &&
                            it.getInt("moduleVersion", -1) == ConfigSpec.MODULE_VERSION_CODE &&
                            SystemClock.elapsedRealtime() < until
                    } }.getOrNull()
                    finish(reply)
                }
            }, main, Activity.RESULT_CANCELED, null, null)
        } catch (_: RuntimeException) {
            finish(null)
        }
    }

    private fun cancelRequest() {
        SettingsProvider.cancelLayoutRequest(token)
        token = null
        main.removeCallbacksAndMessages(null)
    }

    fun detach() {
        cancelRequest()
        invalidate()
    }
}
