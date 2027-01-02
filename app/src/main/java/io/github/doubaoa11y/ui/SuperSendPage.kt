package io.github.doubaoa11y.ui

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.EditText
import android.widget.LinearLayout
import io.github.doubaoa11y.AssistAccessibilityService
import io.github.doubaoa11y.SuperSendRule

/**
 * 「超级功能」一级总控页 & 「超级发送」设置页：
 * - 超级功能页：集中管理模块无障碍服务状态；服务正常时不显示跳转按钮，直接呈现功能列表；
 * - 超级发送页：仅保留「启用超级发送」开关与白名单发送提示词（直接平铺在当前页下方）。
 */
object SuperSendPage {
    private const val KEY_WORDS = "superSendWords"

    /** 二级页：超级功能（首页一级入口） */
    fun fillHub(a: SettingsActivity, root: LinearLayout) {
        val state = AssistAccessibilityService.inspectState(a)
        if (state == AssistAccessibilityService.ServiceState.READY) {
            root.addView(a.info("无障碍服务：已开启"))
        } else {
            val guide = if (state == AssistAccessibilityService.ServiceState.NOT_CONNECTED) {
                "以下功能需要开启无障碍服务才能使用，当前服务未连接，请点击下方按钮前往无障碍设置，关闭本模块的无障碍服务后重新开启。"
            } else {
                "以下功能需要开启无障碍服务才能使用，请点击下方按钮前往无障碍设置，找到本模块的无障碍服务并开启。"
            }
            root.addView(a.info(guide))
            if (Build.VERSION.SDK_INT >= 33) {
                root.addView(a.note("Android 13 及以上系统出于安全限制，手动安装的应用默认无法直接开启无障碍服务。若开启时提示受限，请点击下方「允许受限设置」进入应用信息页，在右上角菜单或页面底部打开「允许受限设置」，再返回开启无障碍。"))
            }
            root.addView(a.button("前往无障碍设置") {
                openIntent(
                    a,
                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
                    "无法自动打开无障碍设置，请手动前往系统无障碍开启「豆包输入法无障碍辅助」",
                )
            })
            if (Build.VERSION.SDK_INT >= 33) {
                root.addView(a.button("允许受限设置") {
                    openIntent(
                        a,
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${a.packageName}")),
                        "无法打开应用信息页，请手动在系统应用管理中允许受限设置",
                    )
                })
            }
        }

        root.addView(a.heading("功能"))
        root.addView(a.entry(SettingsActivity.SUPER_SEND))
    }

    /** 三级页：超级发送 */
    fun fill(a: SettingsActivity, root: LinearLayout) {
        a.addKeys(root, "superSendFallback")

        root.addView(a.heading("发送提示词"))
        root.addView(a.note("点击可编辑、调整顺序或删除，越靠前越优先"))

        val keywords = SuperSendRule.parseKeywords(a.prefs.getString(KEY_WORDS, "")).toMutableList()
        fun saveKeywords(list: List<String>) {
            a.prefs.edit().putString(KEY_WORDS, SuperSendRule.encodeKeywords(list)).apply()
            a.send(null)
            a.rebuild()
        }

        a.addList(
            root,
            keywords.mapIndexed { index, word -> "${index + 1}. $word" },
            onClick = { index ->
                val current = keywords[index]
                val actions = ArrayList<Pair<String, () -> Unit>>(4)
                actions.add("编辑" to {
                    showEditDialog(a, "编辑提示词", current, "输入按钮文字，如：发送") { newText ->
                        val cleaned = newText.trim()
                        if (cleaned.isEmpty()) {
                            a.toast("提示词不能为空")
                        } else {
                            keywords[index] = cleaned
                            saveKeywords(keywords)
                        }
                    }
                })
                if (index > 0) {
                    actions.add("上移" to {
                        val item = keywords.removeAt(index)
                        keywords.add(index - 1, item)
                        saveKeywords(keywords)
                    })
                }
                if (index < keywords.lastIndex) {
                    actions.add("下移" to {
                        val item = keywords.removeAt(index)
                        keywords.add(index + 1, item)
                        saveKeywords(keywords)
                    })
                }
                actions.add("删除" to {
                    if (keywords.size <= 1) {
                        a.toast("至少保留一个提示词")
                    } else {
                        AlertDialog.Builder(a)
                            .setTitle("删除“$current”？")
                            .setPositiveButton("删除") { _, _ ->
                                keywords.removeAt(index)
                                saveKeywords(keywords)
                            }
                            .setNegativeButton("取消", null)
                            .show()
                    }
                })
                AlertDialog.Builder(a)
                    .setTitle("${index + 1}. $current")
                    .setItems(actions.map { it.first }.toTypedArray()) { _, which ->
                        actions[which].second.invoke()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            },
        )
        root.addView(a.button("添加提示词") {
            showEditDialog(a, "添加提示词", "", "可输入一个或多个（逗号或换行隔开）") { raw ->
                val added = raw.split(Regex("[\\r\\n,，;；]+"))
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && it !in keywords }
                if (added.isEmpty()) {
                    a.toast("未新增有效提示词")
                } else {
                    keywords.addAll(added)
                    saveKeywords(keywords)
                }
            }
        })
        root.addView(a.button("恢复默认") {
            AlertDialog.Builder(a)
                .setTitle("恢复默认")
                .setMessage("确定要将发送提示词恢复为默认列表吗？")
                .setPositiveButton("恢复") { _, _ ->
                    a.prefs.edit().remove(KEY_WORDS).apply()
                    a.send(null)
                    a.rebuild()
                    a.toast("已恢复默认")
                }
                .setNegativeButton("取消", null)
                .show()
        })
    }

    private fun showEditDialog(
        a: SettingsActivity,
        title: String,
        initial: String,
        hint: String,
        onSave: (String) -> Unit,
    ) {
        val input = EditText(a).apply {
            setText(initial)
            setSelection(initial.length)
            this.hint = hint
        }
        AlertDialog.Builder(a)
            .setTitle(title)
            .setView(input)
            .setPositiveButton("保存") { _, _ -> onSave(input.text.toString()) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun openIntent(a: SettingsActivity, intent: Intent, failMsg: String) {
        try {
            a.startActivity(intent)
        } catch (_: Throwable) {
            a.toast(failMsg)
        }
    }
}
