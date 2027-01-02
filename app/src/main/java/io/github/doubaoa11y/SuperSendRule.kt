package io.github.doubaoa11y

import android.graphics.Rect
import kotlin.math.hypot

/**
 * 超级发送白名单提示词解析与候选控件匹配打分（纯逻辑，无 Xposed 依赖，设置页与辅助服务共用）。
 */
object SuperSendRule {
    val DEFAULT_KEYWORDS: List<String> = listOf(
        "发送",
        "评论",
        "搜索",
        "发表",
        "发布",
        "发表评论",
        "回复",
        "留言",
        "提交",
        "发送消息",
    )

    private const val MAX_LABEL_LEN = 16
    private val SPLIT_REGEX = Regex("[\\r\\n,，;；]+")
    private val TRAILING_COUNT_REGEX = Regex("[\\s]*[(（\\[]\\s*\\d+\\+?\\s*[)）\\]]$")

    fun parseKeywords(raw: String?): List<String> {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return DEFAULT_KEYWORDS
        val parsed = text.split(SPLIT_REGEX)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        return parsed.ifEmpty { DEFAULT_KEYWORDS }
    }

    fun encodeKeywords(items: List<String>): String {
        val cleaned = items.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        return if (cleaned.isEmpty()) "" else cleaned.joinToString("\n")
    }

    data class Match(
        /** 0 = 原文精确命中，1 = 去除尾部计数（如“发送(3)”）后精确命中 */
        val tier: Int,
        /** 命中提示词在用户白名单中的优先级下标（越小越优先） */
        val keywordIndex: Int,
        /** 实际命中的按钮短标签 */
        val matchedLabel: String,
    )

    /**
     * 纯白名单匹配：
     * - 仅匹配白名单中的提示词（忽略首尾空白与大小写，兼容尾部括号计数如“发送(3)”），
     *   天然不会误点“发送验证码”“重新发送”“发送位置”等非白名单按钮，也不误点长消息气泡。
     */
    fun matchLabel(rawLabel: String?, keywords: List<String>): Match? {
        val label = rawLabel?.trim().orEmpty()
        if (label.isEmpty() || label.length > MAX_LABEL_LEN) return null

        for (i in keywords.indices) {
            val kw = keywords[i]
            if (kw.isNotEmpty() && label.equals(kw, ignoreCase = true)) {
                return Match(tier = 0, keywordIndex = i, matchedLabel = label)
            }
        }
        val stripped = TRAILING_COUNT_REGEX.replace(label, "").trim()
        if (stripped.isNotEmpty() && stripped != label) {
            for (i in keywords.indices) {
                val kw = keywords[i]
                if (kw.isNotEmpty() && stripped.equals(kw, ignoreCase = true)) {
                    return Match(tier = 1, keywordIndex = i, matchedLabel = label)
                }
            }
        }
        return null
    }

    /**
     * 计算候选按钮与焦点输入框的综合邻近代价（越小越优）。
     * 与输入框处于同一水平带且位于其右侧的按钮享有强加权优势（典型聊天框/评论框发送键位置）。
     */
    fun proximityScore(candidateBounds: Rect, editorBounds: Rect?): Long {
        if (editorBounds == null || editorBounds.isEmpty || candidateBounds.isEmpty) return 0L
        val dx = (candidateBounds.centerX() - editorBounds.centerX()).toDouble()
        val dy = (candidateBounds.centerY() - editorBounds.centerY()).toDouble()
        val dist = hypot(dx, dy)
        val bandTolerance = maxOf(editorBounds.height(), 48)
        val sameBand = candidateBounds.top <= editorBounds.bottom + bandTolerance &&
            candidateBounds.bottom >= editorBounds.top - bandTolerance
        val rightOfEditor = candidateBounds.centerX() >= editorBounds.centerX()
        val factor = when {
            sameBand && rightOfEditor -> 0.25
            sameBand -> 0.55
            else -> 1.0
        }
        return (dist * factor).toLong()
    }

    /** 判断候选 A 是否严格优于候选 B */
    fun isBetter(
        matchA: Match,
        distA: Long,
        matchB: Match,
        distB: Long,
    ): Boolean {
        if (matchA.tier != matchB.tier) return matchA.tier < matchB.tier
        if (matchA.keywordIndex != matchB.keywordIndex) return matchA.keywordIndex < matchB.keywordIndex
        return distA < distB
    }
}
