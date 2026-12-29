package io.github.doubaoa11y.patch

/**
 * 注入缓存自动清理裁决（ours.8，纯逻辑）：只决定删哪些名字，
 * 文件删除与 PatchLog 记账在 ApkPatcher/DoubaoInstaller/Updater。
 *
 * - 孤儿代：patched_doubao 下非 current 指针指向的代目录全删
 *   （指针不存在则全删）；指针文件本身永不算代。
 * - 装完即清：已确认装好后全部代目录可删。
 * - 导出封顶：只认本模块导出命名模式，保留最新一份，其余删；
 *   用户其他文件不碰。
 * - 自更新包：cacheDir 下 update-*.apk 全删（下载前扫）。
 */
object PatchCachePolicy {

    data class Entry(val name: String, val lastModified: Long)

    private const val POINTER = "current"

    fun orphanGenerations(names: List<String>, pointer: String?): List<String> =
        names.filter { it != POINTER && it != pointer }

    fun allGenerations(names: List<String>): List<String> =
        names.filter { it != POINTER }

    fun staleExports(entries: List<Entry>): List<String> {
        val matching = entries.filter { isExportName(it.name) }
        if (matching.size <= 1) return emptyList()
        val keep = matching.maxByOrNull { it.lastModified }!!.name
        return matching.map { it.name }.filter { it != keep }
    }

    fun isExportName(name: String): Boolean =
        name.startsWith("豆包输入法_") && name.contains("_含无障碍") && name.endsWith(".apk")

    fun staleUpdateApks(names: List<String>): List<String> =
        names.filter { it.startsWith("update-") && it.endsWith(".apk") }
}
