package io.github.doubaoa11y.patch

import org.junit.Assert.assertEquals
import org.junit.Test

/** 注入缓存自动清理裁决（ours.8）：孤儿代/装完即清/导出封顶/自更新包。 */
class PatchCachePolicyTest {

    @Test
    fun orphans_keepPointerGeneration() {
        assertEquals(
            listOf("old1", "old2"),
            PatchCachePolicy.orphanGenerations(listOf("current", "old1", "cur", "old2"), "cur")
        )
    }

    @Test
    fun orphans_noPointer_deleteAllGenerations() {
        assertEquals(
            listOf("a", "b"),
            PatchCachePolicy.orphanGenerations(listOf("current", "a", "b"), null)
        )
    }

    @Test
    fun orphans_pointerMissingFromDisk_deleteRest() {
        assertEquals(
            listOf("a"),
            PatchCachePolicy.orphanGenerations(listOf("current", "a"), "gone")
        )
    }

    @Test
    fun allGenerations_excludesPointerFile() {
        assertEquals(
            listOf("a", "b"),
            PatchCachePolicy.allGenerations(listOf("current", "a", "b"))
        )
    }

    @Test
    fun exports_keepNewestMatchingOnly() {
        val entries = listOf(
            PatchCachePolicy.Entry("豆包输入法_1.5.13_含无障碍3.3.5-ours.7.apk", 100),
            PatchCachePolicy.Entry("豆包输入法_1.5.13_含无障碍3.3.5-ours.8.apk", 200),
            PatchCachePolicy.Entry("豆包输入法_1.5.13_含无障碍3.3.5-ours.8_2.apk", 300),
            PatchCachePolicy.Entry("用户自己的文件.apk", 400),
            PatchCachePolicy.Entry("豆包输入法_备份.zip", 500),
        )
        assertEquals(
            listOf(
                "豆包输入法_1.5.13_含无障碍3.3.5-ours.7.apk",
                "豆包输入法_1.5.13_含无障碍3.3.5-ours.8.apk",
            ),
            PatchCachePolicy.staleExports(entries)
        )
    }

    @Test
    fun exports_singleMatching_keepsIt() {
        val entries = listOf(PatchCachePolicy.Entry("豆包输入法_1.5.13_含无障碍3.3.5-ours.8.apk", 100))
        assertEquals(emptyList<String>(), PatchCachePolicy.staleExports(entries))
    }

    @Test
    fun updateApks_onlyOwnPrefix() {
        assertEquals(
            listOf("update-a.apk", "update-b.apk"),
            PatchCachePolicy.staleUpdateApks(listOf("update-a.apk", "other.apk", "update-b.apk", "update-notes.txt"))
        )
    }
}
