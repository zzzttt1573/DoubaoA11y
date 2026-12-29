package io.github.doubaoa11y.ui

import android.content.Intent
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import io.github.doubaoa11y.ConfigSpec

/**
 * “自定义工具栏”页（复合版段3）：键盘上方整行工具栏的工具表，
 * 现有功能 76 项全集随意替换、调整顺序。
 * 每项一行「第 N 位，标签」＋上移/下移/移除三按钮（按钮读屏名带
 * 工具名）；「添加工具」进子页列未上行功能，点选加到末尾自动返回。
 * 保存走通用管线：写 prefs 的 toolbarTools 存串＋广播全量配置，
 * 豆包进程收到即同步整行。至少留一项。
 */
object ToolbarRowPage {

    private fun currentKeys(a: SettingsActivity): List<String> =
        ConfigSpec.parseToolbarToolKeys(a.prefs.getString("toolbarTools", ""))

    private fun save(a: SettingsActivity, keys: List<String>) {
        a.prefs.edit()
            .putString("toolbarTools", ConfigSpec.serializeToolbarToolKeys(keys))
            .apply()
        a.send(null)
    }

    fun fill(a: SettingsActivity, root: LinearLayout) {
        val keys = currentKeys(a)
        root.addView(a.note("键盘上方整行的工具，从左到右排列；切换上半屏模式的按钮固定在最右边。开关在上一页「键盘上方工具栏」，关着也能先配好。"))
        keys.forEachIndexed { index, key ->
            val label = ConfigSpec.toolbarToolSpec(key)?.label ?: key
            val row = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            row.addView(TextView(a).apply {
                text = "第 ${index + 1} 位，$label"
                textSize = 18f
                isFocusable = true
                setPadding(0, a.pad / 2, a.pad / 2, a.pad / 2)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(a.button("上移") {
                if (index == 0) {
                    a.toast("已经是第一个了")
                } else {
                    save(a, ConfigSpec.moveToolbarToolKey(keys, index, index - 1))
                    a.rebuild()
                    a.toast("已上移$label")
                }
            }.apply { contentDescription = "上移$label" })
            row.addView(a.button("下移") {
                if (index == keys.lastIndex) {
                    a.toast("已经是最后一个了")
                } else {
                    save(a, ConfigSpec.moveToolbarToolKey(keys, index, index + 1))
                    a.rebuild()
                    a.toast("已下移$label")
                }
            }.apply { contentDescription = "下移$label" })
            row.addView(a.button("移除") {
                if (keys.size <= 1) {
                    a.toast("至少留一个工具")
                } else {
                    save(a, ConfigSpec.withToolbarToolKey(keys, key, false))
                    a.rebuild()
                    a.toast("已移除$label")
                }
            }.apply { contentDescription = "移除$label" })
            root.addView(row)
        }
        root.addView(a.button("添加工具") {
            a.startActivity(
                Intent(a, SettingsActivity::class.java)
                    .putExtra(SettingsActivity.EXTRA_PAGE, SettingsActivity.TOOLBAR_ROW_ADD)
            )
        })
        root.addView(a.button("恢复默认工具") {
            a.prefs.edit().remove("toolbarTools").apply()
            a.send(null)
            a.rebuild()
            a.toast("工具栏已恢复默认")
        })
    }

    /** 添加子页：列还没上行的功能，点选加到末尾并自动返回 */
    fun fillAdd(a: SettingsActivity, root: LinearLayout) {
        val keys = currentKeys(a)
        val candidates = ConfigSpec.TOOLBAR_ROW_TOOLS.filter { it.key !in keys }
        if (candidates.isEmpty()) {
            root.addView(a.note("全部功能都已经在工具栏上了"))
            return
        }
        root.addView(a.note("点一个功能，把它加到工具栏末尾"))
        a.addList(
            root,
            candidates.map { it.label },
            onClick = { index ->
                val spec = candidates[index]
                save(a, ConfigSpec.withToolbarToolKey(keys, spec.key, true))
                a.toast("已添加${spec.label}")
                a.finish()
            },
        )
    }
}
