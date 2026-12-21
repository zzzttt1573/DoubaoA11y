package io.github.doubaoa11y.ui

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.os.Build
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.doubaoa11y.ConfigSpec
import org.json.JSONObject

/**
 * 更新日志页：从本地内置资源 assets/changelog.json 离线读取历次 GitHub Release 更新日志，
 * 列表展示全部版本，点击后按标题和条目分块展示，方便读屏逐条浏览。
 */
object ChangelogPage {
    private const val ASSET_FILE = "changelog.json"

    data class Entry(
        val version: String,
        val tag: String,
        val name: String,
        val date: String,
        val body: String,
    )

    data class Block(
        val text: String,
        val heading: Boolean,
    )

    fun fill(a: SettingsActivity, root: LinearLayout) {
        val entries = loadLocal(a)
        if (entries.isEmpty()) {
            root.addView(a.note("暂无本地更新日志。"))
            return
        }
        root.addView(a.note("当前版本 ${ConfigSpec.MODULE_VERSION_NAME}，共收录 ${entries.size} 个版本的更新日志，点击任意版本查看详情。"))
        val labels = entries.map { entry ->
            val currentTag = if (entry.version == ConfigSpec.MODULE_VERSION_NAME) "（当前版本）" else ""
            if (entry.date.isNotEmpty()) "v${entry.version}$currentTag · ${entry.date}"
            else "v${entry.version}$currentTag"
        }
        val descriptions = entries.map { entry ->
            buildString {
                append("版本 ${entry.version}")
                if (entry.version == ConfigSpec.MODULE_VERSION_NAME) append("，当前版本")
                if (entry.date.isNotEmpty()) append("，发布日期 ${entry.date}")
            }
        }
        a.addList(
            root,
            labels,
            descriptions = descriptions,
            onClick = { idx -> showDetail(a, entries[idx]) },
        )
    }

    private fun loadLocal(a: SettingsActivity): List<Entry> = runCatching {
        val raw = a.assets.open(ASSET_FILE).bufferedReader(Charsets.UTF_8).use { it.readText() }
        parseJson(raw)
    }.getOrDefault(emptyList())

    internal fun parseJson(raw: String): List<Entry> {
        val root = JSONObject(raw.removePrefix("\uFEFF"))
        val arr = root.optJSONArray("releases") ?: return emptyList()
        val out = ArrayList<Entry>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val tag = obj.optString("tag", "").trim()
            val version = obj.optString("version", "").trim().ifEmpty { tag.removePrefix("v").removePrefix("V") }
            if (version.isEmpty()) continue
            val name = obj.optString("name", "").trim().ifEmpty { "v$version" }
            val date = obj.optString("date", "").trim()
            val body = obj.optString("body", "").trim()
            out.add(Entry(version, tag.ifEmpty { "v$version" }, name, date, body))
        }
        return out
    }

    private val mdLink = Regex("""\[([^\]\n]+)\]\([^)\n]+\)""")
    private val mdHeading = Regex("""^#{1,6}\s+(.+)$""")
    private val mdRule = Regex("""^\s*[-*_]{3,}\s*$""")
    private val mdBullet = Regex("""^(\s*)[-*+]\s+(.+)$""")
    private val mdQuote = Regex("""^\s*>\s?(.*)$""")

    /** 将 Markdown 整理为适合读屏逐条朗读的纯文本块，去掉星号/反引号/井号等噪音符号。 */
    internal fun formatBlocks(body: String): List<Block> {
        val blocks = ArrayList<Block>()
        val normalized = body.replace("\r\n", "\n").replace('\r', '\n')
        for (rawLine in normalized.split('\n')) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || mdRule.matches(trimmed)) continue
            val headingMatch = mdHeading.matchEntire(trimmed)
            if (headingMatch != null) {
                val clean = stripInlineMarkdown(headingMatch.groupValues[1]).trim()
                if (clean.isNotEmpty()) blocks.add(Block(clean, heading = true))
                continue
            }
            val quoteMatch = mdQuote.matchEntire(trimmed)
            if (quoteMatch != null) {
                val clean = stripInlineMarkdown(quoteMatch.groupValues[1]).trim()
                if (clean.isNotEmpty()) blocks.add(Block(clean, heading = false))
                continue
            }
            val bulletMatch = mdBullet.matchEntire(rawLine)
            if (bulletMatch != null) {
                val indent = if (bulletMatch.groupValues[1].length >= 2) "  " else ""
                val clean = stripInlineMarkdown(bulletMatch.groupValues[2]).trim()
                if (clean.isNotEmpty()) blocks.add(Block("$indent• $clean", heading = false))
                continue
            }
            val clean = stripInlineMarkdown(trimmed).trim()
            if (clean.isNotEmpty()) blocks.add(Block(clean, heading = false))
        }
        return blocks
    }

    private fun stripInlineMarkdown(s: String): String = s
        .replace(mdLink, "$1")
        .replace("**", "")
        .replace("__", "")
        .replace("`", "")

    private fun showDetail(a: SettingsActivity, entry: Entry) {
        val blocks = formatBlocks(entry.body)
        val box = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(a.pad, a.pad / 2, a.pad, a.pad / 2)
        }
        if (entry.date.isNotEmpty()) {
            box.addView(TextView(a).apply {
                text = "发布日期：${entry.date}"
                textSize = 14f
                isFocusable = true
                setPadding(0, 0, 0, a.pad / 2)
            })
        }
        if (blocks.isEmpty()) {
            box.addView(a.note("该版本暂无详细更新说明。"))
        } else {
            for (block in blocks) {
                box.addView(TextView(a).apply {
                    text = block.text
                    textSize = if (block.heading) 17f else 15f
                    if (block.heading) {
                        setTypeface(typeface, Typeface.BOLD)
                        if (Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
                        setPadding(0, a.pad / 2, 0, a.pad / 4)
                    } else {
                        setPadding(0, a.pad / 8, 0, a.pad / 4)
                    }
                    isFocusable = true
                    setLineSpacing(0f, 1.15f)
                })
            }
        }
        val plainAll = buildString {
            append("v${entry.version}")
            if (entry.date.isNotEmpty()) append("（${entry.date}）")
            if (blocks.isNotEmpty()) {
                append("\n\n")
                append(blocks.joinToString("\n") { it.text })
            }
        }
        AlertDialog.Builder(a)
            .setTitle("v${entry.version} 更新日志")
            .setView(ScrollView(a).apply { addView(box) })
            .setNeutralButton("复制") { _, _ ->
                runCatching {
                    val cm = a.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("更新日志", plainAll))
                    a.toast("已复制 v${entry.version} 更新日志")
                }
            }
            .setPositiveButton("关闭", null)
            .show()
    }
}
