package io.github.doubaoa11y.hook

import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import java.util.WeakHashMap

/**
 * 阶段 2：把自绘键盘拆成一个个虚拟按键给读屏。
 * - 每个键是一个虚拟节点（AccessibilityNodeProvider），读屏可以单独聚焦、双击。
 * - 手指摸到键时让读屏聚焦并朗读；抬手（悬停结束且手指还在这个键上）就按下这个键。
 * - 在删除键上停 1.5 秒连续删除，在空格上停 0.8 秒开始语音；抬手松开。
 * 按键靠往 KeyboardView 送合成的触摸事件实现，和手指点击走同一条路，豆包的逻辑不受影响。
 */
object VirtualKeys {
    private const val HOST = View.NO_ID
    private const val KEY_CLASS = "android.inputmethodservice.Keyboard\$Key"

    /** 原生层的长按延时（KeyboardView 内部 Handler，删除/回车等键） */
    private const val NATIVE_LONG_PRESS_MS = 500L
    /** 豆包空格键（自绘 ButtonSpace 与手写 SpaceButtonKeyComponent）的原生语音长按延时 */
    private const val SPACE_LONG_PRESS_MS = 175L

    private val main = Handler(Looper.getMainLooper())
    private val providers = WeakHashMap<View, Provider>()

    /** 每个键盘视图当前的按键列表（虚拟节点 id = 下标） */
    private class State {
        var keys: List<Key> = emptyList()
        var focused = HOST
        var hovered = HOST
        var signature = ""
        var hidden: Boolean? = null
        var scheduledHidden: Boolean? = null
    }

    private val states = WeakHashMap<View, State>()

    private fun state(v: View) = states.getOrPut(v) { State() }

    /**
     * 全屏输入时，触摸浏览是不是已经不在中间挡着了（被模块关掉、或者本来就没开）。
     * 全屏模式下键盘区一律由模块自己摸键读键，不看这个值，只有“是不是该让路给读屏面板”才用它。
     */
    private val fullscreenExplore: Boolean get() = keepFocus && FullscreenMode.active && A11yState.recording

    /**
     * 模块要不要接管键盘。
     *
     * 1.2.1 起多了一项：全屏输入生效时，即使读屏被模块关掉触摸浏览、甚至读屏整个关着，
     * 也要接管——全屏是模块自建的触摸浏览层（见 FullscreenTouch），不再依赖读屏的状态。
     */
    val enabled: Boolean get() =
        (A11yState.active || A11yState.directTouch || fullscreenExplore || readerPauseTouch) &&
            Config.b("virtualKeys")

    /** 焦点保留模式的“摸、抬手”处理：触摸浏览开着时由设置决定，关着（直接触摸）时总是；全屏时总是 */
    private val explorer: Boolean get() = A11yState.directTouch || keepFocus || fullscreenExplore

    /**
     * 手指触摸直接到键盘：触摸浏览关着，或者天坦读屏已设了触摸穿透。
     * 天坦穿透没生效时收到的仍是悬停，照旧按触摸浏览处理，不会摸不到键。
     *
     * 保益/点明这类读屏被模块用广播/服务整块关掉触摸浏览后，系统 isTouchExplorationEnabled
     * 不一定立刻变 false，所以这里也认模块仍持有的暂停请求，
     * 让键盘区域走“摸键读键抬手输入”，保益/点明关了触摸浏览后下半屏照样能朗读、能打字。
     */
    val touchMode: Boolean get() =
        A11yState.directTouch || (A11yState.active && TatansBridge.requested) || readerPauseTouch ||
            (A11yState.active && Config.b("tatansFast") && keepFocus &&
                ((A11yState.xinzhiMain && XinzhiPassThrough.requested) || (android.os.Build.VERSION.SDK_INT >= 30 &&
                    A11yState.readerPackage in ReaderDetection.manualDirectReaders)))

    private val readerPauseTouch: Boolean get() = A11yState.recording && ReaderControl.requested

    /** 模块自己送的触摸，不能再被当成手指拦下来 */
    @Volatile
    var injecting = false
        private set

    // ---------------- 按键列表 ----------------

    private fun refreshKeys(v: View): List<Key> {
        val s = state(v)
        val t = KeyboardViewHooks.tableOf(v)
        if (t == null) {
            s.keys = emptyList()
            return s.keys
        }
        val ks = t.keys().filter { it.rect.width() > 0 && it.rect.height() > 0 && it.speakable().isNotBlank() }
        s.keys = ks
        return ks
    }

    private fun subtreeHidden(host: View) = liftFor(host) || CustomToolbar.editing() || EditPanel.isOpen

    fun visibilityChanged(host: View): Boolean {
        val s = state(host)
        val hidden = subtreeHidden(host)
        val changed = hidden != s.scheduledHidden
        s.scheduledHidden = hidden
        return changed
    }

    /** 隐藏子树仍更新键表，但只在可见性切换或可见键变化时通知读屏。 */
    fun onTableChanged(v: View): Boolean {
        if (!enabled) return false
        main.removeCallbacksAndMessages(v)
        return main.postAtTime({
            try {
                val s = state(v)
                val old = s.signature
                val ks = refreshKeys(v)
                KeyboardState.onKeys(ks)
                val sig = ks.joinToString("|") { "${it.rect.flattenToString()}=${it.speakable()}" }
                s.signature = sig
                val hidden = subtreeHidden(v)
                val visibilityChanged = s.hidden != hidden
                s.hidden = hidden
                if (visibilityChanged || (!hidden && sig != old)) {
                    val e = obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
                    e.contentChangeTypes = AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE
                    e.setSource(v)
                    send(v, e)
                }
            } catch (t: Throwable) {
                L.hookError("VirtualKeys.onTableChanged", t)
            }
        }, v, SystemClock.uptimeMillis() + 48)
    }

    // ---------------- 无障碍节点 ----------------

    fun providerFor(v: View): AccessibilityNodeProvider? {
        if (!enabled) return null
        return providers.getOrPut(v) { Provider(v) }
    }

    private class Provider(host: View) : AccessibilityNodeProvider() {
        private val hostRef = java.lang.ref.WeakReference(host)
        override fun createAccessibilityNodeInfo(virtualViewId: Int): AccessibilityNodeInfo? = try {
            hostRef.get()?.let { if (virtualViewId == HOST) hostNode(it) else keyNode(it, virtualViewId) }
        } catch (t: Throwable) {
            L.hookError("VirtualKeys.createNode", t)
            null
        }

        private fun hostNode(host: View): AccessibilityNodeInfo {
            val info = AccessibilityNodeInfo.obtain(host)
            host.onInitializeAccessibilityNodeInfo(info)
            if (subtreeHidden(host)) {
                // 焦点保留模式或被定制工具栏/编辑面板盖住：键盘对读屏不可见，焦点不落进底层按键
                info.contentDescription = null
                info.isVisibleToUser = false
                info.removeAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_ACCESSIBILITY_FOCUS)
            } else {
                for (i in refreshKeys(host).indices) info.addChild(host, i)
            }
            info.className = "android.inputmethodservice.KeyboardView"
            info.contentDescription = "豆包键盘"
            info.isFocusable = false
            info.isClickable = false
            info.isLongClickable = false
            info.removeAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
            info.removeAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_LONG_CLICK)
            return info
        }

        private fun keyNode(host: View, id: Int): AccessibilityNodeInfo? {
            val s = state(host)
            val k = s.keys.getOrNull(id) ?: return null
            val info = AccessibilityNodeInfo.obtain(host, id)
            info.packageName = host.context.packageName
            info.className = KEY_CLASS
            info.setParent(host)
            info.contentDescription = keyDisplayName(k, s.keys)
            info.setBoundsInParent(Rect(k.rect))
            val loc = IntArray(2)
            host.getLocationOnScreen(loc)
            info.setBoundsInScreen(Rect(k.rect).apply { offset(loc[0], loc[1]) })
            info.isVisibleToUser = true
            info.isEnabled = true
            info.isFocusable = true
            info.isClickable = true
            info.isLongClickable = true
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_LONG_CLICK)
            if (s.focused == id) {
                info.isAccessibilityFocused = true
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLEAR_ACCESSIBILITY_FOCUS)
            } else {
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_ACCESSIBILITY_FOCUS)
            }
            return info
        }

        override fun performAction(virtualViewId: Int, action: Int, arguments: Bundle?): Boolean = try {
            hostRef.get()?.let { host ->
                if (virtualViewId == HOST) host.performAccessibilityAction(action, arguments)
                else keyAction(host, virtualViewId, action)
            } ?: false
        } catch (t: Throwable) {
            L.hookError("VirtualKeys.performAction", t)
            false
        }

        private fun keyAction(host: View, id: Int, action: Int): Boolean {
            val s = state(host)
            val k = s.keys.getOrNull(id) ?: return false
            return when (action) {
                AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS -> {
                    if (s.focused == id) return false
                    Sound.play("key")
                    val old = s.focused
                    s.focused = id
                    if (old != HOST) sendKeyEvent(host, old, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED)
                    sendKeyEvent(host, id, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED)
                    true
                }
                AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS -> {
                    if (s.focused != id) return false
                    s.focused = HOST
                    sendKeyEvent(host, id, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED)
                    true
                }
                AccessibilityNodeInfo.ACTION_CLICK -> {
                    if (justReleased()) {
                        L.i("忽略点击「${k.speakable()}」（刚松开长按）")
                        return true
                    }
                    L.i("读屏点击按键「${k.speakable()}」")
                    tap(host, k)
                    if (isFocusHost(host)) announceAfterClick(host)
                    true
                }
                AccessibilityNodeInfo.ACTION_LONG_CLICK -> {
                    if (k.mainName() == "空格" && (Candidates.composing || Candidates.singleMode)) {
                        L.i("有候选，长按空格不开始语音，按一下空格")
                        tap(host, k)
                        return true
                    }
                    L.i("长按按键「${k.speakable()}」")
                    press(host, k, NATIVE_LONG_PRESS_MS + 300)
                    true
                }
                else -> false
            }
        }
    }

    private fun obtain(type: Int): AccessibilityEvent =
        if (android.os.Build.VERSION.SDK_INT >= 30) AccessibilityEvent(type) else @Suppress("DEPRECATION") AccessibilityEvent.obtain(type)

    private fun send(host: View, e: AccessibilityEvent) {
        val parent = host.parent ?: return
        parent.requestSendAccessibilityEvent(host, e)
    }

    private fun sendKeyEvent(host: View, id: Int, type: Int) {
        val k = state(host).keys.getOrNull(id) ?: return
        val e = obtain(type)
        e.packageName = host.context.packageName
        e.className = KEY_CLASS
        e.contentDescription = keyDisplayName(k, state(host).keys)
        e.isEnabled = true
        e.setSource(host, id)
        send(host, e)
    }

    // ---------------- 悬停：摸到朗读，抬手输入，停留长按 ----------------

    /** 焦点保留模式：读屏焦点留在编辑框，模块自己朗读、自己处理抬手 */
    val keepFocus: Boolean get() = Config.b("keepFocus") && Config.i("typeMode") != io.github.doubaoa11y.ConfigSpec.TYPE_DOUBLE_TAP

    // ---------------- 工具栏上方：交给读屏焦点 ----------------
    // 翻译栏、超级联想这类在工具栏上方的界面用读屏焦点操作（摸到读、双击执行），不用摸读抬手。
    // 只在焦点保留模式、触摸浏览开着时这样做：触摸浏览关着时读屏没有焦点，照旧摸读。

    private val focusAbove: Boolean get() = keepFocus && A11yState.active

    private var barId = 0
    private var barRef: java.lang.ref.WeakReference<View>? = null
    private var imeInputViewId = 0
    private var imeInputViewRef: java.lang.ref.WeakReference<View>? = null
    private val multiLettersRegex = Regex("[A-Za-z]{2,4}")
    private val nonTypingKeys = setOf("重写", "返回", "回车", "发送", "收起键盘")

    /** 工具栏上边在屏幕上的纵坐标；工具栏不在就返回 null */
    fun toolbarTop(root: View): Int? {
        val cached = barRef?.get()?.takeIf { it.isAttachedToWindow && it.rootView === root }
        val bar = cached ?: run {
            if (barId == 0) barId = root.resources.getIdentifier("native_candidate_bar", "id", root.context.packageName)
            (if (barId != 0) root.findViewById<View>(barId) else null)?.also { barRef = java.lang.ref.WeakReference(it) }
        } ?: return null
        if (!bar.isShown || bar.height <= 0) return null
        val loc = IntArray(2)
        bar.getLocationOnScreen(loc)
        return loc[1]
    }

    /** 屏幕纵坐标 ry 在工具栏上方，交给读屏 */
    private fun inFocusArea(root: View, ry: Float): Boolean =
        focusAbove && toolbarTop(root)?.let { ry < it } == true

    /** 这个自绘键盘整个在工具栏上方（翻译栏），它的按键报给读屏 */
    private fun isFocusHost(v: View): Boolean {
        if (!focusAbove) return false
        val top = toolbarTop(v.rootView) ?: return false
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        return loc[1] + v.height <= top + 2
    }

    /** 这个自绘键盘由模块摸读抬手处理（不是的话按虚拟按键交给读屏） */
    private fun liftFor(v: View): Boolean = keepFocus && !isFocusHost(v)

    /**
     * 工具栏上方双击按钮后，读出变了的按钮。
     * 翻译栏切换语言时按钮本身读法不变，变的是输入框的提示（“输入要翻译的中文”变成“英文”），不读就没有提示。
     */
    private fun announceAfterClick(host: View) {
        val before = state(host).keys.map { it.speakable() }
        main.postDelayed({
            try {
                val changed = refreshKeys(host).map { it.speakable() }.filter { it !in before }
                if (changed.isNotEmpty()) {
                    L.i("双击后按钮变了：${changed.joinToString("，")}")
                    Speaker.speak(changed.joinToString("，"))
                }
            } catch (t: Throwable) {
                L.hookError("VirtualKeys.announceAfterClick", t)
            }
        }, 600)
    }

    private var holdRunnable: Runnable? = null
    private var holding: Key? = null
    private var holdView: View? = null
    private var holdDownTime = 0L
    private var holdIsVoice = false
    private var holdNativeDelayMs = NATIVE_LONG_PRESS_MS
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var voiceZone = ""
    private var lastHoldEnd = 0L
    /** 空格长按在语音启动前取消后，短暂拦截原生层迟到的 StartAsrOnSpaceLPress */
    @Volatile
    private var spaceCancelUntil = 0L

    /** 当前是否应拦截原生层迟到的空格长按语音触发 */
    fun shouldBlockSpaceAsr(): Boolean {
        if (holdView != null && holdIsVoice) return false
        val until = spaceCancelUntil
        if (until <= 0L) return false
        if (SystemClock.uptimeMillis() < until) return true
        spaceCancelUntil = 0L
        return false
    }

    private fun isJavaSpaceView(v: View): Boolean {
        if (v.javaClass.simpleName == "SpaceButtonKeyComponent") return true
        val entry = ViewA11yHooks.idName(v) ?: return false
        return entry == "hand_writing_key_space" || entry == "lookup_key_space"
    }

    private fun isJavaDeleteView(v: View): Boolean {
        val entry = ViewA11yHooks.idName(v) ?: return false
        return entry == "hand_writing_iv_delete" || entry == "lookup_key_delete"
    }

    /** 将命中的子图标/文案控件向上归一化到真正挂有 OnTouchListener 的手写空格按钮容器 */
    private fun resolveJavaSpaceView(v: View?): View? {
        var cur: Any? = v
        var depth = 0
        while (cur is View && depth < 5) {
            if (isJavaSpaceView(cur)) return cur
            cur = cur.parent
            depth++
        }
        return null
    }

    private fun holdLabel(k: Key?): String = k?.speakable() ?: "空格"

    private fun holdContains(v: View, k: Key?, rx: Float, ry: Float, padDp: Float = 0f): Boolean {
        val vl = IntArray(2)
        v.getLocationOnScreen(vl)
        val pad = if (padDp > 0f) (padDp * v.resources.displayMetrics.density).toInt() else 0
        val lx = (rx - vl[0]).toInt()
        val ly = (ry - vl[1]).toInt()
        return if (k != null) {
            lx >= k.rect.left - pad && lx < k.rect.right + pad &&
                ly >= k.rect.top - pad && ly < k.rect.bottom + pad
        } else {
            lx >= -pad && ly >= -pad && lx < v.width + pad && ly < v.height + pad
        }
    }

    private val REPEAT_SILENT_KEYS = setOf("删除", "向后删除", "左移", "右移", "上移", "下移")
    private const val REPEAT_SILENT_WINDOW_MS = 5000L
    private var lastSpokenKeyName = ""
    private var lastSpokenKeyAt = 0L

    /** 朗读按键/目标名称：开启“重复按键不朗读键名”时，连续按下删除、左移、右移等键只读第一次 */
    private fun speakTargetName(name: String) {
        val now = SystemClock.uptimeMillis()
        val suppress = Config.b("suppressRepeatKeySpeak") &&
            name in REPEAT_SILENT_KEYS &&
            name == lastSpokenKeyName &&
            now - lastSpokenKeyAt in 0L..REPEAT_SILENT_WINDOW_MS
        lastSpokenKeyName = name
        lastSpokenKeyAt = now
        if (!suppress) Speaker.speak(name)
    }

    private fun keyDisplayName(k: Key, keys: List<Key>): String =
        Candidates.navName(k, keys) ?: MicrosoftShuangpin.displayName(k, keys) ?: k.speakable()

    private fun speakKey(v: View, s: State, id: Int) {
        val k = s.keys.getOrNull(id) ?: return
        if (liftFor(v)) speakTargetName(keyDisplayName(k, s.keys))
        else sendKeyEvent(v, id, AccessibilityEvent.TYPE_VIEW_HOVER_ENTER)
    }

    /** 键盘视图上的悬停。返回 true 表示已处理，豆包原来的悬停逻辑不再执行 */
    fun onHover(v: View, ev: MotionEvent): Boolean? {
        if (!enabled || CustomToolbar.editing()) return null
        // 焦点保留模式下只有工具栏上方的翻译栏走这里（报虚拟按键给读屏），其余由根视图的摸读处理
        val focusHost = keepFocus && isFocusHost(v)
        if (keepFocus && !focusHost) return null
        val lift = keepFocus && !focusHost
        val s = state(v)
        if (s.keys.isEmpty()) refreshKeys(v)
        val slop = 12f * v.resources.displayMetrics.density
        val key = KeyboardViewHooks.tableOf(v)?.keyAt(ev.x, ev.y, slop)
        var id = if (key == null) HOST else indexOf(s, key)
        if (key != null && id == HOST) {
            refreshKeys(v)
            id = indexOf(s, key)
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                if (id != s.hovered) {
                    val old = s.hovered
                    s.hovered = id
                    cancelHold()
                    if (old != HOST && !lift) sendKeyEvent(v, old, AccessibilityEvent.TYPE_VIEW_HOVER_EXIT)
                    if (id != HOST) {
                        Haptic.tick()
                        Sound.play("key")
                        speakKey(v, s, id)
                        if (!focusHost) scheduleHold(v, s.keys[id])
                    }
                }
            }
            MotionEvent.ACTION_HOVER_EXIT -> {
                val old = s.hovered
                s.hovered = HOST
                if (old != HOST && !lift) sendKeyEvent(v, old, AccessibilityEvent.TYPE_VIEW_HOVER_EXIT)
                cancelHold()
                val inside = ev.x >= 0 && ev.y >= 0 && ev.x < v.width && ev.y < v.height
                val k = s.keys.getOrNull(old)
                // 只有焦点保留模式由模块抬手输入；虚拟按键式由读屏自己在抬手时点击
                if (lift && inside && k != null && key != null && key.rect == k.rect) {
                    L.i("抬手输入「${k.speakable()}」")
                    tap(v, k)
                }
            }
        }
        // 没摸到键（候选栏区域）就不算处理，让下面的候选栏收到
        return key != null
    }

    /**
     * 键盘窗口根视图上的悬停（比键盘视图先收到）。正在长按删除或语音时由这里接管：
     * 语音时手指的移动原样转给豆包（左上滑撤回、右上滑发送），抬手松开；并吞掉悬停，读屏焦点不乱跳。
     * 返回 true 表示吞掉这个事件。
     */
    fun onRootHover(root: View, ev: MotionEvent): Boolean {
        if (!enabled) return false
        val loc = IntArray(2)
        root.getLocationOnScreen(loc)
        val rx = ev.x + loc[0]
        val ry = ev.y + loc[1]
        val k = holding
        val v = holdView
        if (v == null || (k == null && !holdIsVoice)) {
            return if (explorer) explore(root, ev, rx, ry) else false
        }
        // stale hold 自愈：语音界面没显示、按住已超 5 秒，多半释放路径被绕过，
        // 不清会吞掉一切悬停，候选抬手永远上不了屏
        if (holdIsVoice && !voiceShown(v) && SystemClock.uptimeMillis() - holdDownTime > 5000L) {
            L.a("语音：清除 stale 空格按住状态")
            cancelHold()
            current = null
            return if (explorer) explore(root, ev, rx, ry) else false
        }
        lastRawX = rx
        lastRawY = ry
        if (ev.actionMasked == MotionEvent.ACTION_HOVER_EXIT) {
            release(v, k, MotionEvent.ACTION_UP, rx, ry)
            if (k != null) state(v).hovered = HOST
            current = null
            return true
        }
        if (holdIsVoice && !voiceShown(v)) {
            if (!holdContains(v, k, rx, ry, padDp = FALLBACK_RADIUS_DP)) {
                // 语音还没开始就离开了空格（超出 16dp 容差）：取消并清掉 current，避免回 explore() 因 same(current) 静默卡在空格上
                cancelHold()
                current = null
                return if (explorer) explore(root, ev, rx, ry) else false
            }
            return true
        }
        if (holdIsVoice) {
            inject(v, holdDownTime, MotionEvent.ACTION_MOVE, rx, ry)
            checkVoiceZone(v)
            return true
        }
        // 删除：手指离开删除键就取消
        if (!holdContains(v, k, rx, ry)) {
            cancelHold()
            return if (explorer) explore(root, ev, rx, ry) else false
        }
        return true
    }

    // ---------------- 焦点保留模式：整个键盘窗口统一接管 ----------------

    /** 手指下面的东西：自绘键盘上的一个键，或者一个 Java 控件（候选词、工具栏按钮） */
    private class Target(val kb: View?, val key: Key?, val view: View?, val name: String) {
        val editor = Candidates.editorSessionSeq
        val snapshot = Candidates.snapshotSeq
        fun same(o: Target?): Boolean = o != null &&
            (if (key != null) o.key != null && o.kb === kb && o.key.rect == key.rect
            else o.key == null && o.name == name && (o.view === view || related(o.view, view)))

        private fun related(a: View?, b: View?): Boolean {
            if (a == null || b == null) return false
            var p: Any? = a.parent
            while (p is View) { if (p === b) return true; p = p.parent }
            p = b.parent
            while (p is View) { if (p === a) return true; p = p.parent }
            return false
        }
    }

    private var current: Target? = null
    private var exploredTarget = false
    private var pendingDigit: Runnable? = null

    fun cancelDigitSpeech() {
        pendingDigit?.let(main::removeCallbacks)
        pendingDigit = null
    }

    private fun announceExploredTarget(t: Target, first: Boolean) {
        if (first && KeyboardState.boardName == "数字键盘" && t.name.length == 1 && t.name[0] in '0'..'9' &&
            t.key?.mainName() == t.name && Config.b("quietQuickDigits") &&
            Config.i("typeMode") == io.github.doubaoa11y.ConfigSpec.TYPE_LIFT &&
            InputPrivacy.mayRead() && !InputPrivacy.isCurrentPassword()) {
            pendingDigit = Runnable {
                pendingDigit = null
                ServiceHooks.guarded("VirtualKeys.digitSpeech") {
                    if (current === t && t.editor == Candidates.editorSessionSeq && enabled &&
                        KeyboardState.boardName == "数字键盘") speakTargetName(t.name)
                }
            }.also { main.postDelayed(it, Config.i("digitSpeakDelayMs").coerceIn(60, 180).toLong()) }
        } else {
            speakTargetName(t.name)
        }
    }

    private fun explore(root: View, ev: MotionEvent, rx: Float, ry: Float): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_HOVER_ENTER) {
            cancelDigitSpeech()
            exploredTarget = false
            current = null
        } else if (ev.actionMasked == MotionEvent.ACTION_HOVER_EXIT) {
            cancelDigitSpeech()
            exploredTarget = false
        }
        if (inFocusArea(root, ry)) {
            // 工具栏上方（翻译栏、超级联想）：交给读屏焦点，模块不读、抬手不输入
            if (current != null) L.i("手指到了工具栏上方，交给读屏")
            cancelHold()
            current = null
            return false
        }
        val t = targetAt(root, rx, ry)
        if (inReaderPanel) {
            // 豆包菜单这类界面交给读屏
            cancelHold()
            current = null
            return false
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                if (scrollingSymbolBar && ev.actionMasked == MotionEvent.ACTION_HOVER_MOVE) {
                    val tol = 24f * root.resources.displayMetrics.density
                    if (kotlin.math.hypot(rx - scrollRx, ry - scrollRy) <= tol) return true
                    cancelScroll()
                }
                // 手指落在缝里、下面什么都没有：16dp 以内找最近的键或按钮，读它、抬手也输入它
                val t = t ?: if (missedAll) fallbackTarget(root, rx, ry) else null
                if (t == null) {
                    // 手指只是稍微滑出一点（按钮之间的空隙、小图标边上），先不放掉，抬手照样算
                    val c = current
                    if (c != null && !near(c, rx, ry)) {
                        cancelHold()
                        current = null
                    }
                    return true
                }
                if (t.same(current)) return true
                cancelHold()
                current = t
                lastAnnounce = SystemClock.uptimeMillis()
                if (EditPanel.isOpen) L.i("编辑面板打开时摸到「${t.name}」${if (t.key != null) "（键盘键）" else t.view?.javaClass?.simpleName ?: ""}")
                Haptic.tick()
                Sound.play(if (t.view?.javaClass?.simpleName?.contains("Candidate") == true) "scroll" else "key")
                announceExploredTarget(t, first = !exploredTarget)
                exploredTarget = true
                if (t.key != null && t.kb != null) {
                    scheduleHold(t.kb, t.key)
                    scheduleSymbolScroll(root, t.kb, t.key, rx, ry)
                } else if (t.view != null && isJavaSpaceView(t.view)) {
                    scheduleJavaSpaceHold(t.view)
                }
            }
            MotionEvent.ACTION_HOVER_EXIT -> {
                val c = current
                current = null
                cancelHold()
                // 手指往上滑出键盘：系统在键盘上边缘（里面几个像素）发“离开”，不是抬手。
                // 上边缘这一条里只有正好压在目标上才算抬手（候选词占满候选栏高度，照样能点），“附近”不算
                val candNear = c?.view != null && candidateItem(root, c.view) != null && near(c, rx, ry)
                if (c != null && nearTop(root, ry) && !(t != null && c.same(t)) && !candNear) {
                    L.i("手指滑出键盘上方，不输入「${c.name}」 y=${ry.toInt()}")
                    return true
                }
                if (c != null && ((t != null && c.same(t)) || (t == null && near(c, rx, ry)) || candNear)) {
                    if (c.key != null && c.kb != null) {
                        L.i("抬手输入「${c.name}」")
                        tap(c.kb, c.key)
                    } else if (c.view != null) {
                        L.i("抬手点击「${c.name}」 ${c.view.javaClass.simpleName}")
                        val item = candidateItem(root, c.view)
                        var word = if (item != null && Candidates.hasVisibleCandidates()) {
                            Candidates.current.singleOrNull { it.isNotBlank() && containsExactText(item, it) }
                                ?: Candidates.current.singleOrNull { it.isNotBlank() && matchesCandidateText(item, it) }
                        } else null
                        if (word == null && item != null && Candidates.hasVisibleCandidates()) {
                            // 重复词/截断多命中：按 item 在候选栏的宿主位置消歧
                            val bar = findCandidateScroll(root)
                            val pos = try {
                                de.robv.android.xposed.XposedHelpers.callMethod(bar, "getChildAdapterPosition", item) as? Int
                            } catch (_: Throwable) { null }
                            if (pos != null && pos >= 0) word = Candidates.wordAtHostPosition(pos)
                        }
                        L.a("候选抬手 item=${item?.javaClass?.simpleName} wordFound=${word != null} cand=${Candidates.current.size} pyLen=${Candidates.pinyin.length}")
                        if (item != null && word != null) {
                            Candidates.commitTouched(word, c.editor, c.snapshot)
                        } else if (isJavaSpaceView(c.view) && Candidates.needsExplicitCommit) {
                            Candidates.commit(gesture = false)
                        } else {
                            tapView(root, item ?: c.view)
                            Panels.focusIfOpened(root)
                        }
                    }
                }
            }
        }
        return true
    }


    // ---------------- 符号区域停留翻页 ----------------

    private class SymbolBar(
        val barRect: Rect,
        val vertical: Boolean,
        val keys: List<Key>,
    )

    private class BarScrollState(
        var startSnapshot: List<String>? = null,
        var blockedBackSnapshot: List<String>? = null,
        var blockedForwardSnapshot: List<String>? = null,
    )

    private var barBoardName: String = ""
    private val barStates = HashMap<String, BarScrollState>()
    private var scrollRunnable: Runnable? = null
    private var afterScrollRunnable: Runnable? = null
    private var scrollingSymbolBar = false
    private var scrollRx = 0f
    private var scrollRy = 0f

    private fun cancelScroll() {
        scrollRunnable?.let { main.removeCallbacks(it) }
        scrollRunnable = null
        afterScrollRunnable?.let { main.removeCallbacks(it) }
        afterScrollRunnable = null
        scrollingSymbolBar = false
    }

    private fun findSymbolBottomRow(table: DrawTable): SymbolBar? {
        if (KeyboardState.boardName != "符号键盘" || table.width <= 0 || table.height <= 0) return null
        val all = table.keys()
        val ret = all.firstOrNull { it.mainName() == "返回" && it.rect.top >= table.height * 2 / 3 }
        val rowTop = ret?.rect?.top ?: (table.height * 3 / 4)
        val barLeft = ret?.rect?.right ?: 0
        val barRight = table.width
        val row = all.filter { k ->
            k !== ret && k.mainName() != "返回" &&
                k.rect.centerY() >= rowTop && k.rect.bottom <= table.height + 16 &&
                k.rect.right > barLeft + 20 && k.rect.left < barRight - 20
        }.sortedBy { it.rect.left }
        if (row.size < 2) return null
        val top = row.minOf { it.rect.top }
        val bottom = row.maxOf { it.rect.bottom }
        return SymbolBar(Rect(barLeft, top, barRight, bottom), false, row)
    }

    private fun barKeysIn(table: DrawTable, barRect: Rect, vertical: Boolean): List<Key> {
        val all = table.keys()
        return if (vertical) {
            all.filter { it.inColumn && it.bg?.rect == barRect }.sortedBy { it.rect.top }
        } else {
            findSymbolBottomRow(table)?.keys ?: all.filter {
                (it.inRow && it.bg?.rect == barRect) ||
                    (barRect.contains(it.rect.centerX(), it.rect.centerY()) && it.rect != barRect)
            }.sortedBy { it.rect.left }
        }
    }

    private fun findSymbolBar(table: DrawTable, k: Key): SymbolBar? {
        if (k.inColumn) {
            val bg = k.bg ?: return null
            val col = barKeysIn(table, bg.rect, true)
            return if (col.size >= 2) SymbolBar(Rect(bg.rect), true, col) else null
        }
        findSymbolBottomRow(table)?.let { rowBar ->
            if (rowBar.keys.any { it.rect == k.rect }) return rowBar
        }
        val barRect = when {
            k.inRow -> k.bg?.rect
            else -> table.keys().firstOrNull {
                it.inRow && it.bg?.rect?.contains(k.rect.centerX(), k.rect.centerY()) == true
            }?.bg?.rect
        } ?: return null
        val row = barKeysIn(table, barRect, false)
        return if (row.size >= 2) SymbolBar(Rect(barRect), false, row) else null
    }

    private fun barStateFor(bar: SymbolBar, table: DrawTable, snapshot: List<String>): BarScrollState {
        val board = KeyboardState.boardName
        if (board != barBoardName) {
            barStates.clear()
            barBoardName = board
        }
        val key = "$board:${if (bar.vertical) "V" else "H"}"
        return barStates.getOrPut(key) {
            // 首次进入该键盘的符号区且首端无被裁切项时，记录为第一页，避免在第一页首项停留时误尝试向上/左翻页
            val clippedBefore = table.hasClippedEdge(bar.barRect, bar.vertical, before = true)
            BarScrollState(startSnapshot = if (clippedBefore) null else snapshot)
        }
    }

    /**
     * 数字/九键左侧符号栏（竖向）与符号键盘底部分类栏（横向）：
     * 手指停在首尾按键超过设定时间后自动翻页，翻完读出手指下面的新项；
     * 已在第一页首项或已到达尾页边界时不尝试翻页，避免重复朗读死循环。
     */
    private fun scheduleSymbolScroll(root: View, kb: View, k: Key, rx: Float, ry: Float) {
        if (!Config.b("symbolScroll")) return
        // 热路径提前挡掉：符号栏只存在于「符号键盘」里，以及竖长/横长的滚动格里。
        // 普通字母键盘上这一整段（findSymbolBar → barKeysIn → 遍历全表）纯属白跑，
        // 实测占每次摸键约 220us。判据只是三个字段读，不会漏掉真正的符号栏。
        if (KeyboardState.boardName != "符号键盘" && !k.inColumn && !k.inRow) return
        val table = KeyboardViewHooks.tableOf(kb) ?: return
        val bar = findSymbolBar(table, k) ?: return
        val first = bar.keys.first()
        val last = bar.keys.last()
        val dir = when {
            k.rect == last.rect -> -1   // 末项：向后翻（竖栏上拖看下面，横栏左拖看右边）
            k.rect == first.rect -> 1   // 首项：向前翻（竖栏下拖看上面，横栏右拖看左边）
            else -> return
        }
        val snapshot = bar.keys.map { it.speakable() }
        val st = barStateFor(bar, table, snapshot)
        if (dir > 0) {
            val clippedBefore = table.hasClippedEdge(bar.barRect, bar.vertical, before = true)
            if (!clippedBefore && (snapshot == st.startSnapshot || snapshot == st.blockedBackSnapshot)) {
                L.i("符号栏已在第一页，不尝试向${if (bar.vertical) "上" else "左"}翻页")
                return
            }
        } else {
            val clippedAfter = table.hasClippedEdge(bar.barRect, bar.vertical, before = false)
            if (!clippedAfter && snapshot == st.blockedForwardSnapshot) {
                L.i("符号栏已在最后一页，不尝试向${if (bar.vertical) "下" else "右"}翻页")
                return
            }
        }
        val holdMs = Config.i("symbolScrollMs").toLong().coerceIn(500, 5000)
        val r = Runnable {
            scrollRunnable = null
            try {
                val curTable = KeyboardViewHooks.tableOf(kb) ?: return@Runnable
                val curBar = findSymbolBar(curTable, k) ?: bar
                val beforeNames = curBar.keys.map { it.speakable() }
                scrollingSymbolBar = true
                scrollRx = rx
                scrollRy = ry
                dragBar(kb, curBar.barRect, curBar.vertical, dir)
                val after = Runnable {
                    afterScrollRunnable = null
                    scrollingSymbolBar = false
                    try {
                        val newTable = KeyboardViewHooks.tableOf(kb)
                        val afterNames = if (newTable != null) {
                            barKeysIn(newTable, curBar.barRect, curBar.vertical).map { it.speakable() }
                        } else emptyList()
                        if (afterNames.isEmpty() || afterNames == beforeNames) {
                            if (dir > 0) st.blockedBackSnapshot = beforeNames
                            else st.blockedForwardSnapshot = beforeNames
                            val dirLabel = if (curBar.vertical) (if (dir < 0) "向下" else "向上") else (if (dir < 0) "向右" else "向左")
                            L.i("符号栏${dirLabel}翻页未变化，已到达边界")
                            return@Runnable
                        }
                        if (dir > 0) st.blockedForwardSnapshot = null else st.blockedBackSnapshot = null
                        // 重新看手指下面是什么，读出来
                        current = null
                        val t = targetAt(root, rx, ry) ?: return@Runnable
                        current = t
                        lastAnnounce = SystemClock.uptimeMillis()
                        Haptic.tick()
                        Sound.play("scroll")
                        Speaker.speak(t.name)
                        if (t.key != null && t.kb != null) scheduleSymbolScroll(root, t.kb, t.key, rx, ry)
                    } catch (e: Throwable) {
                        L.hookError("VirtualKeys.afterScroll", e)
                    }
                }
                afterScrollRunnable = after
                main.postDelayed(after, 450)
            } catch (e: Throwable) {
                scrollingSymbolBar = false
                L.hookError("VirtualKeys.symbolScroll", e)
            }
        }
        scrollRunnable = r
        main.postDelayed(r, holdMs)
    }

    /** 在符号栏上模拟一次拖动，距离是半栏高（竖栏）或半栏宽（横栏） */
    private fun dragBar(kb: View, bar: Rect, vertical: Boolean, dir: Int) {
        val vl = IntArray(2)
        kb.getLocationOnScreen(vl)
        val down = SystemClock.uptimeMillis()
        val steps = 8
        if (vertical) {
            val x = vl[0] + bar.exactCenterX()
            val dist = bar.height() * 0.5f
            val y0 = vl[1] + bar.exactCenterY() - dir * dist / 2
            L.i("符号栏${if (dir < 0) "向下" else "向上"}翻页")
            inject(kb, down, MotionEvent.ACTION_DOWN, x, y0)
            for (i in 1..steps) {
                val y = y0 + dir * dist * i / steps
                main.postDelayed({
                    try {
                        inject(kb, down, MotionEvent.ACTION_MOVE, x, y)
                        if (i == steps) inject(kb, down, MotionEvent.ACTION_UP, x, y)
                    } catch (e: Throwable) {
                        L.hookError("VirtualKeys.drag", e)
                    }
                }, (i * 16).toLong())
            }
        } else {
            val y = vl[1] + bar.exactCenterY()
            val dist = bar.width() * 0.5f
            val x0 = vl[0] + bar.exactCenterX() - dir * dist / 2
            L.i("符号栏${if (dir < 0) "向右" else "向左"}翻页")
            inject(kb, down, MotionEvent.ACTION_DOWN, x0, y)
            for (i in 1..steps) {
                val x = x0 + dir * dist * i / steps
                main.postDelayed({
                    try {
                        inject(kb, down, MotionEvent.ACTION_MOVE, x, y)
                        if (i == steps) inject(kb, down, MotionEvent.ACTION_UP, x, y)
                    } catch (e: Throwable) {
                        L.hookError("VirtualKeys.drag", e)
                    }
                }, (i * 16).toLong())
            }
        }
    }

    /** 上一次触摸是不是落在交给读屏的界面里 */
    private var inReaderPanel = false

    /**
     * 按界面层次从上往下找手指下面的东西：盖在上面的先找到。
     * 自绘键盘只在摸到键时才算（它盖着候选栏，候选栏区域没有键）。
     */
    private fun targetAt(root: View, rx: Float, ry: Float): Target? {
        inReaderPanel = false
        inHandwrite = false
        missedAll = false
        val hit = findTop(root, rx, ry)
        if (hit == null) {
            missedAll = true
            return null
        }
        if (hit === PANEL || hit === BLOCK) return null
        if (hit === HANDWRITE) {
            inHandwrite = true
            return Target(null, null, null, "手写区")
        }
        if (hit is Target) return hit
        var v = hit as View
        // 按钮里的文字、图标：统一用可点的父控件，手指在图标和文字之间移动不会重复朗读
        if (!(v.isClickable || v.isLongClickable)) {
            var p = v.parent
            var depth = 0
            val quarter = root(v).let { it.width * it.height } / 4
            while (p is View && depth < 3) {
                if ((p.isClickable || p.isLongClickable) && p.width * p.height <= quarter &&
                    !(p is android.widget.AdapterView<*>) && p.javaClass.simpleName != "RecyclerView") {
                    v = p
                    break
                }
                p = p.parent
                depth++
            }
        }
        // 编辑面板按钮之间的缝：落在底板上就取最近的按钮，不读整个面板
        if (EditPanel.isBackdrop(v)) v = EditPanel.nearestButton(rx, ry) ?: return null
        // 整条可点的容器（工具栏上的剪贴板条）里只有一个带文字的可点项目：点那个项目，不点容器中间的空白
        val javaSpace = resolveJavaSpaceView(v)
        if (javaSpace != null) {
            v = javaSpace
        } else if (v is android.view.ViewGroup) {
            onlyClickableChild(v)?.let { v = it }
        }
        val name = ViewA11yHooks.spokenName(v) ?: return null
        return Target(null, null, v, name)
    }

    /**
     * 上一次 targetAt 什么都没找到（落在缝里）。被面板挡住（BLOCK）、交给读屏、
     * 手写区、找到了但没名字的控件都不算，这些情况不兜底，免得读出被盖住的键。
     */
    private var missedAll = false

    private const val FALLBACK_RADIUS_DP = 16f

    /**
     * 落指死区兜底：手指落在键与键、按钮与按钮之间的缝里时，在 16dp 以内找最近的目标。
     * 键用 DrawTable.nearest 跨键盘视图找；按钮只找真正在外面（距离大于 0）的可点有名控件。
     * 16dp 比键行距的一半小，不会跨行配错；更远的地方照旧不出声。
     */
    private fun fallbackTarget(root: View, rx: Float, ry: Float): Target? {
        if (EditPanel.isOpen || CustomToolbar.editing()) return null
        val radius = FALLBACK_RADIUS_DP * root.resources.displayMetrics.density
        val quarter = root.width.toLong() * root.height / 4
        var best: Target? = null
        var bestD = Float.MAX_VALUE
        // 工具栏上方交给读屏的东西不拿来兜底
        val barTop = if (focusAbove) toolbarTop(root) else null
        fun walk(v: View, depth: Int) {
            if (v.visibility != View.VISIBLE || v.alpha <= 0f) return
            if (Panels.isPanel(v) || isHandwrite(v)) return
            if (KeyboardViewHooks.kbClass?.isInstance(v) == true) {
                if (!v.isShown) return
                val loc = IntArray(2)
                v.getLocationOnScreen(loc)
                if (barTop != null && loc[1] + v.height <= barTop + 2) return
                val table = KeyboardViewHooks.tableOf(v) ?: return
                val hit = table.nearest(rx - loc[0], ry - loc[1], radius) ?: return
                if (hit.second < bestD) {
                    val name = keyDisplayName(hit.first, table.keys())
                    if (name.isNotBlank()) {
                        bestD = hit.second
                        best = Target(v, hit.first, null, name)
                    }
                }
                return
            }
            if ((v.isClickable || v.isLongClickable || isJavaSpaceView(v)) && v.width.toLong() * v.height <= quarter) {
                val loc = IntArray(2)
                v.getLocationOnScreen(loc)
                if (barTop != null && loc[1] + v.height <= barTop) return
                val dx = maxOf(0f, maxOf(loc[0] - rx, rx - (loc[0] + v.width)))
                val dy = maxOf(0f, maxOf(loc[1] - ry, ry - (loc[1] + v.height)))
                val d = kotlin.math.hypot(dx, dy)
                if (d > 0f && d <= radius && d < bestD) {
                    val name = ViewA11yHooks.spokenName(v)
                    if (name != null) {
                        bestD = d
                        best = Target(null, null, v, name)
                    }
                }
            }
            if (v is android.view.ViewGroup && depth < 10) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
            }
        }
        walk(root, 0)
        val b = best
        // 手指在缝里移动时每一下都会来，只在换了目标时记一行
        if (b?.name != lastFallback) {
            lastFallback = b?.name
            if (b != null) L.i("落在缝里，读最近的「${b.name}」 距 ${bestD.toInt()}px")
        }
        return b
    }

    private var lastFallback: String? = null

    private fun onlyClickableChild(g: android.view.ViewGroup): View? {
        var found: View? = null
        var count = 0
        fun walk(x: View) {
            if (count > 1 || x.visibility != View.VISIBLE) return
            if (x !== g && (x.isClickable || x.isLongClickable)) {
                if (hasText(x)) {
                    count++
                    found = x
                }
                return
            }
            if (x is android.view.ViewGroup) for (i in 0 until x.childCount) walk(x.getChildAt(i))
        }
        walk(g)
        return if (count == 1) found else null
    }

    private fun hasText(x: View): Boolean {
        if (x.visibility != View.VISIBLE) return false
        if (x is android.widget.TextView && !x.text.isNullOrBlank()) return true
        if (x is android.view.ViewGroup) for (i in 0 until x.childCount) if (hasText(x.getChildAt(i))) return true
        return false
    }

    private val PANEL = Any()
    private val BLOCK = Any()
    private val HANDWRITE = Any()

    /** 上一次查找落在手写区（手写键盘、手写找字的书写区域） */
    private var inHandwrite = false

    private fun isHandwrite(v: View) = v.javaClass.simpleName == "HandwriteView"

    /** 这次查找途中已经经过手写区：手写区下面的自绘键盘（被盖住的字母）不算 */
    private var hwSeen = false

    private fun findTop(root: View, rx: Float, ry: Float): Any? {
        hwSeen = false
        return find(root, rx, ry)
    }

    /**
     * 返回 Target（键）、View（控件）、PANEL（交给读屏）、BLOCK（挡住、不读）、HANDWRITE（手写区）或 null。
     * 手写区优先级最低：同一位置有工具栏按钮、候选字时先读它们，什么都没有才算手写区。
     */
    private fun find(v: View, rx: Float, ry: Float): Any? {
        // 只在根节点做一次 getLocationOnScreen，子树用父坐标 + child.left 递推。
        // 原来每个节点都调一次 getLocationOnScreen（内部要沿父链累加偏移），
        // 一次遍历 50 个节点就是 50 次跨语言调用 —— 实测这是查找耗时的主要来源。
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        return findAt(v, rx, ry, loc[0].toFloat(), loc[1].toFloat())
    }

    /**
     * v 的屏幕左上角已由调用方给出（px, py）。
     * 子节点坐标用它加上 child.left/top、translationX/Y 再减滚动量推导，不再调 JNI。
     * 有旋转/缩放的节点退回 getLocationOnScreen，保证语义一致。
     */
    private fun findAt(v: View, rx: Float, ry: Float, px: Float, py: Float): Any? {
        if (v.visibility != View.VISIBLE || v.alpha <= 0f) return null
        var x0 = px
        var y0 = py
        if (v.rotation != 0f || v.scaleX != 1f || v.scaleY != 1f) {
            val l2 = IntArray(2)
            v.getLocationOnScreen(l2)
            x0 = l2[0].toFloat()
            y0 = l2[1].toFloat()
        }
        if (!(rx >= x0 && ry >= y0 && rx < x0 + v.width && ry < y0 + v.height)) return null
        if (KeyboardViewHooks.kbClass?.isInstance(v) == true) {
            if (!v.isShown || hwSeen || EditPanel.isOpen || CustomToolbar.editing()) return null
            val slop = 12f * v.resources.displayMetrics.density
            val table = KeyboardViewHooks.tableOf(v) ?: return null
            val key = table.keyAt(rx - x0, ry - y0, slop) ?: return null
            val name = keyDisplayName(key, table.keys())
            return if (name.isBlank()) null else Target(v, key, null, name)
        }
        if (Panels.isPanel(v)) {
            Panels.note(v, triggerFocus = false)
            inReaderPanel = true
            return PANEL
        }
        if (isHandwrite(v)) {
            hwSeen = true
            return HANDWRITE
        }
        var weak: Any? = null
        if (v is android.view.ViewGroup) {
            for (i in v.childCount - 1 downTo 0) {
                val c = v.getChildAt(i)
                // 子节点屏幕坐标 = 父节点屏幕坐标 + child.left/top + 平移 - 父节点滚动量
                val cx = x0 + c.left + c.translationX - v.scrollX
                val cy = y0 + c.top + c.translationY - v.scrollY
                val r = findAt(c, rx, ry, cx, cy) ?: continue
                if (r === HANDWRITE) {
                    weak = HANDWRITE
                    continue
                }
                return r
            }
        }
        val texty = v is android.widget.TextView && !v.text.isNullOrBlank()
        val clickable = v.isClickable || v.isLongClickable
        // 表里有中文名的控件（手写键盘的删除图标等）即使不可点也算
        if (!texty && !clickable && ViewA11yHooks.mappedName(v) == null) return weak
        if (!texty && v.width * v.height > root(v).let { it.width * it.height } / 4) {
            // 铺满大半个键盘的可点容器：里面有内容（更多候选、菜单这类面板）就挡住下面的键盘，空的就当没有
            if (weak != null) return weak
            return if (v is android.view.ViewGroup && hasChildAt(v, rx, ry)) BLOCK else null
        }
        return v
    }

    private fun hasChildAt(g: android.view.ViewGroup, rx: Float, ry: Float): Boolean {
        for (i in 0 until g.childCount) {
            val c = g.getChildAt(i)
            if (c.visibility == View.VISIBLE && contains(c, rx, ry)) return true
        }
        return false
    }

    /** 屏幕坐标 ry 在键盘区域上边往下 12dp 以内，或者更上面 */
    private fun nearTop(root: View, ry: Float): Boolean {
        val cached = imeInputViewRef?.get()?.takeIf { it.isAttachedToWindow && it.rootView === root }
        val area = cached ?: run {
            if (imeInputViewId == 0) imeInputViewId = root.resources.getIdentifier("ime_inputview", "id", root.context.packageName)
            (if (imeInputViewId != 0) root.findViewById<View>(imeInputViewId) else null)?.also { imeInputViewRef = java.lang.ref.WeakReference(it) }
        } ?: return false
        if (!area.isShown || area.height <= 0) return false
        val loc = IntArray(2)
        area.getLocationOnScreen(loc)
        return ry < loc[1] + 12 * root.resources.displayMetrics.density
    }

    /** 手指在上一个目标附近（扩大 16dp） */
    private fun near(c: Target, rx: Float, ry: Float): Boolean {
        val r = Rect()
        val host = c.kb ?: c.view ?: return false
        val loc = IntArray(2)
        host.getLocationOnScreen(loc)
        if (c.key != null) r.set(c.key.rect) else r.set(0, 0, host.width, host.height)
        r.offset(loc[0], loc[1])
        val pad = (16 * host.resources.displayMetrics.density).toInt()
        r.inset(-pad, -pad)
        return r.contains(rx.toInt(), ry.toInt())
    }

    /**
     * 点是否落在控件内（hasChildAt 等路径在主线程调用）。
     *
     * 原实现每次 new IntArray(2) 并调 getLocationOnScreen。
     * 这里复用同一个数组，避免重复分配。语义完全不变。
     */
    private val locBuf = IntArray(2)

    private fun contains(v: View, rx: Float, ry: Float): Boolean {
        val loc = locBuf
        v.getLocationOnScreen(loc)
        return rx >= loc[0] && ry >= loc[1] && rx < loc[0] + v.width && ry < loc[1] + v.height
    }

    private fun root(v: View): View {
        var r = v
        while (true) {
            val p = r.parent as? View ?: return r
            r = p
        }
    }

    /** 模块合成点击后这段时间里，被点的控件发出的点击、获得焦点事件不交给读屏（免得读屏响点击声、把焦点挪过去） */
    @Volatile
    var quietUntil = 0L
        private set

    /** 往键盘窗口根视图送一次点击，和手指点一下一样 */
    private fun tapView(root: View, v: View) {
        noteInputActivity()
        val rl = IntArray(2)
        root.getLocationOnScreen(rl)
        val vl = IntArray(2)
        v.getLocationOnScreen(vl)
        val x = (vl[0] - rl[0] + v.width / 2f)
        val y = (vl[1] - rl[1] + v.height / 2f)
        val down = SystemClock.uptimeMillis()
        quietUntil = down + 600
        rootTouch(root, down, MotionEvent.ACTION_DOWN, x, y)
        main.postDelayed({
            try {
                rootTouch(root, down, MotionEvent.ACTION_UP, x, y)
            } catch (t: Throwable) {
                L.hookError("VirtualKeys.tapView", t)
            }
        }, 12)
    }

    private fun rootTouch(root: View, downTime: Long, action: Int, x: Float, y: Float) {
        val ev = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
        ev.source = InputDevice.SOURCE_TOUCHSCREEN
        injecting = true
        try {
            root.dispatchTouchEvent(ev)
        } finally {
            injecting = false
            ev.recycle()
        }
    }


    private fun indexOf(s: State, key: Key): Int {
        val i = s.keys.indexOfFirst { it.rect == key.rect }
        return if (i >= 0) i else HOST
    }

    private fun holdMsFor(k: Key): Long? {
        val n = k.mainName()
        return when {
            n == "删除" -> Config.i("deleteHoldMs").toLong().coerceIn(500, 5000)
            n == "空格" -> Config.i("spaceHoldMs").toLong().coerceIn(500, 5000)
            (n == "回车" || n == "发送") && explorer -> Config.i("enterHoldMs").toLong().coerceIn(500, 5000)
            else -> null
        }
    }

    /** 手指停在删除、空格或回车上：提前按下，让原生层长按在设定时间触发 */
    private fun scheduleHold(v: View, k: Key) {
        val total = holdMsFor(k) ?: return
        if (!Config.b("liftToType")) return
        // 有候选时空格是上屏用的，停留不开始语音；有联想词或暂存零声母 o 时删除键用于清空，停留不触发原生连续删字；
        // 被映射为左移/右移的键（如回车并入右移）也不触发停留长按
        if (k.mainName() == "空格" && (Candidates.composing || Candidates.singleMode)) return
        if (k.mainName() == "删除" && (Candidates.isAssociative || MicrosoftShuangpin.hasPendingZeroO())) return
        if (Candidates.navName(k, KeyboardViewHooks.tableOf(v)?.keys().orEmpty()) != null) return
        val isSpace = k.mainName() == "空格"
        val nativeDelay = if (isSpace) SPACE_LONG_PRESS_MS else NATIVE_LONG_PRESS_MS
        val r = Runnable {
            holdRunnable = null
            try {
                if (isSpace && (Candidates.composing || Candidates.singleMode)) return@Runnable
                holding = k
                holdView = v
                holdIsVoice = isSpace
                holdNativeDelayMs = nativeDelay
                if (holdIsVoice) spaceCancelUntil = 0L
                voiceZone = ""
                holdDownTime = SystemClock.uptimeMillis()
                val vl = IntArray(2)
                v.getLocationOnScreen(vl)
                lastRawX = vl[0] + k.rect.exactCenterX()
                lastRawY = vl[1] + k.rect.exactCenterY()
                L.i("停留按下「${k.speakable()}」，$nativeDelay 毫秒后原生长按")
                inject(v, holdDownTime, MotionEvent.ACTION_DOWN, lastRawX, lastRawY)
            } catch (t: Throwable) {
                L.hookError("VirtualKeys.hold", t)
            }
        }
        holdRunnable = r
        main.postDelayed(r, (total - nativeDelay).coerceAtLeast(0))
    }

    /** 手写键盘 Java 空格按钮停留长按：按豆包原生 175ms 触发语音 */
    private fun scheduleJavaSpaceHold(v: View) {
        if (!Config.b("liftToType")) return
        if (Candidates.composing || Candidates.singleMode) return
        val total = Config.i("spaceHoldMs").toLong().coerceIn(500, 5000)
        val r = Runnable {
            holdRunnable = null
            try {
                if (!v.isAttachedToWindow || !v.isShown) return@Runnable
                holding = null
                holdView = v
                holdIsVoice = true
                holdNativeDelayMs = SPACE_LONG_PRESS_MS
                spaceCancelUntil = 0L
                voiceZone = ""
                holdDownTime = SystemClock.uptimeMillis()
                val vl = IntArray(2)
                v.getLocationOnScreen(vl)
                lastRawX = vl[0] + v.width / 2f
                lastRawY = vl[1] + v.height / 2f
                L.i("停留按下手写「空格」，${SPACE_LONG_PRESS_MS} 毫秒后原生长按")
                inject(v, holdDownTime, MotionEvent.ACTION_DOWN, lastRawX, lastRawY)
            } catch (t: Throwable) {
                L.hookError("VirtualKeys.holdJavaSpace", t)
            }
        }
        holdRunnable = r
        main.postDelayed(r, (total - SPACE_LONG_PRESS_MS).coerceAtLeast(0))
    }

    private fun cancelHold() {
        cancelDigitSpeech()
        holdRunnable?.let { main.removeCallbacks(it) }
        holdRunnable = null
        cancelScroll()
        val v = holdView ?: run { holding = null; holdIsVoice = false; return }
        val k = holding
        if (k == null && !holdIsVoice) { holdView = null; return }
        if (holdIsVoice && !voiceShown(v)) {
            // 语音还没弹出时手指离开空格：
            // 1) 发 ACTION_CANCEL（不能发 ACTION_MOVE + ACTION_UP，否则豆包会把短按空格+上滑抬手当成点按，误上屏一个空格）；
            // 2) 短暂拦截迟到的 StartAsrOnSpaceLPress，若录音刚启动则主动停掉，避免语音卡住；
            // 3) 兜底保留 adoptVoiceLater，万一后续仍弹出语音面板，由模块接回控制。
            val down = holdDownTime
            val nativeDelay = holdNativeDelayMs
            val now = SystemClock.uptimeMillis()
            spaceCancelUntil = now + nativeDelay + 300
            holding = null
            holdView = null
            holdIsVoice = false
            lastHoldEnd = now
            L.i("取消「${holdLabel(k)}」，语音还没开始，发取消事件，按住 ${now - down} 毫秒")
            inject(v, down, MotionEvent.ACTION_CANCEL, lastRawX, lastRawY)
            if (Voice.isRecording()) stopCancelledSpaceAsr("取消时已在录音")
            main.postDelayed({
                try {
                    if (holdView == null && SystemClock.uptimeMillis() < spaceCancelUntil &&
                        (Voice.isRecording() || voiceShown(v))) {
                        stopCancelledSpaceAsr("取消后延迟检查")
                    }
                } catch (t: Throwable) {
                    L.hookError("VirtualKeys.cancelVoiceCheck", t)
                }
            }, 120)
            adoptVoiceLater(v, k, down, nativeDelay)
            FullscreenMode.onCandidateStateChanged("空格语音取消")
            return
        }
        // 手指滑到别的键上：取消，不输入
        release(v, k, MotionEvent.ACTION_CANCEL, lastRawX, lastRawY)
    }

    private fun stopCancelledSpaceAsr(why: String) {
        try {
            Voice.discard()
        } catch (t: Throwable) {
            L.hookError("VirtualKeys.stopCancelledSpaceAsr.discard", t)
        }
        val c = JniHooks.jniClass ?: return
        val fn = de.robv.android.xposed.XposedHelpers.findMethodExactIfExists(
            c, "DoFunctionKey", Int::class.javaPrimitiveType!!
        )
        // 豆包 100~175ms 预录音阶段尚未进入 ASR（inAsr==false），AsrStopCommand 会提前返回，
        // 必须先调 KEY_STOP_RECORD(33) 中断 AudioRecord 预录音线程，防止占麦泄漏与下次 worker_stopping。
        val stopRecordKey = JniHooks.keyStopRecord
        if (fn != null && stopRecordKey != null) {
            try {
                fn.invoke(null, stopRecordKey)
                L.i("取消空格长按语音：调用 DoFunctionKey($stopRecordKey) 停预录音（$why）")
            } catch (t: Throwable) {
                L.hookError("VirtualKeys.stopCancelledSpaceAsr.stopRecord", t)
            }
        }
        try {
            val stop = de.robv.android.xposed.XposedHelpers.findMethodExactIfExists(
                c, "AsrStopCommand", Boolean::class.javaPrimitiveType!!, String::class.java
            )
            if (stop != null) {
                stop.invoke(null, true, "cancel")
                L.i("取消空格长按语音：调用 AsrStopCommand(true, cancel)（$why）")
                return
            }
            if (fn != null) {
                L.w("取消空格长按语音：AsrStopCommand 未找到，降级调用 DoFunctionKey(7)（$why）")
                fn.invoke(null, 7)
            }
        } catch (t: Throwable) {
            L.hookError("VirtualKeys.stopCancelledSpaceAsr", t)
        }
    }

    /**
     * 保险：取消后豆包还是开始了语音，没人按着就结束不了，触摸也全被语音界面占住。
     * 这时把语音接回来，当成手指还按着空格：下一次摸屏幕可以上滑撤回、发送，抬手结束。
     */
    private fun adoptVoiceLater(v: View, k: Key?, down: Long, nativeDelay: Long) {
        main.postDelayed({
            try {
                if (holdView != null || !voiceShown(v)) return@postDelayed
                L.w("取消空格后豆包仍开始了语音，接回语音控制")
                holding = k
                holdView = v
                holdIsVoice = true
                holdNativeDelayMs = nativeDelay
                voiceZone = ""
                holdDownTime = down
                Speaker.speak("正在语音输入，摸屏幕再抬手结束")
            } catch (t: Throwable) {
                L.hookError("VirtualKeys.adoptVoice", t)
            }
        }, nativeDelay + 600)
    }

    private fun release(v: View, k: Key?, action: Int, rawX: Float, rawY: Float) {
        val wasVoice = holdIsVoice
        if (wasVoice && action == MotionEvent.ACTION_UP) {
            checkVoiceZone(v)
        }
        holding = null
        holdView = null
        lastHoldEnd = SystemClock.uptimeMillis()
        // 删除松开在键中心；语音松开在手指位置（左上撤回、右上发送）
        var x = rawX
        var y = rawY
        if (!wasVoice && action == MotionEvent.ACTION_UP && k != null) {
            val vl = IntArray(2)
            v.getLocationOnScreen(vl)
            x = vl[0] + k.rect.exactCenterX()
            y = vl[1] + k.rect.exactCenterY()
        }
        L.i("${if (action == MotionEvent.ACTION_UP) "松开" else "取消"}「${holdLabel(k)}」，按住 ${SystemClock.uptimeMillis() - holdDownTime} 毫秒${if (wasVoice) "，区域=$voiceZone" else ""}")
        val cancelVoice = wasVoice && action == MotionEvent.ACTION_UP && isVoiceCancelZone(voiceZone)
        // 按住删除连续删完松手：多选里这一串删除已经把选中的文本删掉了，退出选择态
        if (!wasVoice && k?.mainName() == "删除" && action == MotionEvent.ACTION_UP) {
            EditActions.onKeyDelete()
        }
        inject(v, holdDownTime, action, x, y)
        holdIsVoice = false
        if (cancelVoice) try {
            Voice.discard()
        } catch (t: Throwable) {
            L.hookError("Voice.discard", t)
        }
        if (wasVoice) FullscreenMode.onCandidateStateChanged("语音结束")
    }

    internal fun resolveAsrLongPressView(v: View?): View? {
        if (v != null && KeyboardViewHooks.kbClass?.isInstance(v) == true) {
            try {
                (de.robv.android.xposed.XposedHelpers.getObjectField(v, "mAsrLongPressView") as? View)?.let { return it }
            } catch (_: Throwable) {
            }
        }
        return KeyboardViewHooks.asrLongPressView()
    }

    private fun voiceShown(kb: View): Boolean {
        val asr = resolveAsrLongPressView(kb) ?: return false
        return asr.visibility == View.VISIBLE && asr.isShown
    }

    private fun isVoiceCancelZone(zone: String): Boolean = VoiceZoneReader.isCancelZone(zone)

    /** 语音长按界面：手指滑进左右两个区域时朗读（底层反射与多版本字段映射委托给 VoiceZoneReader） */
    private fun checkVoiceZone(kb: View) {
        val reading = VoiceZoneReader.read(kb) ?: return
        val zone = reading.zone
        if (zone != voiceZone) {
            val first = voiceZone.isEmpty()
            voiceZone = zone
            if (!first && Config.b("voiceZoneHint")) Speaker.speak(zone)
            L.i(reading.debugInfo)
        }
    }

    /** 虚拟按键式：读屏抬手点击时，刚松开长按的不再重复输入 */
    fun justReleased(): Boolean = SystemClock.uptimeMillis() - lastHoldEnd < 400

    // ---------------- 合成触摸 ----------------

    private fun tap(v: View, k: Key) {
        KeyboardOps.cancelPendingSend()
        finishPendingPair()
        KeyboardOps.cancelOrganizeWatch()
        val name = k.mainName()
        if (name == "删除") Candidates.exitSingleMode()
        if (name == "删除" && MicrosoftShuangpin.hasPendingZeroO()) {
            MicrosoftShuangpin.onDelete()
            Sound.play("key")
            return
        }
        // 全屏：键盘区一打字，上半屏的编辑选项轮盘就回到“双击跳转行首行尾”那一项；
        // 删除键顺带看看多选是不是该退出了（选中的文本被删掉，编辑框里就没有选区了）
        if (fullscreenExplore) {
            if (name == "删除") EditActions.onKeyDelete() else EditOptions.keyTyped()
        }
        // 组字时底行空格两侧按键切换候选，空格上屏选中的候选
        val keys = KeyboardViewHooks.tableOf(v)?.keys().orEmpty()
        val keyResult = Candidates.onKey(k, keys)
        if (keyResult != Candidates.CommitResult.NATIVE_SPACE) {
            if (keyResult == Candidates.CommitResult.COMPLETED) Sound.play("double")
            return
        }
        // 删除键：有联想词（无拼音）时短按直接清空联想；有拼音时保留逐个删拼音；无候选时恢复原样删字
        if (name == "删除") {
            if (Candidates.isAssociative) {
                Sound.play("key")
                KeyboardOps.clearCandidate()
                return
            }
            if (MicrosoftShuangpin.onDelete()) {
                Sound.play("key")
                return
            }
            Candidates.manualDelete()
            Sound.play("key")
            press(v, k, 5)
            return
        }
        // 按所选双拼方案映射自然码键位。
        when (val sp = MicrosoftShuangpin.onKeyTap(k, keys)) {
            MicrosoftShuangpin.Action.Consume -> {
                Candidates.markTyping()
                return
            }
            is MicrosoftShuangpin.Action.Redirect -> {
                val target = keys.firstOrNull { it.mainName().equals(sp.targetKey, ignoreCase = true) && !it.inColumn && !it.inRow }
                if (target != null) {
                    Candidates.markTyping()
                    press(v, target, 5)
                    return
                }
            }
            is MicrosoftShuangpin.Action.EmitPair -> {
                val k1 = keys.firstOrNull { it.mainName().equals(sp.first, ignoreCase = true) && !it.inColumn && !it.inRow }
                val k2 = keys.firstOrNull { it.mainName().equals(sp.second, ignoreCase = true) && !it.inColumn && !it.inRow }
                if (k1 != null && k2 != null) {
                    Candidates.markTyping()
                    // 屏蔽第 1 键的中间单字母候选朗读（避免 oj 先闪读「啊」再读「安」），第 2 键 markTyping 会立刻解除屏蔽
                    Candidates.suppressSpeakFor(80)
                    val generation = MicrosoftShuangpin.generation
                    val editor = Candidates.editorSessionSeq
                    val connection = ViewA11yHooks.service?.currentInputConnection
                    fun valid() = generation == MicrosoftShuangpin.generation && editor == Candidates.editorSessionSeq &&
                        connection != null && ViewA11yHooks.service?.currentInputConnection === connection &&
                        v.isShown && v.isAttachedToWindow && A11yState.recording && enabled &&
                        !JniHooks.isEnglish && KeyboardState.boardName == "双拼键盘"
                    pressImmediately(v, k1)
                    pendingPair = Runnable {
                        if (valid()) {
                            val target = KeyboardViewHooks.tableOf(v)?.keys()?.firstOrNull {
                                it.mainName().equals(sp.second, true) && !it.inColumn && !it.inRow
                            } ?: k2
                            Candidates.markTyping()
                            pressImmediately(v, target)
                        }
                    }
                    main.postDelayed(pairRunner, 25)
                    return
                }
            }
            MicrosoftShuangpin.Action.Pass -> {}
        }
        // 打字：候选栏里接下来弹的候选归“打字”，全屏上半屏的左右滑才去动候选栏。
        // 移动光标之后弹的联想候选不算（见 Candidates.fromTyping），免得编辑文字时左右滑被吃掉。
        if ((name.length == 1 && name[0].isLetterOrDigit()) || multiLettersRegex.matches(name)) Candidates.markTyping()
        else if (name in nonTypingKeys) Candidates.reset("非输入键")
        // 按键音在手指摸到这个键的时候已经响过了（key_pressed，和参考实现一致），
        // 抬手输入时不再补一声，不然一次按键响两下
        press(v, k, 5)
    }

    /** 最近一次输入按键、最近一次摸到新目标并朗读的时间。输入后又摸到新键，就不再读上一个键带出来的候选 */
    @Volatile
    var lastKeyTap = 0L
        private set
    @Volatile
    var lastAnnounce = 0L
        private set

    /** 记录非自绘按键的输入活动（手写落笔、Java 按钮点击），避免 movedOnSinceTap 吞读手写首候选 */
    fun noteInputActivity() {
        lastKeyTap = SystemClock.uptimeMillis()
    }

    /** 上一个键输入之后，手指已经摸到别的键了 */
    fun movedOnSinceTap(): Boolean = lastAnnounce > lastKeyTap
    fun lastAnnounceAt(): Long = lastAnnounce

    private fun press(v: View, k: Key, ms: Long) {
        lastKeyTap = SystemClock.uptimeMillis()
        val vl = IntArray(2)
        v.getLocationOnScreen(vl)
        val x = vl[0] + k.rect.exactCenterX()
        val y = vl[1] + k.rect.exactCenterY()
        val down = SystemClock.uptimeMillis()
        inject(v, down, MotionEvent.ACTION_DOWN, x, y)
        main.postDelayed({
            try {
                inject(v, down, MotionEvent.ACTION_UP, x, y)
            } catch (t: Throwable) {
                L.hookError("VirtualKeys.up", t)
            }
        }, ms)
    }

    /** 送一个合成触摸事件。坐标按屏幕坐标给（豆包的语音界面用 rawX/rawY），再换算成键盘视图坐标 */
    private fun inject(v: View, downTime: Long, action: Int, rawX: Float, rawY: Float): Boolean {
        val ev = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, rawX, rawY, 0)
        ev.source = InputDevice.SOURCE_TOUCHSCREEN
        val vl = IntArray(2)
        v.getLocationOnScreen(vl)
        ev.offsetLocation(-vl[0].toFloat(), -vl[1].toFloat())
        injecting = true
        return try {
            v.dispatchTouchEvent(ev)
        } finally {
            injecting = false
            ev.recycle()
        }
    }

    /**
     * 触摸浏览关着时，键盘窗口根视图收到的手指触摸：按下、移动当成摸，抬起当成抬手。
     * 返回 true 表示吞掉（豆包收不到这次触摸，按键由模块合成）。
     */
    fun onRootTouch(root: View, ev: MotionEvent): Boolean {
        if (injecting || (ev.actionMasked == MotionEvent.ACTION_DOWN && (!enabled || !touchMode))) return false
        return handleRawTouch(root, ev)
    }

    /**
     * 全屏输入：键盘区的触摸由模块自己接管，不看读屏的触摸浏览是开是关。
     *
     * 这是 1.2.1 全屏重做的核心——全屏模式下模块自己就是一层触摸浏览，
     * 读屏被暂停、被关掉、甚至根本没装读屏，键盘区照样“摸到读键、抬手输入”。
     * 细节（停留删除、长按空格语音、手写区/豆包面板让路）和半屏那条路完全一致，走同一份代码。
     */
    fun onFullscreenTouch(root: View, ev: MotionEvent): Boolean {
        if (injecting) return false
        if (!Config.b("virtualKeys")) return false
        if (!A11yState.recording) return false
        return handleRawTouch(root, ev)
    }

    fun consumePendingDelete(root: View, ev: MotionEvent): Boolean {
        if (!A11yState.recording || !enabled || !MicrosoftShuangpin.hasPendingZeroO()) return false
        val loc = IntArray(2)
        root.getLocationOnScreen(loc)
        val hit = targetAt(root, ev.x + loc[0], ev.y + loc[1])
        if (inReaderPanel || hit?.key?.mainName() != "删除") return false
        cancelExplore()
        MicrosoftShuangpin.onDelete()
        KeyboardViewHooks.cancelModuleStream()
        speakTargetName("删除")
        return true
    }

    private fun handleRawTouch(root: View, ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            val loc = IntArray(2)
            root.getLocationOnScreen(loc)
            downX = ev.x
            downY = ev.y
            downTime = ev.downTime
            downRoot = root
            val rx = ev.x + loc[0]
            val ry = ev.y + loc[1]
            val hit = targetAt(root, rx, ry)
            val t = hit ?: if (missedAll) fallbackTarget(root, rx, ry) else null
            downInScroller = if (inHandwrite) inHorizontalScroller(root, rx, ry) else false
            if (inHandwrite && !downInScroller) {
                Candidates.markHandwriting()
                cancelHold()
                current = null
                return false
            }
            if (inReaderPanel) {
                // 豆包菜单、剪贴板、常用语：触摸浏览关着时完全用豆包原来的触摸
                cancelHold()
                current = null
                return false
            }
            // 空格、删除、回车默认由模块处理；
            // 设置里改成豆包原生操作时，整串触摸交给豆包。用逗号句号选了别的候选时，空格仍由模块上屏那个候选
            val javaSpace = if (t?.key == null) resolveJavaSpaceView(t?.view) else null
            val n = t?.key?.mainName() ?: if (javaSpace != null) "空格" else null
            val keyNav = t?.key != null && t.kb != null &&
                Candidates.navName(t.key, KeyboardViewHooks.tableOf(t.kb)?.keys().orEmpty()) != null
            val native = (n == "空格" && Config.b("nativeSpace") && !Candidates.needsExplicitCommit) ||
                (n == "删除" && Config.b("nativeDelete") && !Candidates.isAssociative) ||
                ((n == "回车" || n == "发送") && Config.b("nativeEnter") && !keyNav)
            if (native) {
                cancelHold()
                current = null
                lastKeyTap = SystemClock.uptimeMillis()
                if (n == "空格") {
                    KeyboardViewHooks.observeNativeSpace(t?.kb ?: javaSpace)
                    voiceZone = ""
                }
                // 删除交给豆包原生处理时，多选也该跟着退出：等原生删完再核对选区
                if (n == "删除") { Candidates.exitSingleMode(); MicrosoftShuangpin.noteHostDelete(); EditActions.onKeyDelete() }
                speakTargetName(n)
                L.i("直接触摸：$n 交给豆包原来的处理")
                return false
            }
        }
        val hoverAction = when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> MotionEvent.ACTION_HOVER_ENTER
            MotionEvent.ACTION_MOVE -> MotionEvent.ACTION_HOVER_MOVE
            MotionEvent.ACTION_UP -> MotionEvent.ACTION_HOVER_EXIT
            MotionEvent.ACTION_CANCEL -> {
                cancelExplore()
                return true
            }
            else -> return true // 第二根手指等，忽略
        }
        val hv = MotionEvent.obtain(ev.downTime, ev.eventTime, hoverAction, ev.x, ev.y, 0)
        return try {
            onRootHover(root, hv)
        } finally {
            hv.recycle()
        }
    }

    fun observeNativeSpace(kb: View, event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> checkVoiceZone(kb)
            MotionEvent.ACTION_UP -> {
                checkVoiceZone(kb)
                if (isVoiceCancelZone(voiceZone)) Voice.discard()
                lastKeyTap = SystemClock.uptimeMillis()
                voiceZone = ""
            }
            MotionEvent.ACTION_CANCEL -> voiceZone = ""
        }
    }

    // 触摸浏览关着时的横向滑动（候选栏左右翻）：按下时记下来，滑得快就整串交给豆包
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var downRoot: View? = null
    private var downInScroller = false

    /** 手指下面有能横向滚动的控件（候选栏、手写候选） */
    private fun inHorizontalScroller(root: View, rx: Float, ry: Float): Boolean {
        fun walk(v: View): Boolean {
            if (v.visibility != View.VISIBLE || !contains(v, rx, ry)) return false
            if (v.canScrollHorizontally(1) || v.canScrollHorizontally(-1)) return true
            if (v is android.view.ViewGroup) for (i in v.childCount - 1 downTo 0) if (walk(v.getChildAt(i))) return true
            return false
        }
        return walk(root)
    }

    // ---------------- 全屏手势用：按名字点键、按住空格说话 ----------------

    /** 找到读法（或主名字）是 name 的键，连同它所在的键盘视图 */
    private fun findKey(name: String): Pair<View, Key>? {
        val root = try {
            ViewA11yHooks.service?.window?.window?.decorView
        } catch (_: Throwable) {
            null
        } ?: return null
        val c = KeyboardViewHooks.kbClass ?: return null
        var found: Pair<View, Key>? = null
        fun walk(v: View) {
            if (found != null || v.visibility != View.VISIBLE) return
            if (c.isInstance(v)) {
                if (!v.isShown) return
                val t = KeyboardViewHooks.tableOf(v) ?: return
                val k = t.keys().firstOrNull { it.speakable() == name || it.mainName() == name }
                if (k != null) found = v to k
                return
            }
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(root)
        return found
    }

    /** 全屏手势：点键盘上某个名字的键（空格上屏、中英切换） */
    fun tapKeyNamed(name: String): Boolean {
        val (v, k) = findKey(name) ?: return false
        L.i("全屏手势：点击「${k.speakable()}」")
        tap(v, k)
        return true
    }

    /** 模拟豆包原生“在删除键上向左滑”清空候选栏 */
    fun swipeLeftDelete(onDispatched: () -> Unit): Boolean {
        val (v, k) = findKey("删除") ?: return false
        return try {
            val vl = IntArray(2)
            v.getLocationOnScreen(vl)
            val x0 = vl[0] + k.rect.exactCenterX()
            val y0 = vl[1] + k.rect.exactCenterY()
            val density = v.resources.displayMetrics.density
            val dist = maxOf(160f * density, k.rect.width() * 2.2f).coerceAtMost((x0 - vl[0] - 8f).coerceAtLeast(1f))
            val down = SystemClock.uptimeMillis()
            L.i("全屏手势：模拟左滑删除键（起点=${x0.toInt()},${y0.toInt()} 左滑=${dist.toInt()}px）")
            val editor = Candidates.editorSessionSeq
            val input = Candidates.inputSeq
            val ic = ViewA11yHooks.service?.currentInputConnection ?: return false
            fun deliver(action: Int, x: Float): Boolean = try {
                inject(v, down, action, x, y0)
            } catch (t: Throwable) {
                L.hookError("VirtualKeys.swipeLeftDelete", t)
                false
            }
            if (!deliver(MotionEvent.ACTION_DOWN, x0)) return false
            var ended = false
            for (step in 1..4) main.postDelayed({
                if (!ended) ServiceHooks.guarded("VirtualKeys.swipeLeftDelete") {
                    val valid = v.isAttachedToWindow && v.isShown && editor == Candidates.editorSessionSeq &&
                        input == Candidates.inputSeq && ic === ViewA11yHooks.service?.currentInputConnection
                    val action = when {
                        !valid -> MotionEvent.ACTION_CANCEL
                        step == 4 -> MotionEvent.ACTION_UP
                        else -> MotionEvent.ACTION_MOVE
                    }
                    ended = action != MotionEvent.ACTION_MOVE
                    val x = x0 - dist * minOf(step, 3) / 3f
                    if (deliver(action, x)) {
                        if (action == MotionEvent.ACTION_UP) onDispatched()
                    } else if (valid) {
                        ended = true
                        if (action == MotionEvent.ACTION_MOVE) deliver(MotionEvent.ACTION_CANCEL, x)
                        Speaker.speak("未能清空候选")
                    }
                }
            }, step * 5L)
            true
        } catch (t: Throwable) {
            L.hookError("VirtualKeys.swipeLeftDelete", t)
            false
        }
    }

    /** 全屏手势：点键盘窗口里的一个控件（菜单按钮这类） */
    fun tapViewOnScreen(root: View, v: View) = tapView(root, v)

    private var candScrollId = 0
    private var candEndingId = 0

    private fun findCandidateScroll(root: View): View? {
        if (candScrollId == 0) candScrollId = root.resources.getIdentifier("candidate_scroll", "id", root.context.packageName)
        return if (candScrollId != 0) root.findViewById(candScrollId) else null
    }

    private fun candidateItem(root: View, target: View): View? {
        val bar = findCandidateScroll(root) ?: return null
        var child = target
        while (child !== bar) {
            val parent = child.parent as? View ?: return null
            if (parent === bar) return child
            child = parent
        }
        return null
    }

    private var highlightedCandView: java.lang.ref.WeakReference<View>? = null
    private var originalForeground: android.graphics.drawable.Drawable? = null
    private val highlightListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) = Unit
        override fun onViewDetachedFromWindow(v: View) {
            if (highlightedCandView?.get() === v) restoreForeground()
        }
    }
    private fun restoreForeground() {
        highlightedCandView?.get()?.let {
            it.removeOnAttachStateChangeListener(highlightListener)
            if (it.foreground === candHighlightDrawable) it.foreground = originalForeground
        }
        highlightedCandView = null
        originalForeground = null
    }
    private var candHighlightGen = 0
    private var candHighlightDrawable: android.graphics.drawable.GradientDrawable? = null

    private fun highlightDrawable(ctx: android.content.Context): android.graphics.drawable.GradientDrawable {
        candHighlightDrawable?.let { return it }
        val d = ctx.resources.displayMetrics.density
        return android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = 8f * d
            setColor(0x332196F3)
            setStroke((2f * d).toInt().coerceAtLeast(2), 0xCC2196F3.toInt())
        }.also { candHighlightDrawable = it }
    }

    /** 清除候选栏选中高亮框，防止 RecyclerView 复用控件时残留 */
    fun clearCandidateHighlight() {
        candHighlightGen++
        restoreForeground()
    }

    private fun applyCandidateHighlight(rv: View, index: Int, word: String?, gen: Int) {
        if (gen != candHighlightGen || !rv.isShown) return
        restoreForeground()
        var target: View? = null
        try {
            val holder = de.robv.android.xposed.XposedHelpers.callMethod(rv, "findViewHolderForAdapterPosition", index)
            val item = holder?.let { de.robv.android.xposed.XposedHelpers.getObjectField(it, "itemView") as? View }
            if (item != null && (word == null || matchesCandidateText(item, word))) target = item
        } catch (t: Throwable) {
            L.hookError("VirtualKeys.applyCandidateHighlight", t)
        }
        if (target != null && target.visibility == View.VISIBLE) {
            try {
                originalForeground = target.foreground
                target.foreground = highlightDrawable(target.context)
                highlightedCandView = java.lang.ref.WeakReference(target)
                target.addOnAttachStateChangeListener(highlightListener)
            } catch (_: Throwable) {
            }
        }
    }

    private fun candidateMatchKind(v: View, word: String): CandidateTextMatch.Kind {
        if (v.visibility != View.VISIBLE) return CandidateTextMatch.Kind.NONE
        var best = CandidateTextMatch.Kind.NONE
        if (v is android.widget.TextView) {
            val k = CandidateTextMatch.match(v.text?.toString(), word)
            if (k == CandidateTextMatch.Kind.EXACT) return k
            if (k == CandidateTextMatch.Kind.TRUNCATED) best = k
        }
        val cd = v.contentDescription?.toString()
        if (!cd.isNullOrBlank()) {
            val k = CandidateTextMatch.match(cd, word)
            if (k == CandidateTextMatch.Kind.EXACT) return k
            if (k == CandidateTextMatch.Kind.TRUNCATED) best = k
        }
        if (v is android.view.ViewGroup) {
            for (i in 0 until v.childCount) {
                val k = candidateMatchKind(v.getChildAt(i), word)
                if (k == CandidateTextMatch.Kind.EXACT) return k
                if (k == CandidateTextMatch.Kind.TRUNCATED) best = k
            }
        }
        return best
    }

    private fun containsExactText(v: View, word: String): Boolean =
        candidateMatchKind(v, word) == CandidateTextMatch.Kind.EXACT

    private fun matchesCandidateText(v: View, word: String): Boolean =
        candidateMatchKind(v, word) != CandidateTextMatch.Kind.NONE

    private fun findMatchingCandidateItem(
        rv: android.view.ViewGroup,
        word: String,
        index: Int,
        exactPosition: Boolean,
    ): View? {
        val visible = (0 until rv.childCount).map { rv.getChildAt(it) }.filter {
            it.isShown && it.isEnabled && (!exactPosition ||
                de.robv.android.xposed.XposedHelpers.callMethod(rv, "getChildAdapterPosition", it) == index)
        }
        val exact = visible.filter { candidateMatchKind(it, word) == CandidateTextMatch.Kind.EXACT }
        if (exact.size == 1) return exact[0]
        if (exact.size > 1 && index >= 0) {
            exact.singleOrNull {
                de.robv.android.xposed.XposedHelpers.callMethod(rv, "getChildAdapterPosition", it) == index
            }?.let { return it }
        }
        val truncated = visible.filter { candidateMatchKind(it, word) == CandidateTextMatch.Kind.TRUNCATED }
        if (truncated.size == 1) return truncated[0]
        if (truncated.size > 1 && index >= 0) {
            return truncated.singleOrNull {
                de.robv.android.xposed.XposedHelpers.callMethod(rv, "getChildAdapterPosition", it) == index
            }
        }
        return null
    }

    /** 滑动选字时同步滚动豆包候选栏 RecyclerView，并为当前选中项叠加轻量高亮框 */
    fun scrollCandidateBarTo(index: Int, word: String? = null) {
        if (index < 0) return
        val root = try {
            ViewA11yHooks.service?.window?.window?.decorView
        } catch (_: Throwable) {
            null
        } ?: return
        val rv = findCandidateScroll(root) ?: return
        if (!rv.isShown) return
        var scrolled = false
        try {
            val lm = de.robv.android.xposed.XposedHelpers.callMethod(rv, "getLayoutManager")
            if (lm != null) {
                val m = de.robv.android.xposed.XposedHelpers.findMethodExactIfExists(
                    lm.javaClass, "scrollToPositionWithOffset",
                    Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!
                )
                if (m != null) {
                    m.invoke(lm, index, 0)
                    scrolled = true
                }
            }
        } catch (_: Throwable) {
        }
        if (!scrolled) {
            try {
                de.robv.android.xposed.XposedHelpers.callMethod(rv, "scrollToPosition", index)
            } catch (_: Throwable) {
            }
        }
        val gen = ++candHighlightGen
        rv.post { applyCandidateHighlight(rv, index, word, gen) }
    }

    /** 清空联想：直接点击豆包候选栏右侧的 candidate_ending（清空联想按钮） */
    fun candidateBarVisible(): Boolean {
        val root = ViewA11yHooks.service?.window?.window?.decorView ?: return true
        return findCandidateScroll(root)?.isShown == true
    }

    fun clickCandidateEnding(): Boolean {
        val root = try {
            ViewA11yHooks.service?.window?.window?.decorView
        } catch (_: Throwable) {
            null
        } ?: return false
        if (candEndingId == 0) candEndingId = root.resources.getIdentifier("candidate_ending", "id", root.context.packageName)
        val btn = (if (candEndingId != 0) root.findViewById<View>(candEndingId) else null) ?: return false
        if (btn.visibility != View.VISIBLE || !btn.isShown) return false
        quietUntil = SystemClock.uptimeMillis() + 600
        return btn.isEnabled && btn.isClickable && btn.performClick()
    }

    /** index 仅用于滚动提示。点击必须通过当前 adapter holder 和唯一词文复核。 */
    fun clickBoundCandidate(word: String, index: Int, valid: () -> Boolean,
        dispatch: (() -> Boolean) -> Unit, exactPosition: Boolean = false, failed: () -> Unit) {
        val root = ViewA11yHooks.service?.window?.window?.decorView
        val rv = root?.let { findCandidateScroll(it) } as? android.view.ViewGroup
        if (rv == null) { failed(); return }
        fun attempt(retries: Int) {
            if (!valid()) { failed(); return }
            try {
                if (!rv.isAttachedToWindow || !rv.isShown || rv.rootView !== root ||
                    ViewA11yHooks.service?.window?.window?.decorView !== root) { failed(); return }
                val item = findMatchingCandidateItem(rv, word, index, exactPosition)
                if (item != null) {
                    val position = de.robv.android.xposed.XposedHelpers.callMethod(rv, "getChildAdapterPosition", item) as Int
                    val holder = if (position >= 0) de.robv.android.xposed.XposedHelpers.callMethod(rv,
                        "findViewHolderForAdapterPosition", position) else null
                    if (holder != null && de.robv.android.xposed.XposedHelpers.getObjectField(holder, "itemView") === item) {
                        dispatch {
                            // ours.16：照官方 views.f 路——对内层候选 view 合成
                            // DOWN/UP 触摸，绝不 wrapper performClick（lm.g 守
                            // 无障碍焦点、静默吞点击，见 CandidateCommitPolicy）。
                            val inner = (item as? android.view.ViewGroup)
                                ?.takeIf { it.childCount > 0 }?.getChildAt(0)
                                ?.takeIf { it.width > 0 && it.height > 0 && it.isShown }
                            val mode = CandidateCommitPolicy.dispatch(
                                hasInnerChild = inner != null,
                                wrapperClickable = item.isClickable,
                            )
                            val target = if (mode == CandidateCommitPolicy.Dispatch.TOUCH_INNER) inner!! else item
                            L.a("候选上屏派发 mode=$mode target=${target.javaClass.simpleName} index=$index")
                            val now = SystemClock.uptimeMillis()
                            fun send(action: Int): Boolean {
                                val ev = MotionEvent.obtain(
                                    now, now, action,
                                    target.width / 2f, target.height / 2f, 0,
                                )
                                return try { target.dispatchTouchEvent(ev) } finally { ev.recycle() }
                            }
                            injecting = true
                            try {
                                if (!send(MotionEvent.ACTION_DOWN)) {
                                    send(MotionEvent.ACTION_CANCEL); false
                                } else if (valid() && item.parent === rv && matchesCandidateText(item, word) &&
                                    (!exactPosition || de.robv.android.xposed.XposedHelpers.callMethod(rv, "getChildAdapterPosition", item) == index))
                                    send(MotionEvent.ACTION_UP)
                                else { send(MotionEvent.ACTION_CANCEL); false }
                            } finally {
                                injecting = false
                            }
                        }
                        return
                    }
                }
                if (retries == 0) {
                    L.i("候选点击未命中：index=$index exact=$exactPosition childCount=${rv.childCount}")
                    failed()
                    return
                }
                scrollCandidateBarTo(index, word)
                main.postDelayed({ attempt(retries - 1) }, 45)
            } catch (t: Throwable) { L.hookError("VirtualKeys.clickBoundCandidate", t); failed() }
        }
        attempt(3)
    }

    private var pendingPair: Runnable? = null
    private val pairRunner = Runnable { finishPendingPair() }
    private fun finishPendingPair() {
        main.removeCallbacks(pairRunner)
        val task = pendingPair
        pendingPair = null
        if (task != null) ServiceHooks.guarded("双拼补发") { task.run() }
    }
    private fun findVisibleView(match: (View) -> Boolean): View? {
        val root = try {
            ViewA11yHooks.service?.window?.window?.decorView
        } catch (_: Throwable) {
            null
        } ?: return null
        fun walk(v: View): View? {
            if (v.visibility != View.VISIBLE || !v.isShown) return null
            if (match(v) && v.width > 0 && v.height > 0) return v
            if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))?.let { return it }
            }
            return null
        }
        return walk(root)
    }

    private fun findJavaSpaceView(): View? = findVisibleView(::isJavaSpaceView)
    private fun findJavaDeleteView(): View? = findVisibleView(::isJavaDeleteView)

    private fun pressViewImmediately(v: View) {
        lastKeyTap = SystemClock.uptimeMillis()
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        val x = loc[0] + v.width / 2f
        val y = loc[1] + v.height / 2f
        val now = SystemClock.uptimeMillis()
        inject(v, now, MotionEvent.ACTION_DOWN, x, y)
        inject(v, now, MotionEvent.ACTION_UP, x, y)
    }

    fun pressCandidateSpace(): Boolean {
        val found = findKey("空格")
        if (found != null) {
            pressImmediately(found.first, found.second)
            return true
        }
        val javaSpace = findJavaSpaceView() ?: return false
        pressViewImmediately(javaSpace)
        return true
    }
    fun pressCandidateDelete(): Boolean {
        val found = findKey("删除")
        if (found != null) {
            pressImmediately(found.first, found.second)
            return true
        }
        val javaDelete = findJavaDeleteView() ?: return false
        pressViewImmediately(javaDelete)
        return true
    }
    private fun pressImmediately(v: View, k: Key) {
        lastKeyTap = SystemClock.uptimeMillis()
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        val x = loc[0] + k.rect.exactCenterX()
        val y = loc[1] + k.rect.exactCenterY()
        val now = SystemClock.uptimeMillis()
        inject(v, now, MotionEvent.ACTION_DOWN, x, y)
        inject(v, now, MotionEvent.ACTION_UP, x, y)
    }

    /**
     * 全屏手势的语音输入：第一次执行按下空格并一直按着（豆包开始录音），
     * 第二次执行松开（结束录音）。说话期间手指不用按着屏幕。
     */
    fun toggleVoice(): Boolean {
        val hv = holdView
        if (hv != null && holdIsVoice) {
            L.i("全屏手势：松开空格结束语音")
            release(hv, holding, MotionEvent.ACTION_UP, lastRawX, lastRawY)
            return false
        }
        if (hv != null) cancelHold()
        val found = findKey("空格")
        if (found != null) {
            val (v, k) = found
            val vl = IntArray(2)
            v.getLocationOnScreen(vl)
            holding = k
            holdView = v
            holdIsVoice = true
            holdNativeDelayMs = SPACE_LONG_PRESS_MS
            spaceCancelUntil = 0L
            voiceZone = ""
            holdDownTime = SystemClock.uptimeMillis()
            lastRawX = vl[0] + k.rect.exactCenterX()
            lastRawY = vl[1] + k.rect.exactCenterY()
            L.i("全屏手势：按下空格开始语音")
            inject(v, holdDownTime, MotionEvent.ACTION_DOWN, lastRawX, lastRawY)
            return true
        }
        val javaSpace = findJavaSpaceView() ?: run {
            Speaker.speak("没找到空格键")
            return false
        }
        val vl = IntArray(2)
        javaSpace.getLocationOnScreen(vl)
        holding = null
        holdView = javaSpace
        holdIsVoice = true
        holdNativeDelayMs = SPACE_LONG_PRESS_MS
        spaceCancelUntil = 0L
        voiceZone = ""
        holdDownTime = SystemClock.uptimeMillis()
        lastRawX = vl[0] + javaSpace.width / 2f
        lastRawY = vl[1] + javaSpace.height / 2f
        L.i("全屏手势：按下手写空格开始语音")
        inject(javaSpace, holdDownTime, MotionEvent.ACTION_DOWN, lastRawX, lastRawY)
        return true
    }

    /** 正在按住空格说话（全屏模式退出、键盘收起时要松开） */
    fun voiceHeld(): Boolean = holdView != null && holdIsVoice

    /** 松开按住的空格（兜底） */
    fun releaseVoice() {
        val hv = holdView ?: return
        if (!holdIsVoice) return
        release(hv, holding, MotionEvent.ACTION_UP, lastRawX, lastRawY)
    }

    /**
     * 撤掉当前这一次“摸键”：取消停留计时、松开已经按住的长按、忘掉摸到的键。
     * 全屏触摸层要用——第一根手指已经摸到键并开始朗读了，紧跟着又落下第二根手指（双指手势），
     * 这时要把第一根手指的事全撤掉，不能让它在抬手时把那个键打出去。
     */
    fun cancelExplore() {
        exploredTarget = false
        cancelHold()
        current = null
    }

    fun reset() {
        cancelDigitSpeech()
        current = null
        exploredTarget = false
        holdRunnable?.let { main.removeCallbacks(it) }
        holdRunnable = null
        cancelScroll()
        barStates.clear()
        barBoardName = ""
        holding = null
        holdView = null
        holdIsVoice = false
        holdNativeDelayMs = NATIVE_LONG_PRESS_MS
        spaceCancelUntil = 0L
        lastSpokenKeyName = ""
        lastSpokenKeyAt = 0L
        for (s in states.values) {
            s.hovered = HOST
            s.focused = HOST
        }
    }
}
