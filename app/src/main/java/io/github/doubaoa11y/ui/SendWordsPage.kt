package io.github.doubaoa11y.ui

import android.app.AlertDialog
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import io.github.doubaoa11y.hook.SendWordsPolicy

/**
 * “发送关键词”页（复合版 ours.2）：执行发送/发送并收起时，若编辑框没有
 * 明确的发送动作，按词表顺序请天坦读屏代点同名按钮（发送/评论/发表…）。
 * 顺序即优先顺序，排前的先试。每行「第 N 位，词」＋上移/下移/改/删除
 * 四按钮（读屏名带词）；底部添加关键词、恢复默认。至少留一个词。
 * 保存走通用管线：写 prefs 的 sendWords 存串＋广播全量配置，备份自动捎带。
 */
object SendWordsPage {

    private fun currentWords(a: SettingsActivity): List<String> =
        SendWordsPolicy.parse(a.prefs.getString(SendWordsPolicy.SP_KEY, ""))

    private fun save(a: SettingsActivity, words: List<String>) {
        a.prefs.edit()
            .putString(SendWordsPolicy.SP_KEY, SendWordsPolicy.serialize(words))
            .apply()
        a.send(null)
    }

    fun fill(a: SettingsActivity, root: LinearLayout) {
        val words = currentWords(a)
        root.addView(
            a.note(
                "执行发送时按下面的顺序找同名按钮点，排前的先试。" +
                    "聊天框有发送动作时直接发送，不用关键词；评论、发表这类按钮靠关键词。"
            )
        )
        words.forEachIndexed { index, word ->
            val row = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(TextView(a).apply {
                text = "第 ${index + 1} 位，$word"
                textSize = 18f
                isFocusable = true
                setPadding(0, a.pad / 2, a.pad / 2, a.pad / 2)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(a.button("上移") {
                if (index == 0) {
                    a.toast("已经是第一个了")
                } else {
                    save(a, SendWordsPolicy.move(words, index, index - 1))
                    a.rebuild()
                    a.toast("已上移$word")
                }
            }.apply { contentDescription = "上移$word" })
            row.addView(a.button("下移") {
                if (index == words.lastIndex) {
                    a.toast("已经是最后一个了")
                } else {
                    save(a, SendWordsPolicy.move(words, index, index + 1))
                    a.rebuild()
                    a.toast("已下移$word")
                }
            }.apply { contentDescription = "下移$word" })
            row.addView(a.button("改") {
                promptWord(a, "改关键词", word) { raw ->
                    when (val check = SendWordsPolicy.checkWord(raw)) {
                        is SendWordsPolicy.Check.Err -> a.toast(check.msg)
                        is SendWordsPolicy.Check.Ok -> when (
                            val r = SendWordsPolicy.rename(words, word, check.word)
                        ) {
                            is SendWordsPolicy.Rename.Renamed -> {
                                save(a, r.words); a.rebuild(); a.toast("已改成${check.word}")
                            }
                            is SendWordsPolicy.Rename.Duplicate -> a.toast("已经有「${r.word}」了")
                            SendWordsPolicy.Rename.Unchanged -> a.toast("没改动")
                            SendWordsPolicy.Rename.NotFound -> a.toast("找不到这个词")
                        }
                    }
                }
            }.apply { contentDescription = "改$word" })
            row.addView(a.button("删除") {
                when (val r = SendWordsPolicy.remove(words, word)) {
                    is SendWordsPolicy.Remove.Removed -> {
                        save(a, r.words); a.rebuild(); a.toast("已删除$word")
                    }
                    SendWordsPolicy.Remove.RefuseLastWord -> a.toast("至少留一个关键词")
                    SendWordsPolicy.Remove.NotFound -> a.toast("找不到这个词")
                }
            }.apply { contentDescription = "删除$word" })
            root.addView(row)
        }
        root.addView(a.button("添加关键词") {
            promptWord(a, "添加关键词", "") { raw ->
                when (val check = SendWordsPolicy.checkWord(raw)) {
                    is SendWordsPolicy.Check.Err -> a.toast(check.msg)
                    is SendWordsPolicy.Check.Ok -> when (
                        val r = SendWordsPolicy.add(words, check.word)
                    ) {
                        is SendWordsPolicy.Add.Added -> {
                            save(a, r.words); a.rebuild(); a.toast("已添加${check.word}")
                        }
                        is SendWordsPolicy.Add.AlreadyExists -> a.toast("已经有「${r.word}」了")
                    }
                }
            }
        })
        root.addView(a.button("恢复默认关键词") {
            a.prefs.edit().remove(SendWordsPolicy.SP_KEY).apply()
            a.send(null)
            a.rebuild()
            a.toast("发送关键词已恢复默认")
        })
    }

    private fun promptWord(
        a: SettingsActivity,
        title: String,
        initial: String,
        onOk: (String) -> Unit,
    ) {
        val input = EditText(a).apply {
            setSingleLine()
            setText(initial)
            hint = "按钮上的文字，如：发送"
            selectAll()
        }
        AlertDialog.Builder(a)
            .setTitle(title)
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ -> onOk(input.text.toString()) }
            .show()
    }
}
