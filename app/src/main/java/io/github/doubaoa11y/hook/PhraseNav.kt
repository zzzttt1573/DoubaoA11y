package io.github.doubaoa11y.hook

import android.content.Context
import de.robv.android.xposed.XposedHelpers
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.reflect.Method

/**
 * 上半屏手势常用语切换与“紧接着双击上屏”：
 * - 直连豆包输入法原生常用语引擎接口（1.5.7+ 使用 hasCommonPhraseOwner / getCommonPhraseCount /
 *   getCommonPhrasePage，1.5.4–1.5.6 降级尝试旧版 getCommonPhraseCount / getCommonPhraseItem），
 *   按豆包原生展示顺序（置顶优先）读取常用语列表。
 * - 执行“上一个常用语 / 下一个常用语”时，只读取对应条目并带序号全文朗读
 *   （如“1. 稍等一下，马上回复”），同时标记为待上屏状态。
 * - 若紧接着的下一个手势是单指双击，直接将当前常用语写入编辑框并朗读“xxx已上屏”；
 *   若执行了其他手势、打字、切换剪贴板、换输入框或收起键盘，自动清除待上屏状态。
 */
object PhraseNav {
    private const val MAX_ITEMS = 200
    private const val PAGE_LIMIT = 10
    private const val MAX_PAGES = 25

    private val lock = Any()
    private val items = ArrayList<String>()

    @Volatile
    private var ctx: Context? = null

    @Volatile
    private var initialized = false

    @Volatile
    private var cursor = -1

    @Volatile
    private var pendingActive = false

    @Volatile
    private var lastNativeCount = -1L

    @Volatile
    private var capturedOwner = ""

    @Volatile
    private var resolvedOwner = ""

    @Volatile
    private var ownFeedback = false

    fun init(c: Context) {
        if (initialized) return
        initialized = true
        ctx = c.applicationContext ?: c
    }

    /** 捕获 KeyboardJni.initKeyboard(...) 传入的用户词库 owner 目录 */
    fun onInitKeyboard(args: Array<Any?>) {
        val owner = PhraseNavPolicy.extractOwnerArg(args) ?: return
        updateCapturedOwner(owner)
    }

    /** 捕获账号切换或词库升级时更新的常用语 owner 目录 */
    fun onOwnerUpdated(args: Array<Any?>) {
        val owner = PhraseNavPolicy.extractOwnerArg(args) ?: return
        updateCapturedOwner(owner)
    }

    private fun updateCapturedOwner(owner: String) {
        if (owner == capturedOwner) return
        capturedOwner = owner
        resolvedOwner = ""
        synchronized(lock) {
            lastNativeCount = -1L
        }
        L.i("已捕获豆包常用语目录")
    }

    fun onKeyboardShown() {
        clearPending()
    }

    fun onKeyboardHidden() {
        clearPending()
    }

    fun onTyping() {
        clearPending()
    }

    /** 当前是否处于“刚切换完常用语，等待下一个手势双击上屏”的状态 */
    fun hasPending(): Boolean = synchronized(lock) {
        pendingActive && cursor in items.indices
    }

    fun clearPending() {
        synchronized(lock) {
            pendingActive = false
            cursor = -1
        }
    }

    fun consumeOwnFeedback(): Boolean {
        val v = ownFeedback
        ownFeedback = false
        return v
    }

    /** 上一个常用语（按豆包常用语列表序号减 1，第 1 条最靠前/置顶优先） */
    fun prev(): Boolean = step(-1)

    /** 下一个常用语（序号加 1） */
    fun next(): Boolean = step(1)

    private fun step(dir: Int): Boolean {
        ClipboardNav.clearPending()
        ownFeedback = false
        val needRefresh = synchronized(lock) { !pendingActive || items.isEmpty() } || nativeCountChanged()
        if (needRefresh) {
            syncFromDoubaoNative()
        }
        val speakMsg: String
        val hitBoundary: Boolean
        val idx: Int
        val total: Int
        val len: Int
        synchronized(lock) {
            if (items.isEmpty()) {
                pendingActive = false
                cursor = -1
                return false
            }
            val outcome = PhraseNavPolicy.computeStep(items.size, pendingActive, cursor, dir) ?: return false
            cursor = outcome.index
            pendingActive = true
            idx = cursor
            total = items.size
            val body = items[cursor]
            len = body.length
            val formatted = PhraseNavPolicy.formatItem(cursor, body)
            hitBoundary = outcome.hitBoundary
            speakMsg = when (outcome.boundaryKind) {
                PhraseNavPolicy.BOUNDARY_FIRST -> "已到第一条，$formatted"
                PhraseNavPolicy.BOUNDARY_LAST -> "已到最后，$formatted"
                else -> formatted
            }
        }
        if (hitBoundary) {
            ownFeedback = true
            Sound.play("boundary")
        }
        Speaker.unmute()
        Speaker.echo(speakMsg)
        L.i("切换常用语（dir=$dir，边界=$hitBoundary）：第 ${idx + 1}/$total 条，长度=$len")
        return true
    }

    /**
     * 紧接着的单指双击：将当前选中的常用语直接写入编辑框并播报“xxx已上屏”。
     * 完成后退出待上屏状态。
     */
    fun commitPending(): Boolean {
        val text = synchronized(lock) {
            if (!pendingActive || cursor !in items.indices) return false
            items[cursor]
        }
        val ic = try {
            ViewA11yHooks.service?.currentInputConnection
        } catch (_: Throwable) {
            null
        }
        if (ic == null) {
            Speaker.unmute()
            Speaker.speak("当前编辑框不支持上屏")
            return false
        }
        TypingEcho.suppressInputFor(300L)
        val ok = try {
            ic.commitText(text, 1)
        } catch (t: Throwable) {
            L.hookError("PhraseNav.commitPending", t)
            false
        }
        if (!ok) {
            Speaker.unmute()
            Speaker.speak("当前编辑框不支持上屏")
            return false
        }
        EditActions.leaveSelectionQuiet()
        synchronized(lock) {
            pendingActive = false
            cursor = -1
        }
        val label = PhraseNavPolicy.formatCommitLabel(text)
        Speaker.unmute()
        Speaker.echo(GestureSpeechFormat.committed(label, text.length))
        EditOptions.markTyped()
        L.i("常用语双击上屏成功：长度=${text.length}")
        return true
    }

    /** 查询豆包原生常用语总数是否变化（连续翻页时轻量判断是否需要重拉） */
    private fun nativeCountChanged(): Boolean {
        val c = JniHooks.jniClass ?: return false
        val j = JniHooks.jni() ?: return false
        val ownerCountMethod = XposedHelpers.findMethodExactIfExists(c, "getCommonPhraseCount", String::class.java)
        if (ownerCountMethod != null) {
            val owner = resolvedOwner.ifEmpty { capturedOwner }
            if (owner.isEmpty()) return true
            return try {
                val count = (ownerCountMethod.invoke(j, owner) as? Number)?.toLong() ?: return false
                count != lastNativeCount
            } catch (_: Throwable) {
                false
            }
        }
        val legacyCountMethod = XposedHelpers.findMethodExactIfExists(c, "getCommonPhraseCount") ?: return false
        return try {
            val count = (legacyCountMethod.invoke(j) as? Number)?.toLong() ?: return false
            count != lastNativeCount
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 直接同步豆包输入法原生的常用语列表：
     * - 1.5.7+：KeyboardJni.getCommonPhrasePage(owner, offset, limit)（每页上限 10 条），
     *   返回 JSON：{"total_count": N, "items": [{"phrase": "...", "input": "...", "pinned": true/false}]}。
     * - 1.5.4–1.5.6：降级尝试 getCommonPhraseCount() + getCommonPhraseItem(offset, limit)。
     */
    private fun syncFromDoubaoNative(): Boolean {
        val c = JniHooks.jniClass ?: return false
        val j = JniHooks.jni() ?: return false
        val intType = Int::class.javaPrimitiveType!!
        val pageMethod = XposedHelpers.findMethodExactIfExists(
            c, "getCommonPhrasePage", String::class.java, intType, intType,
        )
        if (pageMethod != null) {
            return syncFromModernNative(c, j, pageMethod)
        }
        val legacyItemMethod = XposedHelpers.findMethodExactIfExists(c, "getCommonPhraseItem", intType, intType)
        val legacyCountMethod = XposedHelpers.findMethodExactIfExists(c, "getCommonPhraseCount")
        if (legacyItemMethod != null || legacyCountMethod != null) {
            return syncFromLegacyNative(j, legacyCountMethod, legacyItemMethod)
        }
        return false
    }

    private fun syncFromModernNative(c: Class<*>, j: Any, pageMethod: Method): Boolean {
        val owner = resolveOwner(c, j)
        if (owner.isEmpty()) return false
        val countMethod = XposedHelpers.findMethodExactIfExists(c, "getCommonPhraseCount", String::class.java)
        return try {
            val reportedCount = if (countMethod != null) {
                (countMethod.invoke(j, owner) as? Number)?.toLong()
            } else {
                null
            }
            if (reportedCount != null && reportedCount == 0L) {
                applyFetched(emptyList(), 0L)
                return true
            }
            val fetched = ArrayList<String>()
            var offset = 0
            var totalCount = reportedCount?.takeIf { it > 0L }?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: -1
            var pages = 0
            var parsedAny = false
            while (fetched.size < MAX_ITEMS && pages < MAX_PAGES) {
                val targetCap = if (totalCount >= 0) minOf(totalCount, MAX_ITEMS) else MAX_ITEMS
                if (offset >= targetCap) break
                val limit = minOf(PAGE_LIMIT, targetCap - offset).coerceAtLeast(1)
                val raw = pageMethod.invoke(j, owner, offset, limit) as? String ?: break
                if (raw.isBlank()) break
                val obj = JSONObject(raw)
                parsedAny = true
                val tc = obj.optInt("total_count", -1)
                if (tc >= 0) totalCount = tc
                val arr = obj.optJSONArray("items") ?: break
                val n = arr.length()
                if (n <= 0) break
                for (i in 0 until n) {
                    val row = arr.optJSONObject(i) ?: continue
                    val phrase = row.optString("phrase", "").ifEmpty { row.optString("content", "") }
                    if (phrase.isNotEmpty()) {
                        fetched.add(phrase.replace("\r\n", "\n"))
                    }
                }
                offset += n
                pages++
                if (totalCount >= 0 && offset >= totalCount) break
                if (n < limit) break
            }
            if (!parsedAny) return false
            val finalCount = if (totalCount >= 0) totalCount.toLong() else fetched.size.toLong()
            applyFetched(fetched, finalCount)
            true
        } catch (t: Throwable) {
            L.hookError("PhraseNav.syncFromModernNative", t)
            false
        }
    }

    private fun syncFromLegacyNative(j: Any, countMethod: Method?, itemMethod: Method?): Boolean {
        return try {
            val totalCount = if (countMethod != null) {
                (countMethod.invoke(j) as? Number)?.toInt() ?: -1
            } else {
                -1
            }
            if (totalCount == 0) {
                applyFetched(emptyList(), 0L)
                return true
            }
            if (itemMethod == null) return false
            val fetched = ArrayList<String>()
            var offset = 0
            var pages = 0
            var parsedAny = false
            val targetCap = if (totalCount > 0) minOf(totalCount, MAX_ITEMS) else MAX_ITEMS
            while (fetched.size < targetCap && pages < MAX_PAGES) {
                val limit = minOf(PAGE_LIMIT, targetCap - offset).coerceAtLeast(1)
                val raw = itemMethod.invoke(j, offset, limit) as? String ?: break
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) break
                val batch = parseLegacyRaw(trimmed)
                if (batch.isEmpty()) break
                parsedAny = true
                fetched.addAll(batch)
                offset += batch.size
                pages++
                if (totalCount > 0 && offset >= totalCount) break
                if (batch.size < limit) break
            }
            if (!parsedAny) return false
            val finalCount = if (totalCount >= 0) totalCount.toLong() else fetched.size.toLong()
            applyFetched(fetched, finalCount)
            true
        } catch (t: Throwable) {
            L.hookError("PhraseNav.syncFromLegacyNative", t)
            false
        }
    }

    private fun parseLegacyRaw(trimmed: String): List<String> {
        val out = ArrayList<String>()
        if (trimmed.startsWith("{")) {
            val obj = JSONObject(trimmed)
            val arr = obj.optJSONArray("items")
            if (arr != null) {
                collectJsonArray(arr, out)
            } else {
                val phrase = obj.optString("phrase", "").ifEmpty { obj.optString("content", "") }
                if (phrase.isNotEmpty()) out.add(phrase.replace("\r\n", "\n"))
            }
        } else if (trimmed.startsWith("[")) {
            collectJsonArray(JSONArray(trimmed), out)
        } else {
            out.add(trimmed.replace("\r\n", "\n"))
        }
        return out
    }

    private fun collectJsonArray(arr: JSONArray, out: MutableList<String>) {
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i)
            val phrase = if (obj != null) {
                obj.optString("phrase", "").ifEmpty { obj.optString("content", "") }
            } else {
                arr.optString(i, "")
            }
            if (phrase.isNotEmpty()) out.add(phrase.replace("\r\n", "\n"))
        }
    }

    private fun applyFetched(fetched: List<String>, count: Long) {
        synchronized(lock) {
            val prevSelected = if (pendingActive && cursor in items.indices) items[cursor] else null
            items.clear()
            items.addAll(fetched)
            lastNativeCount = count
            if (pendingActive) {
                val newIdx = if (prevSelected != null) items.indexOf(prevSelected) else -1
                if (newIdx >= 0) {
                    cursor = newIdx
                } else if (items.isEmpty()) {
                    pendingActive = false
                    cursor = -1
                } else {
                    cursor = cursor.coerceIn(0, items.lastIndex)
                }
            }
        }
    }

    private fun resolveOwner(c: Class<*>, j: Any): String {
        val hasMethod = XposedHelpers.findMethodExactIfExists(c, "hasCommonPhraseOwner", String::class.java)
        val fastCandidates = LinkedHashSet<String>()
        if (capturedOwner.isNotEmpty()) fastCandidates.add(capturedOwner)
        if (resolvedOwner.isNotEmpty()) fastCandidates.add(resolvedOwner)
        if (hasMethod != null) {
            for (cand in fastCandidates) {
                findLoadedOwner(hasMethod, j, cand)?.let { loaded ->
                    resolvedOwner = loaded
                    return loaded
                }
            }
        } else if (fastCandidates.isNotEmpty()) {
            return fastCandidates.first()
        }

        val diskCandidates = LinkedHashSet<String>()
        val appCtx = ctx ?: ServiceHooks.appContext
        if (appCtx != null) {
            try {
                val baseDir = File(appCtx.filesDir, ".dict/user")
                val subs = baseDir.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.lastModified() }
                if (subs != null) {
                    for (sub in subs) {
                        val p = sub.absolutePath.trimEnd('/')
                        if (p.isNotEmpty()) diskCandidates.add(p)
                    }
                }
                val basePath = baseDir.absolutePath.trimEnd('/')
                if (basePath.isNotEmpty()) diskCandidates.add(basePath)
            } catch (t: Throwable) {
                L.hookError("PhraseNav.scanOwnerDir", t)
            }
        }
        if (hasMethod != null) {
            for (cand in diskCandidates) {
                if (cand in fastCandidates) continue
                findLoadedOwner(hasMethod, j, cand)?.let { loaded ->
                    resolvedOwner = loaded
                    return loaded
                }
            }
        }
        return fastCandidates.firstOrNull() ?: diskCandidates.firstOrNull().orEmpty()
    }

    private fun findLoadedOwner(hasMethod: Method, j: Any, candidate: String): String? {
        if (hasOwnerLoaded(hasMethod, j, candidate)) return candidate
        val withSlash = if (candidate.endsWith("/")) candidate else "$candidate/"
        if (withSlash != candidate && hasOwnerLoaded(hasMethod, j, withSlash)) return withSlash
        return null
    }

    private fun hasOwnerLoaded(hasMethod: Method, j: Any, owner: String): Boolean = try {
        hasMethod.invoke(j, owner) == true
    } catch (_: Throwable) {
        false
    }
}
