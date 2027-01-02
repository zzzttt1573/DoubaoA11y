package io.github.doubaoa11y

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/**
 * 豆包输入法无障碍辅助服务（通用底座，可选启用）：
 * - 零常驻事件订阅（eventTypes = 0），不申请触摸浏览，不申请模拟手势，不干扰任何读屏；
 * - 仅在用户主动触发超级发送等动作时，通过 SettingsProvider 按需检索当前焦点输入框所在窗口并执行 ACTION_CLICK；
 * - 严格遵守隐私约束：绝不向日志输出第三方应用界面控件原文。
 */
class AssistAccessibilityService : AccessibilityService() {

    enum class ServiceState {
        /** 系统无障碍设置中未开启本服务 */
        NOT_ENABLED,
        /** 系统开关处于开启状态，但进程被系统回收或尚未连接（国产 ROM 常见） */
        NOT_CONNECTED,
        /** 服务已连接且随时可用 */
        READY,
    }

    data class ClickResult(
        val status: String,
        val matchedLabel: String = "",
        val diag: String = "",
    )

    override fun onServiceConnected() {
        super.onServiceConnected()
        runCatching {
            serviceInfo?.let { info ->
                if (info.eventTypes != 0 ||
                    (info.flags and AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE) != 0
                ) {
                    info.eventTypes = 0
                    info.flags = info.flags and AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE.inv()
                    serviceInfo = info
                }
            }
        }
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 按需查询模式，不处理常驻无障碍事件流
    }

    override fun onInterrupt() {
        // 无常驻播报或拦截状态
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    /**
     * 在当前焦点输入框所在窗口（以及必要时的顶层应用弹窗）中查找最优发送按钮并执行 ACTION_CLICK。
     */
    fun performSuperSend(keywords: List<String>): ClickResult {
        if (keywords.isEmpty()) return ClickResult(STATUS_NOT_FOUND, diag = "kw=0")
        val startMs = SystemClock.uptimeMillis()
        val deadline = startMs + SEARCH_TIMEOUT_MS
        val dm = resources.displayMetrics
        val screenW = dm.widthPixels.coerceAtLeast(1)
        val screenH = dm.heightPixels.coerceAtLeast(1)

        val focused = runCatching { findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
        var editorBounds: Rect? = null
        var focusedWindowId = -1
        try {
            if (focused != null) {
                val rect = Rect()
                focused.getBoundsInScreen(rect)
                if (!rect.isEmpty) editorBounds = rect
                focusedWindowId = focused.windowId
            }

            val roots = collectTargetRoots(focused, focusedWindowId)
            val focusedFlag = if (focused != null) 1 else 0
            if (roots.isEmpty()) {
                return ClickResult(STATUS_NOT_FOUND, diag = "f=$focusedFlag r=0 t=${SystemClock.uptimeMillis() - startMs}ms")
            }

            try {
                // 阶段 0：优先从焦点编辑框向周边父容器局部极速查找（跳过大型滚动消息列表，毫秒级命中底部输入栏按钮）
                if (focused != null) {
                    val localWinner = searchNearFocused(
                        focused = focused,
                        editorBounds = editorBounds,
                        keywords = keywords,
                        screenW = screenW,
                        screenH = screenH,
                        deadline = deadline,
                    )
                    if (localWinner != null) {
                        val (target, match) = localWinner
                        return try {
                            val ok = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                            ClickResult(
                                status = if (ok) STATUS_OK else STATUS_CLICK_FAILED,
                                matchedLabel = match.matchedLabel,
                                diag = "s=0 f=1 r=${roots.size} t=${SystemClock.uptimeMillis() - startMs}ms",
                            )
                        } finally {
                            safeRecycle(target)
                        }
                    }
                }

                // 阶段 1：宿主侧按关键词快速定位（免去数百次跨进程 getChild IPC，适合发送键在顶部栏的场景）
                for (root in roots) {
                    if (SystemClock.uptimeMillis() >= deadline) break
                    val fastWinner = searchByTextInRoot(
                        root = root,
                        focused = focused,
                        editorBounds = editorBounds,
                        keywords = keywords,
                        screenW = screenW,
                        screenH = screenH,
                        deadline = deadline,
                    )
                    if (fastWinner != null) {
                        val (target, match) = fastWinner
                        return try {
                            val ok = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                            ClickResult(
                                status = if (ok) STATUS_OK else STATUS_CLICK_FAILED,
                                matchedLabel = match.matchedLabel,
                                diag = "s=1 f=$focusedFlag r=${roots.size} t=${SystemClock.uptimeMillis() - startMs}ms",
                            )
                        } finally {
                            safeRecycle(target)
                        }
                    }
                }

                // 阶段 2：倒序全树兜底（兼容仅通过 contentDescription 标注文案的纯图标发送键）
                for (root in roots) {
                    if (SystemClock.uptimeMillis() >= deadline) break
                    val winner = searchInRoot(
                        root = root,
                        focused = focused,
                        editorBounds = editorBounds,
                        keywords = keywords,
                        screenW = screenW,
                        screenH = screenH,
                        deadline = deadline,
                    )
                    if (winner != null) {
                        val (target, match) = winner
                        return try {
                            val ok = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                            ClickResult(
                                status = if (ok) STATUS_OK else STATUS_CLICK_FAILED,
                                matchedLabel = match.matchedLabel,
                                diag = "s=2 f=$focusedFlag r=${roots.size} t=${SystemClock.uptimeMillis() - startMs}ms",
                            )
                        } finally {
                            safeRecycle(target)
                        }
                    }
                }
            } finally {
                for (root in roots) safeRecycle(root)
            }
            return ClickResult(STATUS_NOT_FOUND, diag = "s=none f=$focusedFlag r=${roots.size} t=${SystemClock.uptimeMillis() - startMs}ms")
        } catch (_: Throwable) {
            return ClickResult(STATUS_CLICK_FAILED, diag = "err t=${SystemClock.uptimeMillis() - startMs}ms")
        } finally {
            safeRecycle(focused)
        }
    }

    private fun collectTargetRoots(
        focused: AccessibilityNodeInfo?,
        focusedWindowId: Int,
    ): List<AccessibilityNodeInfo> {
        val result = ArrayList<AccessibilityNodeInfo>(4)
        val seenWindowIds = HashSet<Int>()

        // 1. 优先锁定焦点输入框所属窗口（解决评论弹窗/浮层误点底层页面按钮的问题）
        val focusedWin = runCatching { focused?.window }.getOrNull()
        if (focusedWin != null) {
            try {
                if (isCandidateWindow(focusedWin)) {
                    val root = runCatching { focusedWin.root }.getOrNull()
                    if (root != null) {
                        if (isAllowedPackage(root)) {
                            result.add(root)
                            seenWindowIds.add(focusedWin.id)
                        } else {
                            safeRecycle(root)
                        }
                    }
                }
            } finally {
                runCatching { focusedWin.recycle() }
            }
        }

        // 2. 补充其他可交互的应用窗口（如部分 App 把发送栏放在独立的子窗口/PopupWindow 中）
        val allWindows = runCatching { windows }.getOrNull().orEmpty()
        try {
            val ordered = allWindows.filter { win ->
                win.id !in seenWindowIds && isCandidateWindow(win)
            }.sortedWith(
                compareByDescending<AccessibilityWindowInfo> { it.id == focusedWindowId }
                    .thenByDescending { it.isFocused }
                    .thenByDescending { it.isActive }
                    .thenByDescending { it.layer }
            )
            for (win in ordered) {
                val root = runCatching { win.root }.getOrNull() ?: continue
                if (isAllowedPackage(root)) {
                    result.add(root)
                    seenWindowIds.add(win.id)
                } else {
                    safeRecycle(root)
                }
            }
        } finally {
            for (win in allWindows) {
                @Suppress("DEPRECATION")
                runCatching { win.recycle() }
            }
        }

        // 3. 兜底 rootInActiveWindow
        if (result.isEmpty()) {
            val active = runCatching { rootInActiveWindow }.getOrNull()
            if (active != null) {
                if (isAllowedPackage(active)) result.add(active)
                else safeRecycle(active)
            }
        }
        return result
    }

    private fun isCandidateWindow(win: AccessibilityWindowInfo): Boolean {
        val type = win.type
        if (type == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
            type == AccessibilityWindowInfo.TYPE_SYSTEM ||
            type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
            type == AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER
        ) {
            return false
        }
        return type == AccessibilityWindowInfo.TYPE_APPLICATION
    }

    private fun isAllowedPackage(node: AccessibilityNodeInfo): Boolean {
        val pkg = node.packageName?.toString().orEmpty()
        return pkg.isNotEmpty() && pkg != packageName && pkg != ConfigSpec.TARGET_PACKAGE
    }

    /**
     * 阶段 0：从焦点编辑框向上逐级（最多 4 层）搜索输入栏邻近子树，
     * 跳过大型可滚动消息列表（如聊天记录 RecyclerView / WebView），毫秒级定位输入栏旁的发送/评论/搜索按钮。
     */
    private fun searchNearFocused(
        focused: AccessibilityNodeInfo,
        editorBounds: Rect?,
        keywords: List<String>,
        screenW: Int,
        screenH: Int,
        deadline: Long,
    ): Pair<AccessibilityNodeInfo, SuperSendRule.Match>? {
        if (!isAllowedPackage(focused)) return null
        var cur: AccessibilityNodeInfo? = runCatching { focused.parent }.getOrNull()
        var hop = 0
        while (cur != null && hop < LOCAL_ANCESTOR_HOPS && SystemClock.uptimeMillis() < deadline) {
            hop++
            val next = runCatching { cur.parent }.getOrNull()
            try {
                val winner = searchSubtree(
                    root = cur,
                    focused = focused,
                    editorBounds = editorBounds,
                    keywords = keywords,
                    screenW = screenW,
                    screenH = screenH,
                    deadline = deadline,
                    maxNodes = LOCAL_MAX_NODES,
                    maxDepth = LOCAL_MAX_DEPTH,
                    skipLargeScrollable = true,
                )
                if (winner != null) {
                    safeRecycle(next)
                    return winner
                }
            } finally {
                safeRecycle(cur)
            }
            cur = next
        }
        safeRecycle(cur)
        return null
    }

    /**
     * 阶段 1：借助 Android 原生 findAccessibilityNodeInfosByText 在宿主进程内按提示词检索，
     * 避免逐节点跨进程 IPC 遍历整棵聊天记录树，同时完整保留排除词与优先级/邻近距离打分。
     */
    private fun searchByTextInRoot(
        root: AccessibilityNodeInfo,
        focused: AccessibilityNodeInfo?,
        editorBounds: Rect?,
        keywords: List<String>,
        screenW: Int,
        screenH: Int,
        deadline: Long,
    ): Pair<AccessibilityNodeInfo, SuperSendRule.Match>? {
        var bestTarget: AccessibilityNodeInfo? = null
        var bestMatch: SuperSendRule.Match? = null
        var bestDist = Long.MAX_VALUE

        for (kw in keywords) {
            if (SystemClock.uptimeMillis() >= deadline) break
            if (kw.isBlank()) continue
            val hits = runCatching { root.findAccessibilityNodeInfosByText(kw) }.getOrNull().orEmpty()
            for (node in hits) {
                try {
                    if (focused != null && node == focused) continue
                    // 注意：上半屏手势层 GestureLayer 属于输入法窗口并覆盖上半屏，会导致下层 App 按钮的 isVisibleToUser 变为 false，
                    // 因此不能用 isVisibleToUser 硬拦截，改用屏幕内有效矩形判定。
                    if (!node.isEnabled || node.isEditable || node.isPassword) continue
                    val match = bestNodeMatch(node, keywords) ?: continue
                    val clickable = resolveClickableTarget(node, focused, editorBounds, screenW, screenH) ?: continue
                    val bounds = Rect()
                    clickable.getBoundsInScreen(bounds)
                    if (isOnScreen(bounds, screenW, screenH)) {
                        val dist = SuperSendRule.proximityScore(bounds, editorBounds)
                        val curBest = bestMatch
                        if (curBest == null || SuperSendRule.isBetter(match, dist, curBest, bestDist)) {
                            safeRecycle(bestTarget)
                            bestTarget = clickable
                            bestMatch = match
                            bestDist = dist
                        } else {
                            safeRecycle(clickable)
                        }
                    } else {
                        safeRecycle(clickable)
                    }
                } finally {
                    safeRecycle(node)
                }
            }
            // 已命中当前最高优先级的精确匹配（tier=0）时可立即收敛，无需继续跨进程查找低优先级关键词
            val cur = bestMatch
            if (cur != null && cur.tier == 0) break
        }
        val target = bestTarget
        val match = bestMatch
        return if (target != null && match != null) target to match else null
    }

    private fun searchInRoot(
        root: AccessibilityNodeInfo,
        focused: AccessibilityNodeInfo?,
        editorBounds: Rect?,
        keywords: List<String>,
        screenW: Int,
        screenH: Int,
        deadline: Long,
    ): Pair<AccessibilityNodeInfo, SuperSendRule.Match>? = searchSubtree(
        root = root,
        focused = focused,
        editorBounds = editorBounds,
        keywords = keywords,
        screenW = screenW,
        screenH = screenH,
        deadline = deadline,
        maxNodes = MAX_NODES,
        maxDepth = MAX_DEPTH,
        skipLargeScrollable = false,
    )

    private fun searchSubtree(
        root: AccessibilityNodeInfo,
        focused: AccessibilityNodeInfo?,
        editorBounds: Rect?,
        keywords: List<String>,
        screenW: Int,
        screenH: Int,
        deadline: Long,
        maxNodes: Int,
        maxDepth: Int,
        skipLargeScrollable: Boolean,
    ): Pair<AccessibilityNodeInfo, SuperSendRule.Match>? {
        var bestTarget: AccessibilityNodeInfo? = null
        var bestMatch: SuperSendRule.Match? = null
        var bestDist = Long.MAX_VALUE
        var visited = 0

        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > maxDepth || visited >= maxNodes || SystemClock.uptimeMillis() >= deadline) return
            visited++

            if (focused != null && node == focused) return
            if (node.isPassword) return
            if (skipLargeScrollable && depth > 0 && node.isScrollable) {
                val sb = Rect()
                node.getBoundsInScreen(sb)
                if (sb.height() > screenH * 0.28f) return
            }

            if (node.isEnabled && !node.isEditable) {
                val match = bestNodeMatch(node, keywords)
                if (match != null) {
                    val clickable = resolveClickableTarget(node, focused, editorBounds, screenW, screenH)
                    if (clickable != null) {
                        val bounds = Rect()
                        clickable.getBoundsInScreen(bounds)
                        if (isOnScreen(bounds, screenW, screenH)) {
                            val dist = SuperSendRule.proximityScore(bounds, editorBounds)
                            val curBest = bestMatch
                            if (curBest == null || SuperSendRule.isBetter(match, dist, curBest, bestDist)) {
                                safeRecycle(bestTarget)
                                bestTarget = clickable
                                bestMatch = match
                                bestDist = dist
                            } else {
                                safeRecycle(clickable)
                            }
                        } else {
                            safeRecycle(clickable)
                        }
                    }
                }
            }

            val count = node.childCount
            // 倒序遍历子节点：绝大多数 App 的输入栏与发送按钮位于容器尾部，优先命中且避开顶部冗长列表
            for (i in count - 1 downTo 0) {
                if (visited >= maxNodes || SystemClock.uptimeMillis() >= deadline) break
                val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                try {
                    visit(child, depth + 1)
                } finally {
                    safeRecycle(child)
                }
            }
        }

        visit(root, 0)
        val target = bestTarget
        val match = bestMatch
        return if (target != null && match != null) target to match else null
    }

    private fun bestNodeMatch(
        node: AccessibilityNodeInfo,
        keywords: List<String>,
    ): SuperSendRule.Match? {
        val m1 = SuperSendRule.matchLabel(node.text?.toString(), keywords)
        val m2 = SuperSendRule.matchLabel(node.contentDescription?.toString(), keywords)
        return when {
            m1 == null -> m2
            m2 == null -> m1
            SuperSendRule.isBetter(m1, 0L, m2, 0L) -> m1
            else -> m2
        }
    }

    private fun isOnScreen(b: Rect, screenW: Int, screenH: Int): Boolean =
        !b.isEmpty && b.right > 0 && b.left < screenW && b.bottom > 0 && b.top < screenH

    private fun isActionClickable(node: AccessibilityNodeInfo): Boolean =
        node.isClickable || runCatching {
            node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
        }.getOrDefault(false)

    /**
     * 若命中节点自身可点击则直接返回其副本；否则最多上溯 3 层找最近可点击容器，
     * 同时排除焦点编辑框本身、包裹整个编辑框的工具条以及过大的页面容器。
     */
    private fun resolveClickableTarget(
        node: AccessibilityNodeInfo,
        focused: AccessibilityNodeInfo?,
        editorBounds: Rect?,
        screenW: Int,
        screenH: Int,
    ): AccessibilityNodeInfo? {
        if (isActionClickable(node) && node.isEnabled && !node.isEditable) {
            return safeObtain(node)
        }
        var current: AccessibilityNodeInfo? = runCatching { node.parent }.getOrNull()
        var hops = 0
        while (current != null && hops < MAX_PARENT_HOPS) {
            hops++
            val next = runCatching { current.parent }.getOrNull()
            try {
                if (focused != null && current == focused) {
                    safeRecycle(next)
                    return null
                }
                if (isActionClickable(current) && current.isEnabled && !current.isEditable && !current.isPassword) {
                    val b = Rect()
                    current.getBoundsInScreen(b)
                    val tooLarge = b.width() > screenW * 0.65f && b.height() > screenH * 0.25f
                    val wrapsEditor = editorBounds != null && !editorBounds.isEmpty && b.contains(editorBounds)
                    if (!b.isEmpty && !tooLarge && !wrapsEditor) {
                        safeRecycle(next)
                        return safeObtain(current)
                    }
                }
            } finally {
                safeRecycle(current)
            }
            current = next
        }
        safeRecycle(current)
        return null
    }

    companion object {
        const val STATUS_OK = "ok"
        const val STATUS_NOT_ENABLED = "not_enabled"
        const val STATUS_NOT_CONNECTED = "not_connected"
        const val STATUS_NOT_FOUND = "not_found"
        const val STATUS_CLICK_FAILED = "click_failed"
        const val STATUS_DISABLED = "disabled"

        private const val LOCAL_ANCESTOR_HOPS = 4
        private const val LOCAL_MAX_DEPTH = 14
        private const val LOCAL_MAX_NODES = 160
        private const val MAX_DEPTH = 45
        private const val MAX_NODES = 1200
        private const val MAX_PARENT_HOPS = 3
        private const val SEARCH_TIMEOUT_MS = 900L

        @Volatile
        var instance: AssistAccessibilityService? = null
            private set

        fun componentName(ctx: Context): ComponentName =
            ComponentName(ctx.packageName, AssistAccessibilityService::class.java.name)

        fun isEnabledInSettings(ctx: Context): Boolean = try {
            val target = componentName(ctx)
            val raw = Settings.Secure.getString(
                ctx.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ).orEmpty()
            raw.split(':').any { entry ->
                val cn = ComponentName.unflattenFromString(entry.trim())
                cn != null && cn == target
            }
        } catch (_: Throwable) {
            false
        }

        fun inspectState(ctx: Context): ServiceState = when {
            instance != null -> ServiceState.READY
            isEnabledInSettings(ctx) -> ServiceState.NOT_CONNECTED
            else -> ServiceState.NOT_ENABLED
        }

        fun performSuperSendIfReady(
            ctx: Context,
            keywords: List<String>,
        ): ClickResult {
            val svc = instance
            if (svc != null) return svc.performSuperSend(keywords)
            return if (isEnabledInSettings(ctx)) {
                ClickResult(STATUS_NOT_CONNECTED)
            } else {
                ClickResult(STATUS_NOT_ENABLED)
            }
        }

        @Suppress("DEPRECATION")
        private fun safeObtain(node: AccessibilityNodeInfo): AccessibilityNodeInfo? = try {
            AccessibilityNodeInfo.obtain(node)
        } catch (_: Throwable) {
            null
        }

        @Suppress("DEPRECATION")
        private fun safeRecycle(node: AccessibilityNodeInfo?) {
            if (node == null) return
            try {
                node.recycle()
            } catch (_: Throwable) {
            }
        }
    }
}
