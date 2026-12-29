package io.github.doubaoa11y.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 发送关键词纯逻辑测试（移植自我方 fork SendWordsPolicy，UI 改上移/下移按钮式）。 */
class SendWordsPolicyTest {

    @Test
    fun defaults_areEightWordsInOrder() {
        assertEquals(
            listOf("发送", "评论", "发表", "发布", "发表评论", "留言", "发送消息", "回复"),
            SendWordsPolicy.DEFAULT_WORDS,
        )
    }

    @Test
    fun parse_blankFallsBackToDefaults() {
        assertEquals(SendWordsPolicy.DEFAULT_WORDS, SendWordsPolicy.parse(null))
        assertEquals(SendWordsPolicy.DEFAULT_WORDS, SendWordsPolicy.parse(""))
        assertEquals(SendWordsPolicy.DEFAULT_WORDS, SendWordsPolicy.parse(" , ,"))
    }

    @Test
    fun parse_trimsDedupsKeepsOrder() {
        assertEquals(listOf("发送", "顶", "回复"), SendWordsPolicy.parse(" 发送 ,顶,发送, 回复 "))
    }

    @Test
    fun serialize_roundTrips() {
        val words = listOf("回复", "发送")
        assertEquals(words, SendWordsPolicy.parse(SendWordsPolicy.serialize(words)))
    }

    @Test
    fun checkWord_rejectsBlankCommaNewline() {
        assertTrue(SendWordsPolicy.checkWord("  ") is SendWordsPolicy.Check.Err)
        assertTrue(SendWordsPolicy.checkWord("发,送") is SendWordsPolicy.Check.Err)
        assertTrue(SendWordsPolicy.checkWord("发，送") is SendWordsPolicy.Check.Err)
        assertTrue(SendWordsPolicy.checkWord("发\n送") is SendWordsPolicy.Check.Err)
        assertEquals(
            SendWordsPolicy.Check.Ok("顶帖"),
            SendWordsPolicy.checkWord(" 顶帖 "),
        )
    }

    @Test
    fun add_appendsAndRejectsDuplicate() {
        val added = SendWordsPolicy.add(SendWordsPolicy.DEFAULT_WORDS, "顶帖")
        assertTrue(added is SendWordsPolicy.Add.Added)
        assertEquals("顶帖", (added as SendWordsPolicy.Add.Added).words.last())
        assertTrue(
            SendWordsPolicy.add(SendWordsPolicy.DEFAULT_WORDS, "发送")
                is SendWordsPolicy.Add.AlreadyExists
        )
    }

    @Test
    fun rename_inPlaceAndRejectsDuplicate() {
        val renamed = SendWordsPolicy.rename(SendWordsPolicy.DEFAULT_WORDS, "回复", "回帖")
        assertTrue(renamed is SendWordsPolicy.Rename.Renamed)
        assertEquals("回帖", (renamed as SendWordsPolicy.Rename.Renamed).words.last())
        assertTrue(
            SendWordsPolicy.rename(SendWordsPolicy.DEFAULT_WORDS, "回复", "发送")
                is SendWordsPolicy.Rename.Duplicate
        )
        assertTrue(
            SendWordsPolicy.rename(SendWordsPolicy.DEFAULT_WORDS, "发送", "发送")
                is SendWordsPolicy.Rename.Unchanged
        )
    }

    @Test
    fun remove_refusesLastWord() {
        assertTrue(
            SendWordsPolicy.remove(SendWordsPolicy.DEFAULT_WORDS, "发送")
                is SendWordsPolicy.Remove.Removed
        )
        assertTrue(
            SendWordsPolicy.remove(listOf("发送"), "发送")
                is SendWordsPolicy.Remove.RefuseLastWord
        )
        assertTrue(
            SendWordsPolicy.remove(SendWordsPolicy.DEFAULT_WORDS, "不存在")
                is SendWordsPolicy.Remove.NotFound
        )
    }

    @Test
    fun move_swapsAndClamps() {
        val words = listOf("a", "b", "c")
        assertEquals(listOf("b", "a", "c"), SendWordsPolicy.move(words, 0, 1))
        assertEquals(listOf("a", "c", "b"), SendWordsPolicy.move(words, 2, 1))
        assertEquals(words, SendWordsPolicy.move(words, 0, -1))
        assertEquals(words, SendWordsPolicy.move(words, 2, 3))
        assertEquals(words, SendWordsPolicy.move(words, 9, 0))
    }

    @Test
    fun restoreDefaults_returnsEight() {
        assertEquals(SendWordsPolicy.DEFAULT_WORDS, SendWordsPolicy.restoreDefaults())
    }
}
