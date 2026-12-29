package io.github.doubaoa11y.ui

import android.content.Intent
import android.widget.LinearLayout
import io.github.doubaoa11y.ConfigSpec

/**
 * 上半屏手势设置页。
 */
object GesturePage {
    fun fill(a: SettingsActivity, root: LinearLayout) {
        a.addKeysNoHint(root, "upperGestureOn", "upperGestureMode")

        root.addView(a.heading("键盘上方工具栏"))
        a.addKeys(root, "toolbarRowOn")
        root.addView(a.button("自定义工具栏") {
            a.startActivity(Intent(a, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_PAGE, SettingsActivity.TOOLBAR_ROW))
        })

        root.addView(a.heading("手势操作与朗读"))
        a.addKeys(root, "fsAssociateCandidate")
        a.addKeysNoHint(root, "fsCursorExplainWord", "fsCursorExplainLetter", "fsBoundarySpeakMode")

        root.addView(a.heading("发送"))
        root.addView(a.button("发送关键词") {
            a.startActivity(Intent(a, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_PAGE, SettingsActivity.SEND_WORDS))
        })

        root.addView(a.heading("编辑菜单"))
        root.addView(a.button("自定义编辑菜单") {
            a.startActivity(Intent(a, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_PAGE, SettingsActivity.EDITOPTS))
        })

        root.addView(a.heading("操作手势"))
        root.addView(a.button("候选手势") {
            a.startActivity(Intent(a, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_PAGE, SettingsActivity.GESTURE_CANDIDATE))
        })
        root.addView(a.button("单指手势") {
            a.startActivity(Intent(a, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_PAGE, SettingsActivity.GESTURE_SINGLE))
        })
        root.addView(a.button("双指手势") {
            a.startActivity(Intent(a, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_PAGE, SettingsActivity.GESTURE_DOUBLE))
        })
        root.addView(a.button("折线手势") {
            a.startActivity(Intent(a, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_PAGE, SettingsActivity.GESTURE_COMPOUND))
        })
        root.addView(a.button("拖动手势") {
            a.startActivity(Intent(a, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_PAGE, SettingsActivity.GESTURE_DRAG))
        })

        root.addView(a.heading("按句移动光标"))
        root.addView(a.button("自定义分隔符号") {
            a.startActivity(Intent(a, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_PAGE, SettingsActivity.SENTENCE_SYMBOLS))
        })

        root.addView(a.button("重置所有设置") {
            android.app.AlertDialog.Builder(a).setTitle("重置所有设置")
                .setMessage("恢复手势、编辑菜单和按句移动光标的默认设置？")
                .setPositiveButton("恢复") { _, _ -> a.restoreGestureDefaults() }.setNegativeButton("取消", null).show()
        })
    }

    fun fillSingle(a: SettingsActivity, root: LinearLayout) {
        a.addKeysNoHint(
            root,
            *ConfigSpec.GESTURE_SLOTS.filter { it.first in 0..ConfigSpec.G_SINGLE_DOWN }
                .map { ConfigSpec.gestureKey(it.first) }.toTypedArray(),
        )
    }

    fun fillDouble(a: SettingsActivity, root: LinearLayout) {
        a.addKeysNoHint(
            root,
            *ConfigSpec.GESTURE_SLOTS.filter {
                it.first == ConfigSpec.G_DOUBLE_SINGLE_TAP || it.first in ConfigSpec.G_DOUBLE_TAP..ConfigSpec.G_DOUBLE_DOWN
            }
                .map { ConfigSpec.gestureKey(it.first) }.toTypedArray(),
        )
    }

    fun fillCandidate(a: SettingsActivity, root: LinearLayout) {
        root.addView(a.note("有候选词时只能触发以下手势，建议仅添加与候选有关的功能。"))
        root.addView(a.heading("单指手势"))
        a.addKeysNoHint(
            root,
            *ConfigSpec.GESTURE_SLOTS.filter { it.first in ConfigSpec.G_CAND_TAP..ConfigSpec.G_CAND_DOWN }
                .map { ConfigSpec.gestureKey(it.first) }.toTypedArray(),
        )
        root.addView(a.heading("单指拖动"))
        root.addView(a.note("单指拖动需在「拖动手势」中开启启用拖动手势"))
        a.addKeysNoHint(
            root,
            *ConfigSpec.GESTURE_SLOTS.filter { it.first in ConfigSpec.G_CAND_DRAG_LEFT..ConfigSpec.G_CAND_DRAG_DOWN }
                .map { ConfigSpec.gestureKey(it.first) }.toTypedArray(),
        )
    }

    fun fillCompound(a: SettingsActivity, root: LinearLayout) {
        root.addView(a.heading("往返手势"))
        a.addKeysNoHint(
            root,
            *ConfigSpec.GESTURE_SLOTS.filter { it.first in ConfigSpec.G_LEFT_RIGHT..ConfigSpec.G_DOWN_UP }
                .map { ConfigSpec.gestureKey(it.first) }.toTypedArray(),
        )
        root.addView(a.heading("拐角手势"))
        a.addKeysNoHint(
            root,
            *ConfigSpec.GESTURE_SLOTS.filter { it.first in ConfigSpec.G_UP_LEFT..ConfigSpec.G_RIGHT_DOWN }
                .map { ConfigSpec.gestureKey(it.first) }.toTypedArray(),
        )
    }

    fun fillDrag(a: SettingsActivity, root: LinearLayout) {
        a.addKeysNoHint(root, "fsDrag", "fsDragMs")
        root.addView(a.heading("单指拖动"))
        a.addKeysNoHint(
            root,
            *ConfigSpec.GESTURE_SLOTS.filter { it.first in ConfigSpec.G_DRAG_LEFT..ConfigSpec.G_DRAG_DOWN }
                .map { ConfigSpec.gestureKey(it.first) }.toTypedArray(),
        )
        root.addView(a.heading("双指拖动"))
        a.addKeysNoHint(
            root,
            *ConfigSpec.GESTURE_SLOTS.filter { it.first in ConfigSpec.G_DRAG2_LEFT..ConfigSpec.G_DRAG2_DOWN }
                .map { ConfigSpec.gestureKey(it.first) }.toTypedArray(),
        )
    }

    fun fillSentenceSymbols(a: SettingsActivity, root: LinearLayout) {
        val symbols = ConfigSpec.sentenceList(a.prefs.getString("sentenceSymbols", "")).toMutableList()
        fun save() {
            a.prefs.edit().putString("sentenceSymbols", "list:" + symbols.joinToString("")).apply()
            a.send(null)
            a.rebuild()
        }
        root.addView(a.note("根据下列标点符号分隔句子，长按已有标点可删除"))
        a.addList(
            root,
            symbols.map { if (it == "\n") "换行" else it },
            descriptions = symbols.map { if (it == "\n") "换行" else io.github.doubaoa11y.hook.Names.spoken(it) },
            onClick = {},
            onLongClick = { index ->
                val raw = symbols[index]
                val label = if (raw == "\n") "换行" else io.github.doubaoa11y.hook.Names.spoken(raw)
                android.app.AlertDialog.Builder(a)
                    .setTitle("删除“$label”？")
                    .setMessage("确定要移除分隔符号“$label”吗？")
                    .setPositiveButton("删除") { _, _ ->
                        symbols.removeAt(index)
                        save()
                    }
                    .setNegativeButton("取消", null)
                    .show()
                true
            },
        )
        root.addView(a.button("添加标点") {
            val input = android.widget.EditText(a).apply { hint = "输入一个标点或“换行”" }
            android.app.AlertDialog.Builder(a).setTitle("添加标点").setView(input)
                .setPositiveButton("添加") { _, _ ->
                    val symbol = input.text.toString().let { if (it == "换行") "\n" else it }
                    if (symbol.length == 1 && symbol !in symbols && (symbol == "\n" || Regex("\\p{P}").matches(symbol))) {
                        symbols.add(symbol)
                        save()
                    } else a.toast("请输入一个尚未添加的标点或换行")
                }.setNegativeButton("取消", null).show()
        })
        root.addView(a.button("恢复默认") {
            android.app.AlertDialog.Builder(a)
                .setTitle("恢复默认")
                .setMessage("确定要重置按句移动光标的分隔符号列表吗？")
                .setPositiveButton("恢复") { _, _ ->
                    a.prefs.edit().remove("sentenceSymbols").apply()
                    a.send(null)
                    a.rebuild()
                    a.toast("分隔符号已恢复默认")
                }
                .setNegativeButton("取消", null)
                .show()
        })
    }
}
