package io.github.doubaoa11y.hook

/**
 * 发送关键词纯逻辑（复合版 ours.2，移植自我方 fork 0.7.24 发送链批）。
 *
 * 默认 8 词顺序即优先顺序：执行发送时按表序请天坦读屏代点同名按钮
 * （TX7 performClick），排前的先试。存储＝模块配置单串逗号分隔
 * （ConfigSpec strItem「sendWords」，空＝默认表，备份白名单自动捎带）。
 * 设置页编辑（添加/改词/删除/上移下移/恢复默认）的全部裁决在此，
 * 装配层只调不算。至少留一个词，空表等于功能自杀。
 */
object SendWordsPolicy {

    const val SP_KEY = "sendWords"

    val DEFAULT_WORDS: List<String> = listOf(
        "发送", "评论", "发表", "发布", "发表评论", "留言", "发送消息", "回复"
    )

    /** 解析存串：null/空白/全空＝默认表；逗号切分、去空白、去空项、去重保首序。 */
    fun parse(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return DEFAULT_WORDS
        val out = ArrayList<String>()
        for (part in raw.split(',')) {
            val w = part.trim()
            if (w.isNotEmpty() && w !in out) out.add(w)
        }
        return if (out.isEmpty()) DEFAULT_WORDS else out
    }

    fun serialize(words: List<String>): String = words.joinToString(",")

    sealed class Check {
        data class Ok(val word: String) : Check()
        data class Err(val msg: String) : Check()
    }

    /** 新词校验：非空、去空白；逗号会劈坏逗号分隔存储，一律拒收。 */
    fun checkWord(raw: String): Check {
        val w = raw.trim()
        if (w.isEmpty()) return Check.Err("先填关键词")
        if (w.contains(',') || w.contains('，')) return Check.Err("关键词里不能有逗号")
        if (w.contains('\n') || w.contains('\r')) return Check.Err("关键词里不能有换行")
        return Check.Ok(w)
    }

    sealed class Add {
        data class Added(val words: List<String>) : Add()
        data class AlreadyExists(val word: String) : Add()
    }

    /** 新增：去重拒收，新词追加到末尾（最低优先）。 */
    fun add(words: List<String>, word: String): Add {
        if (word in words) return Add.AlreadyExists(word)
        return Add.Added(words + word)
    }

    sealed class Rename {
        data class Renamed(val words: List<String>) : Rename()
        data class Duplicate(val word: String) : Rename()
        data object Unchanged : Rename()
        data object NotFound : Rename()
    }

    /** 改词：原地替换、位置不动；改成已有的词拒收。 */
    fun rename(words: List<String>, oldWord: String, newWord: String): Rename {
        val idx = words.indexOf(oldWord)
        if (idx < 0) return Rename.NotFound
        if (newWord == oldWord) return Rename.Unchanged
        if (newWord in words) return Rename.Duplicate(newWord)
        return Rename.Renamed(words.toMutableList().also { it[idx] = newWord })
    }

    sealed class Remove {
        data class Removed(val words: List<String>) : Remove()
        data object RefuseLastWord : Remove()
        data object NotFound : Remove()
    }

    /** 删除：至少留一个词。 */
    fun remove(words: List<String>, word: String): Remove {
        if (word !in words) return Remove.NotFound
        if (words.size <= 1) return Remove.RefuseLastWord
        return Remove.Removed(words - word)
    }

    /** 上移/下移一位：越界原样返回（设置页据此报已到头）。 */
    fun move(words: List<String>, fromIndex: Int, toIndex: Int): List<String> {
        if (fromIndex !in words.indices || toIndex !in words.indices) return words
        if (fromIndex == toIndex) return words
        val m = words.toMutableList()
        val w = m.removeAt(fromIndex)
        m.add(toIndex, w)
        return m
    }

    fun restoreDefaults(): List<String> = DEFAULT_WORDS
}
