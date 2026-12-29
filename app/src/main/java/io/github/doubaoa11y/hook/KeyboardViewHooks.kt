package io.github.doubaoa11y.hook

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import de.robv.android.xposed.XposedHelpers
import java.lang.reflect.Field
import java.util.Collections
import java.util.WeakHashMap

/**
 * KeyboardView（C++ 自绘键盘）的 hook：
 * 记录原生层回调 Java 的每一次绘制，建立键位表；记录触摸和悬停。
 */
object KeyboardViewHooks {
    const val CLS = "com.bytedance.android.input.keyboard.KeyboardView"

    var kbClass: Class<*>? = null
        private set

    /** 翻译模式：键盘上方的翻译输入条（translate_view）最近一次是显示的。语音开始后豆包会临时把它藏起来 */
    @Volatile
    var translateShown = false
        private set
    private var fDirty: Field? = null
    private var fWindowName: Field? = null
    private var fNativeId: Field? = null
    private var asrViewRef: java.lang.ref.WeakReference<View>? = null

    /** KeyboardView 实例 → 绘制项表。只在主线程读写。 */
    private val tables = WeakHashMap<Any, DrawTable>()
    private val typefaceNames = Collections.synchronizedMap(WeakHashMap<Typeface, String>())
    private val drawTextDepth = object : ThreadLocal<IntArray>() {
        override fun initialValue() = IntArray(1)
    }
    private val main = Handler(Looper.getMainLooper())
    private var dumpSeq = 0
    private val dumpRunnable = Runnable { dumpChanged() }

    private var lastHoverKey: Key? = null
    private var lastHoverLabel: String? = null

    private val I = Int::class.javaPrimitiveType!!
    private val J = Long::class.javaPrimitiveType!!
    private val Z = Boolean::class.javaPrimitiveType!!

    fun install(cl: ClassLoader) {
        val c = Hooker.findClass(CLS, cl) ?: return
        kbClass = c
        fDirty = Hooker.field(c, "mDirty")
        fWindowName = Hooker.field(c, "mWindowName")
        fNativeId = Hooker.field(c, "mNativeViewId")

        // ---- 生命周期 ----
        Hooker.method(c, "CreateView", arrayOf(String::class.java, J, I, I), SafeHook("CreateView", after = { p ->
            L.i("CreateView 窗口=${p.args[0]} nativeId=${p.args[1]} 宽=${p.args[2]} 高=${p.args[3]}")
        }))
        Hooker.method(c, "SetNativeId", arrayOf(J, String::class.java), SafeHook("SetNativeId", after = { p ->
            L.i("SetNativeId 窗口=${p.args[1]} nativeId=${p.args[0]} 视图=${p.thisObject.hashCode()}")
            synchronized(tables) { tables[p.thisObject]?.windowName = p.args[1] as? String ?: "?" }
        }))
        Hooker.method(c, "showView", arrayOf(Z), SafeHook("showView", before = { p ->
            val w = windowName(p.thisObject)
            L.i("showView 窗口=$w 显示=${p.args[0]}")
            if (w == "translate_view") translateShown = p.args[0] == true
        }))
        Hooker.method(c, "onSizeChanged", arrayOf(I, I, I, I), SafeHook("onSizeChanged", after = { p ->
            L.i("onSizeChanged 窗口=${windowName(p.thisObject)} ${p.args[2]}x${p.args[3]} → ${p.args[0]}x${p.args[1]}")
        }))
        Hooker.method(c, "setAsrLongPressView", arrayOf(Hooker.findClassQuiet("com.bytedance.android.input.speech.view.AsrLongPressView", cl) ?: Any::class.java),
            SafeHook("setAsrLongPressView", after = { p ->
                (p.args.getOrNull(0) as? View)?.let { asrViewRef = java.lang.ref.WeakReference(it) }
                L.i("setAsrLongPressView 窗口=${windowName(p.thisObject)} view=${p.args[0]}")
            }))

        // ---- 绘制 ----
        Hooker.method(c, "onDraw", arrayOf(Canvas::class.java), SafeHook("onDraw",
            before = { p -> onDrawBefore(p.thisObject) },
            after = { p -> onDrawAfter(p.thisObject) }))

        // 公开的 drawText(…color…) 和 drawLinerGradientText 最终都调用私有的 9 参数 drawText。
        // 按名称 hook 全部 drawText，用嵌套深度只记录最外层一次，参数按类型取，版本变动也能用。
        Hooker.byName(c, "drawText", SafeHook("drawText",
            before = { p ->
                val d = drawTextDepth.get()!!
                d[0]++
                if (d[0] == 1) recordText(p.thisObject, p.args, "drawText")
            },
            after = { _ -> drawTextDepth.get()!![0]-- }))
        Hooker.byName(c, "drawLinerGradientText", SafeHook("drawLinerGradientText",
            before = { p ->
                val d = drawTextDepth.get()!!
                d[0]++
                if (d[0] == 1) recordText(p.thisObject, p.args, "drawLinerGradientText")
            },
            after = { _ -> drawTextDepth.get()!![0]-- }))
        Hooker.byName(c, "fillRect", SafeHook("fillRect", before = { p -> recordRect(p.thisObject, p.args) }))
        Hooker.byName(c, "drawImage", SafeHook("drawImage", before = { p -> recordImage(p.thisObject, p.args, "图片") }))
        Hooker.byName(c, "drawGif", SafeHook("drawGif", before = { p -> recordImage(p.thisObject, p.args, "动图") }))
        // 预览气泡：之后画的大字属于气泡，不能算进下面的键
        Hooker.byName(c, "drawTouchTipBubble", SafeHook("drawTouchTipBubble", before = { p ->
            if (!A11yState.recording) return@SafeHook
            table(p.thisObject).inPopup = true
            if (Config.b("logOtherDraw")) L.v("drawTouchTipBubble 窗口=${windowName(p.thisObject)} ${Fmt.args(p.args)}")
        }))
        for (name in listOf("drawRect", "drawCircle", "drawLine", "drawShadow",
            "playLottieAnimation", "stopLottieAnimation", "invalidateRect")) {
            Hooker.byName(c, name, SafeHook(name, before = { p ->
                if (A11yState.recording && Config.b("logOtherDraw")) {
                    L.v("$name 窗口=${windowName(p.thisObject)} ${Fmt.args(p.args)}")
                }
            }))
        }

        // 字体：Typeface 本身没有名字，在创建时记下名字
        Hooker.method(c, "createTypeFace", arrayOf(String::class.java, Z, I), SafeHook("createTypeFace", after = { p ->
            val tf = p.result as? Typeface ?: return@SafeHook
            val name = "${p.args[0]}/w${p.args[2]}${if (p.args[1] == true) "斜" else ""}"
            typefaceNames[tf] = name
            L.i("createTypeFace $name")
        }))

        // ---- 触摸 ----
        Hooker.method(c, "onTouchEvent", arrayOf(MotionEvent::class.java), SafeHook("onTouchEvent", before = { p ->
            val nativeContinuation = stream?.let {
                it.owner == Owner.NATIVE && !it.toolbarEditing && it.downTime == (p.args[0] as MotionEvent).downTime
            } == true
            if (!nativeContinuation && A11yState.recording && CustomToolbar.editing()) {
                p.result = true
                return@SafeHook
            }
            if (!A11yState.recording || !Config.b("logTouch")) return@SafeHook
            val ev = p.args[0] as MotionEvent
            val msg = "触摸 窗口=${windowName(p.thisObject)} ${Fmt.action(ev.action)} x=${ev.x.toInt()} y=${ev.y.toInt()} 键=「${keyLabelAt(p.thisObject, ev.x, ev.y)}」"
            if (ev.actionMasked == MotionEvent.ACTION_MOVE) L.v(msg) else L.i(msg)
        }))

        // 悬停：KeyboardView 没有重写 dispatchHoverEvent，hook ViewGroup 的再按类型过滤
        Hooker.method(ViewGroup::class.java, "dispatchHoverEvent", arrayOf(MotionEvent::class.java),
            SafeHook("dispatchHoverEvent", before = { p ->
                val v = p.thisObject
                if (!A11yState.active) return@SafeHook
                if (CustomToolbar.editing()) {
                    if (c.isInstance(v)) p.result = false
                    return@SafeHook
                }
                val ev = p.args[0] as MotionEvent
                if ((v as View).parent !is View) {
                    val imeRoot = try {
                        ViewA11yHooks.service?.window?.window?.decorView
                    } catch (_: Throwable) {
                        null
                    }
                    if (v !== imeRoot) return@SafeHook
                    if (Config.b("logTouch") && ev.actionMasked != MotionEvent.ACTION_HOVER_MOVE)
                        L.i("根悬停 ${Fmt.action(ev.action)} x=${ev.x.toInt()} y=${ev.y.toInt()} t=${ev.eventTime}")
                    // 整行工具栏在键盘顶边之上：悬停先 hit-test 芯片，命中归整行
                    if (SwitchButton.onRootHover(v as View, ev)) {
                        p.result = true
                        return@SafeHook
                    }
                    // 全屏输入：上半屏是模块的手势层，先交给它
                    if (FullscreenMode.onRootHover(v, ev)) {
                        p.result = true
                        return@SafeHook
                    }
                    // 键盘窗口根视图：长按删除或语音时由它接管（语音界面会盖住键盘）
                    if (VirtualKeys.onRootHover(v, ev)) p.result = true
                    return@SafeHook
                }
                if (c.isInstance(v)) {
                    if (Config.b("logTouch") || (Config.b("debugSpeak") && !VirtualKeys.enabled)) {
                        onHover(v, ev)
                    }
                    // 阶段 2：虚拟按键接管悬停，豆包原来的处理（把整个键盘当一个控件）不再执行
                    VirtualKeys.onHover(v as View, ev)?.let { p.result = it }
                }
            }))

        // 触摸浏览关着：手指触摸直接到键盘窗口，由模块当成摸和抬手处理
        Hooker.method(ViewGroup::class.java, "dispatchTouchEvent", arrayOf(MotionEvent::class.java),
            SafeHook("dispatchTouchEvent", before = { p ->
                val v = p.thisObject as View
                if (v.parent is View) return@SafeHook
                val e = p.args[0] as MotionEvent
                if (Config.b("logTouch") && e.actionMasked != MotionEvent.ACTION_MOVE) {
                    L.i("根触摸 ${Fmt.action(e.action)} x=${e.x.toInt()} y=${e.y.toInt()} t=${e.eventTime} 走触摸=${VirtualKeys.touchMode} 穿透=${TatansBridge.requested} 全屏=${FullscreenMode.active}")
                }
                val imeRoot = try {
                    ViewA11yHooks.service?.window?.window?.decorView
                } catch (_: Throwable) {
                    null
                }
                if (v !== imeRoot) return@SafeHook
                if (VirtualKeys.injecting) return@SafeHook
                val active = stream
                if (active?.root === v && active.downTime == e.downTime &&
                    (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL))
                    p.setObjectExtra("touch.end", active)
                if (routeTouch(v, e)) p.result = true
            }, after = { p ->
                val ended = p.getObjectExtra("touch.end") as? TouchStream ?: return@SafeHook
                if (stream === ended) stream = null
            }))

        // 虚拟按键节点
        Hooker.method(View::class.java, "getAccessibilityNodeProvider", arrayOf(),
            SafeHook("getAccessibilityNodeProvider", after = { p ->
                val v = p.thisObject
                if (c.isInstance(v)) VirtualKeys.providerFor(v as View)?.let { p.result = it }
            }))

        A11yState.onChange { on -> if (on && isEmpty()) requestFullRedraw("模块启用") }
    }

    private enum class Owner { NATIVE, KEYBOARD, FULLSCREEN, CONSUME, TOOLBAR }
    private class TouchStream(val root: View, val downTime: Long, var owner: Owner, val toolbarEditing: Boolean) {
        var voiceKeyboard: View? = null
        /** Owner.TOOLBAR 时整串流转发到的芯片 */
        var toolbarChip: View? = null
    }
    private var stream: TouchStream? = null

    fun observeNativeSpace(keyboard: View?) { stream?.voiceKeyboard = keyboard }
    fun cancelModuleStream() {
        stream?.let { if (it.owner != Owner.NATIVE) it.owner = Owner.CONSUME }
    }

    fun endTouchWindow() {
        stream = null
        VirtualKeys.cancelExplore()
        FullscreenTouch.reset()
    }

    private fun routeTouch(root: View, event: MotionEvent): Boolean {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            if (stream != null) {
                endTouchWindow()
                FullscreenMode.cancelGesture()
            }
            val editing = CustomToolbar.editing()
            // 整行工具栏芯片优先于手势/键盘/原生：DOWN 命中芯片，整串流归整行
            val toolbarChip = if (editing) null else SwitchButton.hitChip(root, event)
            val owner = when {
                editing -> Owner.NATIVE
                toolbarChip != null -> Owner.TOOLBAR
                FullscreenMode.active && FullscreenMode.wanted -> Owner.FULLSCREEN
                VirtualKeys.touchMode -> Owner.KEYBOARD
                else -> Owner.NATIVE
            }
            val next = TouchStream(root, event.downTime, owner, editing)
            next.toolbarChip = toolbarChip
            stream = next
            val handled = try {
                when {
                    !editing && toolbarChip == null && VirtualKeys.consumePendingDelete(root, event) -> {
                        next.owner = Owner.CONSUME
                        true
                    }
                    owner == Owner.TOOLBAR -> SwitchButton.forwardTouch(root, toolbarChip!!, event)
                    owner == Owner.FULLSCREEN -> FullscreenTouch.handleTouch(root, event)
                    owner == Owner.KEYBOARD -> VirtualKeys.onRootTouch(root, event)
                    else -> false
                }
            } catch (t: Throwable) {
                next.owner = Owner.NATIVE
                L.hookError("KeyboardViewHooks.touchDown", t)
                ServiceHooks.guarded("KeyboardViewHooks.cancelExplore") { VirtualKeys.cancelExplore() }
                false
            }
            if (!handled) next.owner = Owner.NATIVE
            return handled
        }
        val active = stream ?: return false
        if (active.root !== root || active.downTime != event.downTime) return false
        try {
            when (active.owner) {
                Owner.NATIVE -> active.voiceKeyboard?.let { VirtualKeys.observeNativeSpace(it, event) }
                Owner.KEYBOARD -> VirtualKeys.onRootTouch(root, event)
                Owner.FULLSCREEN -> FullscreenTouch.handleTouch(root, event)
                Owner.TOOLBAR -> active.toolbarChip?.let { SwitchButton.forwardTouch(root, it, event) }
                Owner.CONSUME -> Unit
            }
        } catch (t: Throwable) {
            L.hookError("KeyboardViewHooks.routeTouch", t)
            if (active.owner != Owner.NATIVE) {
                active.owner = Owner.CONSUME
                VirtualKeys.cancelExplore()
            }
        }
        return active.owner != Owner.NATIVE
    }

    // ---------------- 绘制记录 ----------------

    fun windowName(v: Any): String = try {
        fWindowName?.get(v) as? String ?: "?"
    } catch (_: Throwable) {
        "?"
    }

    private fun table(v: Any): DrawTable {
        val t = synchronized(tables) { tables.getOrPut(v) { DrawTable(windowName(v)) } }
        val view = v as View
        t.width = view.width
        t.height = view.height
        return t
    }

    private fun onDrawBefore(v: Any) {
        if (!A11yState.recording) return
        val t = table(v)
        val d = fDirty?.get(v) as? Rect ?: return
        if (d.isEmpty) return
        t.beginFrame(Rect(d))
        if (Config.b("logOtherDraw")) L.v("onDraw 开始 窗口=${t.windowName} 脏区=${Fmt.rect(d)}")
        inOnDraw = true
    }

    private var inOnDraw = false

    private fun onDrawAfter(v: Any) {
        inOnDraw = false
        if (!A11yState.recording) return
        val t = table(v)
        if (Config.b("logOtherDraw")) L.v("onDraw 结束 窗口=${t.windowName} 绘制项=${t.items.size}")
        val host = v as View
        if (VirtualKeys.enabled) {
            t.scheduleAccessibilityIfChanged(VirtualKeys.visibilityChanged(host)) { VirtualKeys.onTableChanged(host) }
        }
        if (t.dumpRevision != t.revision && Config.b("dumpAfterDraw")) {
            // 等绘制停下来 300 毫秒再输出，避免动画期间刷屏
            main.removeCallbacks(dumpRunnable)
            main.postDelayed(dumpRunnable, 300)
        }
    }

    private fun noteOutside(t: DrawTable, what: String) {
        if (!inOnDraw) {
            t.drawsOutsideOnDraw++
            if (t.drawsOutsideOnDraw <= 20 || t.drawsOutsideOnDraw % 500 == 0L) {
                L.i("注意：$what 发生在 onDraw 之外（第 ${t.drawsOutsideOnDraw} 次） 窗口=${t.windowName}")
            }
        }
    }

    private fun recordText(v: Any, args: Array<Any?>, src: String) {
        if (!A11yState.recording) return
        var text: String? = null
        var tf: Typeface? = null
        var rect: Rect? = null
        var size = 0
        var flags = 0
        var color = 0
        var ints = 0
        for (arg in args) when (arg) {
            is String -> if (text == null) text = arg
            is Typeface -> if (tf == null) tf = arg
            is Rect -> rect = arg
            is Int -> when (ints++) {
                0 -> size = arg
                1 -> flags = arg
                2 -> if (src == "drawText") color = arg
            }
        }
        if (text == null || rect == null) return
        val font = if (tf == null) "默认" else (typefaceNames[tf] ?: "未知字体@${Integer.toHexString(System.identityHashCode(tf))}")
        val t = table(v)
        noteOutside(t, src)
        val item = DrawItem(DrawItem.Kind.TEXT, Rect(rect), text, font, size, flags, color)
        t.add(item)
        if (Config.b("logDraw")) L.v("$src 窗口=${t.windowName} ${item.describe()}")
    }

    private fun recordRect(v: Any, args: Array<Any?>) {
        if (!A11yState.recording) return
        val r = Rect()
        var ints = 0
        var color = 0
        var radius: Float? = null
        for (arg in args) when (arg) {
            is Float -> if (radius == null) radius = arg
            is Int -> when (ints++) {
                0 -> r.left = arg
                1 -> r.top = arg
                2 -> r.right = arg
                3 -> r.bottom = arg
                4 -> color = arg
            }
        }
        if (ints < 5) return
        val t = table(v)
        noteOutside(t, "fillRect")
        val item = DrawItem(DrawItem.Kind.RECT, r, color = color, radius = radius ?: 0f)
        t.add(item)
        if (Config.b("logRect")) L.v("fillRect 窗口=${t.windowName} ${item.describe()} 参数=${Fmt.args(args)}")
    }

    private fun recordImage(v: Any, args: Array<Any?>, what: String) {
        if (!A11yState.recording) return
        val dst = args.lastOrNull { it is Rect } as? Rect ?: return
        val bmp = args.firstOrNull { it is Bitmap } as? Bitmap
        val extra = if (bmp != null) "$what ${bmp.width}x${bmp.height} id=${Integer.toHexString(System.identityHashCode(bmp))}" else what
        val t = table(v)
        noteOutside(t, what)
        val item = DrawItem(DrawItem.Kind.IMAGE, Rect(dst), extra = extra)
        t.add(item)
        if (Config.b("logOtherDraw")) L.v("$what 窗口=${t.windowName} ${item.describe()}")
    }

    // ---------------- 悬停和查键 ----------------

    private fun slop(v: Any): Float = 12f * ((v as View).resources.displayMetrics.density)

    private fun keyLabelAt(v: Any, x: Float, y: Float): String {
        val t = synchronized(tables) { tables[v] } ?: return "（无键位表）"
        return t.keyAt(x, y, slop(v))?.speakable() ?: "（无）"
    }

    private fun onHover(v: Any, ev: MotionEvent) {
        val t = synchronized(tables) { tables[v] }
        val key = t?.keyAt(ev.x, ev.y, slop(v))
        val label = key?.speakable()
        val changed = key?.rect != lastHoverKey?.rect || label != lastHoverLabel
        if (Config.b("logTouch")) {
            val msg = "悬停 窗口=${windowName(v)} ${Fmt.action(ev.action)} x=${ev.x.toInt()} y=${ev.y.toInt()} 键=「${label ?: "（无）"}」${if (key != null) Fmt.rect(key.rect) else ""}"
            if (ev.actionMasked == MotionEvent.ACTION_HOVER_MOVE && !changed) L.v(msg) else L.i(msg)
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                if (changed) {
                    lastHoverKey = key
                    lastHoverLabel = label
                    if (Config.b("debugSpeak") && !VirtualKeys.enabled && !label.isNullOrBlank()) Speaker.speak(label)
                }
            }
            MotionEvent.ACTION_HOVER_EXIT -> {
                lastHoverKey = null
                lastHoverLabel = null
            }
        }
    }

    // ---------------- 输出键位表 ----------------

    private fun dumpChanged() {
        val list = synchronized(tables) { tables.entries.map { it.key to it.value } }
        for ((v, t) in list) {
            if (t.dumpRevision == t.revision) continue
            t.dumpRevision = t.revision
            dumpOne(v, t, "重绘后", skipIfSame = true)
        }
    }

    private fun dumpOne(v: Any, t: DrawTable, reason: String, skipIfSame: Boolean) {
        val view = v as View
        t.width = view.width
        t.height = view.height
        val body = t.buildDump()
        if (skipIfSame && body == t.lastDumpText) return
        t.lastDumpText = body
        dumpSeq++
        L.i("==== 键位表 #$dumpSeq（$reason）可见=${view.isShown} 帧=${t.frames} onDraw外绘制=${t.drawsOutsideOnDraw} ====\n$body==== 键位表 #$dumpSeq 结束 ====")
    }

    /** 立即输出所有键盘视图的键位表（设置页“立即输出键位表”） */
    fun dumpAll(reason: String) {
        main.post {
            try {
                val list = synchronized(tables) { tables.entries.map { it.key to it.value } }
                if (list.isEmpty()) L.i("还没有键位表：请先弹出键盘并确认模块已启用")
                for ((v, t) in list) dumpOne(v, t, reason, skipIfSame = false)
            } catch (t: Throwable) {
                L.e("输出键位表失败", t)
            }
        }
    }

    /** 让原生层把每个键盘视图整个重画一遍，用于模块刚启用时补齐键位表 */
    fun requestFullRedraw(why: String) {
        main.post {
            try {
                val views = LinkedHashSet<Any>()
                val c = kbClass ?: return@post
                (XposedHelpers.getStaticObjectField(c, "sViewManager") as? Map<*, *>)?.values?.filterNotNull()?.let { views.addAll(it) }
                synchronized(tables) { views.addAll(tables.keys) }
                for (v in views) {
                    val view = v as View
                    if (view.width <= 0 || view.height <= 0) continue
                    table(v).clear()
                    XposedHelpers.callMethod(v, "invalidateRect", Rect(0, 0, view.width, view.height))
                }
                L.i("请求整屏重绘（$why），键盘视图 ${views.size} 个")
            } catch (t: Throwable) {
                L.e("请求重绘失败", t)
            }
        }
    }

    fun tableOf(v: Any): DrawTable? = synchronized(tables) { tables[v] }

    /** 获取当前豆包语音长按浮层（供手写等 Java 空格按钮读取语音区状态与判断是否已启动录音） */
    fun asrLongPressView(): View? {
        asrViewRef?.get()?.takeIf { it.isAttachedToWindow }?.let { return it }
        val list = synchronized(tables) { tables.keys.toList() }
        for (kb in list) {
            val asr = try {
                XposedHelpers.getObjectField(kb, "mAsrLongPressView") as? View
            } catch (_: Throwable) {
                null
            }
            if (asr != null && asr.isAttachedToWindow) {
                asrViewRef = java.lang.ref.WeakReference(asr)
                return asr
            }
        }
        return asrViewRef?.get()
    }

    fun isEmpty(): Boolean = synchronized(tables) { tables.values.all { it.items.isEmpty() } }

    fun status(): String {
        val list = synchronized(tables) { tables.entries.map { it.key to it.value } }
        return "键盘视图 ${list.size} 个：" + list.joinToString("；") { (v, t) ->
            "${t.windowName} ${t.width}x${t.height} 绘制项${t.items.size} 可见=${(v as View).isShown} id=${try { fNativeId?.get(v) } catch (_: Throwable) { "?" }}"
        }
    }
}
