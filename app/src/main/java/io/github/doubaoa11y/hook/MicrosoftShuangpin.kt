package io.github.doubaoa11y.hook

import io.github.doubaoa11y.ConfigSpec

/**
 * 微软及搜狗双拼映射（基于豆包原生自然码双拼）。
 *
 * 自然码与微软双拼声母完全相同，仅 3 处韵母/零声母不同：
 * 1. 零声母 O：oa/oe/oo/ol/oj/oh/ok/oz/of/og/or/ob -> 自然码 aa/ee/oo/ai/an/ah/ao/ei/en/eg/er/ou；
 * 2. ü / üe：ny/ly -> nv/lv，nv/lv/jv/qv/xv/yv -> nt/lt/jt/qt/xt/yt；
 * 3. ing：韵母位按 z 左侧的「; / 分词」键 -> 自然码 y。
 *
 * 关闭开关时直接短路，0 额外开销，100% 保持原自然码输入。
 */
object MicrosoftShuangpin {
    sealed class Action {
        /** 不拦截，按原按键正常发送 */
        object Pass : Action()
        /** 已暂存（如声母位按下 o 或删除暂存的 o），本次不向豆包发送按键 */
        object Consume : Action()
        /** 替换为键盘上另一个键（0ms 额外延迟） */
        class Redirect(val targetKey: String) : Action()
        /** 连续发送两个字母键（用于零声母 o + 韵母） */
        class EmitPair(val first: String, val second: String) : Action()
    }

    private val ZERO_MAP = mapOf(
        'a' to ("a" to "a"),
        'e' to ("e" to "e"),
        'o' to ("o" to "o"),
        'l' to ("a" to "i"),
        'j' to ("a" to "n"),
        'h' to ("a" to "h"),
        'k' to ("a" to "o"),
        'z' to ("e" to "i"),
        'f' to ("e" to "n"),
        'g' to ("e" to "g"),
        'r' to ("e" to "r"),
        'b' to ("o" to "u"),
    )

    private val U_INITIALS = setOf('n', 'l')
    private val UE_INITIALS = setOf('n', 'l', 'j', 'q', 'x', 'y')
    private val SEMICOLON_NAMES = setOf(";", "；", "分号", "'", "分词", "分隔", "撇号")

    @Volatile
    private var expectFinal = false

    @Volatile
    private var pendingZeroO = false

    @Volatile
    private var lastInitial: Char = '\u0000'

    private enum class Mode { OFF, MS, SOGOU }

    private fun currentMode(): Mode {
        if (!Config.b("shuangpinRemap") || JniHooks.isEnglish) return Mode.OFF
        val b = KeyboardState.boardName
        if (b != "双拼键盘") return Mode.OFF
        return if (Config.i("shuangpinScheme") == ConfigSpec.SHUANGPIN_SOGOU) Mode.SOGOU else Mode.MS
    }

    private fun isActive(): Boolean = currentMode() != Mode.OFF

    fun hasPendingZeroO(): Boolean = pendingZeroO && isActive()

    var generation = 0L
        private set
    private var alignAfterDelete = false
    fun reset() {
        generation++
        alignAfterDelete = false
        expectFinal = false
        pendingZeroO = false
        lastInitial = '\u0000'
    }

    /** 处理删除键：若刚暂存了零声母 o，直接撤掉暂存；否则回退一个奇偶位 */
    fun onDelete(): Boolean {
        if (!isActive()) {
            reset()
            return false
        }
        if (pendingZeroO) {
            pendingZeroO = false
            expectFinal = false
            lastInitial = '\u0000'
            L.i("双拼：删除暂存零声母 o")
            return true
        }
        reset()
        alignAfterDelete = true
        return false
    }

    fun noteHostDelete() { alignAfterDelete = true }

    fun alignWithPinyin(py: String) {
        if (!alignAfterDelete || !isActive()) return
        val letters = py.lowercase().filter { it in 'a'..'z' }
        if (letters.isEmpty()) return
        expectFinal = letters.length % 2 == 1
        lastInitial = if (expectFinal) letters.last() else '\u0000'
        alignAfterDelete = false
    }

    /** 判断按键是否是分号/分词键（优先按名称直接匹配，纯图标键再兜底检查 z 左侧位置） */
    private fun isSemicolonKey(k: Key, keys: List<Key>): Boolean {
        val name = k.mainName().trim()
        if (name in SEMICOLON_NAMES) return true
        if (name.isNotEmpty()) return false
        if (keys.isEmpty()) return false
        val zKey = keys.firstOrNull { it.mainName().equals("z", ignoreCase = true) && !it.inColumn && !it.inRow }
            ?: return false
        val overlapY = minOf(k.rect.bottom, zKey.rect.bottom) - maxOf(k.rect.top, zKey.rect.top)
        val minH = minOf(k.rect.height(), zKey.rect.height())
        return minH > 0 && overlapY * 2 >= minH && (zKey.rect.left - k.rect.right) in -zKey.rect.width() / 4..zKey.rect.width()
    }

    /** 微软双拼开启时，摸到分词/分号键读作“分词，ing”方便识别 */
    fun displayName(k: Key, keys: List<Key>): String? {
        if (currentMode() != Mode.MS) return null
        if (!isSemicolonKey(k, keys)) return null
        return "分词，ing"
    }

    /**
     * 在 VirtualKeys.tap 发送按键前介入翻译。
     */
    fun onKeyTap(k: Key, keys: List<Key>): Action {
        val mode = currentMode()
        if (mode == Mode.OFF) {
            if (pendingZeroO || expectFinal) reset()
            return Action.Pass
        }
        val tag = if (mode == Mode.MS) "微软双拼" else "搜狗双拼"
        alignWithPinyin(Candidates.pinyin)
        alignAfterDelete = false
        val name = k.mainName().trim()
        val ch = if (name.length == 1 && name[0].lowercaseChar() in 'a'..'z') name[0].lowercaseChar() else null

        // 1. 仅微软双拼：韵母位按分号/分词键 -> ing -> 自然码 y（搜狗双拼 ing 本身就是 y，无需映射）
        if (mode == Mode.MS && expectFinal && !pendingZeroO && ch == null && isSemicolonKey(k, keys)) {
            expectFinal = false
            lastInitial = '\u0000'
            L.i("$tag：韵母「;」→ 自然码「y」")
            return Action.Redirect("y")
        }

        // 2. 非字母键（空格、回车、标点等）：结束当前音节状态
        if (ch == null) {
            reset()
            return Action.Pass
        }

        // 3. 声母位
        if (!expectFinal) {
            if (ch == 'o') {
                pendingZeroO = true
                expectFinal = true
                lastInitial = 'o'
                L.i("$tag：暂存零声母「o」")
                return Action.Consume
            }
            expectFinal = true
            lastInitial = ch
            return Action.Pass
        }

        // 4. 韵母位：零声母 o + 第二键（微软与搜狗零声母规则一致）
        if (pendingZeroO) {
            pendingZeroO = false
            expectFinal = false
            lastInitial = '\u0000'
            val pair = ZERO_MAP[ch]
            if (pair != null) {
                L.i("$tag：零声母「o$ch」→ 自然码「${pair.first}${pair.second}」")
                return Action.EmitPair(pair.first, pair.second)
            }
            L.i("$tag：未命中零声母表，原样补发「o$ch」")
            return Action.EmitPair("o", ch.toString())
        }

        // 5. 韵母位：普通声母后的特殊韵母替换（仅微软双拼需要；搜狗双拼 ü=v、üe=t 与自然码相同）
        val init = lastInitial
        expectFinal = false
        lastInitial = '\u0000'
        if (mode == Mode.MS) {
            if (ch == 'y' && init in U_INITIALS) {
                L.i("$tag：「${init}y」→ 自然码「${init}v」")
                return Action.Redirect("v")
            }
            if (ch == 'v' && init in UE_INITIALS) {
                L.i("$tag：「${init}v」→ 自然码「${init}t」")
                return Action.Redirect("t")
            }
        }
        return Action.Pass
    }
}
