package io.github.doubaoa11y.hook

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Rect
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityManager
import io.github.doubaoa11y.ConfigSpec

/**
 * 天坦读屏（com.android.tback）的输入法接口：把键盘区域设为“触摸穿透”，
 * 这块区域的触摸不走触摸浏览，直接交给输入法，模块按“触摸浏览关闭”的方式处理（按下滑动朗读、抬手输入），
 * 快速打字不会被读屏当成双击。打开菜单、剪贴板、定制工具栏这些用读屏焦点的界面时撤掉穿透。
 *
 * 和其他读屏的兼容：
 * - 只在天坦读屏是正在运行的读屏时连接；换成别的读屏就撤掉穿透、断开。
 * - 模块不靠“已经设了穿透”来判断怎么处理触摸，而是看实际收到什么：
 *   收到手指触摸就按触摸浏览关闭处理，收到悬停就按原来的触摸浏览处理。穿透没生效也不会摸不到键。
 *
 * 接口是按天坦读屏对外提供的绑定动作和方法编号调用的，没有用天坦的代码。
 *
 * 解说（com.nirenr.talkman）也支持同样的效果，但接口不同：它对外开放了一个广播，
 * 输入法显示时发 ACTION_INPUTMETHOD_SHOW 带上键盘区域，解说就把这块设为触摸浏览穿透。
 * 收起时不发 ACTION_INPUTMETHOD_HIDE：那样解说会把记着的区域清成“没有”，之后改用它自己的默认穿透区域，
 * 收起键盘后屏幕上按住就成了长按。收起时也发 SHOW，只是给一个空区域（左边 -1，其余 0），
 * 解说记着这个空区域，每次触摸结束重新设一遍，就不会穿透了。
 */
object TatansBridge {
    private const val PKG = "com.android.tback"
    private const val ACTION = "tatans.intent.action.IME_SERVICE"
    private const val DESCRIPTOR = "net.tatans.soundback.ITatansImeService"
    private const val CONN_DESCRIPTOR = "net.tatans.soundback.ITatansImeConnection"
    private const val TX_ON_INPUT_MODE_CHANGED = 2
    private const val TX_SET_PASS_THROUGH = 3
    private const val TX_CLIP_PUSH = 4
    private const val TX_PERFORM_CLICK = 7
    private const val TX_PERFORM_ACTION = 9
    private const val TX_SET_IME_CONNECTION = 10
    private const val ACTION_IME_EXPANDED = 10000
    private const val ACTION_IME_COLLAPSED = 10001
    private const val CONN_TX_GET_CLIP = 4
    private const val CONN_TX_IS_SHOWN = 5

    private const val TALKMAN = "com.nirenr.talkman"
    private const val TALKMAN_SHOW = "com.nirenr.talkman.ACTION_INPUTMETHOD_SHOW"
    private const val TALKMAN_RECT = "com.nirenr.talkman.EXTRA_RECT_DATA"

    private val main = Handler(Looper.getMainLooper())
    private val proxyUri: Uri = Uri.parse("content://${ConfigSpec.SETTINGS_AUTHORITY}/config")
    private val clientToken = Binder()
    @Volatile
    private var proxyHandler: Handler? = null
    // @Volatile：TX4 剪贴板推送在 ClipPush 后台线程读 remote/isConnected
    @Volatile
    private var remote: IBinder? = null

    /** 直连 binder 在手（TX4 只认直连；仅代理连接时为 false，见 sendClipPush） */
    val isConnected: Boolean get() = remote != null

    /** 当前走模块进程代理连接（记账区分用；代理路不推 TX4） */
    val viaProxyActive: Boolean get() = viaProxy
    private var ctx: Context? = null
    private var am: AccessibilityManager? = null
    private var binding = false
    private var bound = false
    @Volatile
    private var viaProxy = false
    @Volatile
    private var proxyConnecting = false
    private var retryAfter = 0L
    @Volatile private var connGeneration = 0L
    private var connection: ServiceConnection? = null
    // 以下两个字段只在 worker 上访问。null 表示远端可能已经部分执行。
    private var currentSuppressed: Boolean? = null
    private var currentArea: Rect? = null
    private data class Applied(val generation: Long, val area: Rect, val suppressed: Boolean)
    @Volatile private var applied: Applied? = null
    val readerEventsSuppressed: Boolean get() = visible && applied?.let {
        it.generation == connGeneration && it.suppressed && desired?.second == true
    } == true
    /** 已经发给解说的穿透区域与目标包名 */
    private val talkmanLastSent = Rect()
    private var talkmanLastPkg = TALKMAN
    /** 键盘窗口显示着（收起动画期间也算收起） */
    @Volatile private var visible = false

    /** 已经请求天坦把键盘区域设为穿透（手指触摸可能直接到输入法） */
    val requested: Boolean get() = (applied?.let { it.generation == connGeneration && !it.area.isEmpty } == true) || !talkmanLastSent.isEmpty

    /** 提供给天坦读屏挂 linkToDeath 的回调对象：进程意外退出时天坦读屏自动清零屏蔽状态 */
    private fun imeConnBinder(generation: Long) = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) {
                reply?.writeString(CONN_DESCRIPTOR)
                return true
            }
            if (code in 1..CONN_TX_IS_SHOWN) {
                data.enforceInterface(CONN_DESCRIPTOR)
                reply?.writeNoException()
                when (code) {
                    CONN_TX_GET_CLIP -> reply?.writeString("")
                    CONN_TX_IS_SHOWN -> reply?.writeInt(if (generation == connGeneration && readerEventsSuppressed) 1 else 0)
                }
                return true
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    private fun worker(): Handler {
        proxyHandler?.let { return it }
        synchronized(this) {
            proxyHandler?.let { return it }
            val t = HandlerThread("DoubaoA11yReaderBridge").apply { start() }
            return Handler(t.looper).also { proxyHandler = it }
        }
    }

    private fun canSeePackage(c: Context, pkg: String): Boolean {
        if (Build.SDK < 30) return true
        packageVisibleCache[pkg]?.let { return it }
        val visible = try {
            c.packageManager.getPackageInfo(pkg, 0)
            true
        } catch (_: Throwable) {
            false
        }
        packageVisibleCache[pkg] = visible
        return visible
    }

    private fun newConnection() = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (connection !== this || service == null) return
            binding = true
            val gen = ++connGeneration
            remote = service
            desired = null
            worker().post {
                currentSuppressed = null
                currentArea = null
                val registered = runCatching { transactSetImeConnection(service, gen) }
                main.post {
                    if (gen != connGeneration || connection !== this) return@post
                    binding = false
                    if (registered.isFailure) {
                        L.hookError("TatansBridge.register", registered.exceptionOrNull()!!)
                        disconnect()
                        retry()
                    } else ServiceHooks.guarded("TatansBridge.connected") {
                        if (visible && wanted()) update("连接后") else send(Rect(), "连接时撤销")
                    }
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            if (connection !== this) return
            disconnect()
            retry()
        }

        override fun onBindingDied(name: ComponentName?) = onServiceDisconnected(name)
        override fun onNullBinding(name: ComponentName?) = onServiceDisconnected(name)
    }

    fun init(c: Context) {
        if (ctx != null) return
        ctx = c
        try {
            val m = c.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
            am = m
            // 换读屏、开关触摸浏览时合并去抖重新判断
            m.addAccessibilityStateChangeListener({ scheduleRefresh("读屏开关变化") }, main)
            m.addTouchExplorationStateChangeListener({ scheduleRefresh("触摸浏览变化") }, main)
            if (Build.SDK >= 33) m.addAccessibilityServicesStateChangeListener({ _ -> scheduleRefresh("读屏服务变化") })
        } catch (t: Throwable) {
            L.hookError("TatansBridge.init", t)
        }
        refresh("初始化")
        // 豆包进程重启前可能给解说设过穿透，还没来得及撤掉：启动时先撤一次
        try {
            activeTalkmanPackage()?.let { sendTalkman(Rect(), "初始化", it) }
        } catch (t: Throwable) {
            L.hookError("TatansBridge.initTalkman", t)
        }
    }

    private var talkmanUsed = false
    private var pendingRefreshWhy = ""
    private val refreshRunner = Runnable { refresh(pendingRefreshWhy) }
    private fun scheduleRefresh(why: String) {
        if (talkmanUsed) talkmanDirty = true
        pendingRefreshWhy = why
        main.removeCallbacks(refreshRunner)
        main.postDelayed(refreshRunner, 300)
    }

    private object Build {
        val SDK = android.os.Build.VERSION.SDK_INT
    }

    private val packageVisibleCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /** 这个包的读屏是不是正在运行（热路径优先读 A11yState 已合并缓存，避免每次布局跨进程查） */
    private fun running(pkg: String): Boolean {
        val cached = A11yState.enabledPackages
        if (cached.isNotEmpty() || !A11yState.active) {
            if (pkg in cached) return true
            if (cached.isNotEmpty()) return false
        }
        try {
            val list = am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            if (list != null && list.any { it.resolveInfo?.serviceInfo?.packageName == pkg }) return true
        } catch (_: Throwable) {
        }
        // 软件包可见性可能让上面查不到，再看系统设置里启用的服务
        return try {
            val s = Settings.Secure.getString(ctx?.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
            s.split(':').any { it.startsWith("$pkg/") }
        } catch (_: Throwable) {
            false
        }
    }

    /** 当前正在运行的解说读屏包名（兼容标准版 com.nirenr.talkman、极客版/lite com.nirenr.talkman.geek 等） */
    private fun activeTalkmanPackage(): String? {
        if (ReaderDetection.isTalkman(A11yState.readerPackage)) return A11yState.readerPackage
        val cached = A11yState.enabledPackages
        if (cached.isNotEmpty() || !A11yState.active) {
            cached.firstOrNull { ReaderDetection.isTalkman(it) }?.let { return it }
            if (cached.isNotEmpty()) return null
        }
        try {
            val list = am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            val found = list?.firstOrNull {
                val p = it.resolveInfo?.serviceInfo?.packageName
                p != null && ReaderDetection.isTalkman(p)
            }?.resolveInfo?.serviceInfo?.packageName
            if (found != null) return found
        } catch (_: Throwable) {
        }
        return try {
            val s = Settings.Secure.getString(ctx?.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
            s.split(':').asSequence()
                .map { it.substringBefore('/').trim() }
                .firstOrNull { ReaderDetection.isTalkman(it) }
        } catch (_: Throwable) {
            null
        }
    }

    private fun wanted(): Boolean = (Config.b("tatansFast") || FullscreenMode.active) && A11yState.active && running(PKG)

    private fun talkmanWanted(): Boolean = (Config.b("tatansFast") || FullscreenMode.active) && A11yState.active && activeTalkmanPackage() != null

    /** 读屏状态、设置变化后：该连就连，不该连就撤掉穿透并断开 */
    fun refresh(why: String) {
        try {
            if (wanted()) {
                connect()
                update(why)
            } else if (bound || binding || viaProxy || proxyConnecting) {
                L.i("天坦读屏不在运行或快速打字已关（$why），撤掉穿透")
                send(Rect(), why)
                if (!binding && !proxyConnecting && desired == null) disconnect()
            }
            if (talkmanWanted()) {
                update(why)
            } else if (!talkmanLastSent.isEmpty || talkmanPending != null || talkmanDirty) {
                L.i("解说不在运行或快速打字已关（$why），撤掉穿透")
                sendTalkman(Rect(), why)
            }
        } catch (t: Throwable) {
            L.hookError("TatansBridge.refresh", t)
        }
    }

    private fun connect() {
        val c = ctx ?: return
        if (remote != null || binding || viaProxy || proxyConnecting) return
        val now = SystemClock.uptimeMillis()
        if (now < retryAfter) return
        val conn = newConnection()
        connection = conn
        try {
            binding = c.bindService(Intent(ACTION).setPackage(PKG), conn, Context.BIND_AUTO_CREATE)
            bound = binding
            if (binding) {
                L.i("正在连接天坦读屏的输入法接口")
                return
            }
            try {
                c.unbindService(conn)
            } catch (_: Throwable) {
            }
        } catch (t: Throwable) {
            binding = false
            L.e("连接天坦读屏失败", t)
        }
        // 直连失败（常见于豆包 1.5.6 等高 targetSdk 缺少 <queries> 被 Android 11+ 包可见性拦截）：
        // 自动改由模块进程 SettingsProvider 代理连接天坦读屏输入法接口。
        connection = null
        connectViaProxy(c)
    }

    private fun connectViaProxy(c: Context) {
        if (proxyConnecting || viaProxy) return
        val session = ServiceHooks.generation
        val generation = ++connGeneration
        proxyConnecting = true
        // 建连永远从空区域开始。非空区域只由主线程复核当前会话后发送。
        worker().post {
            currentArea = null
            currentSuppressed = null
            val res = proxyTatans(c, Rect(), false)
            main.post {
                ServiceHooks.guarded("TatansBridge.proxyConnected") {
                    if (generation != connGeneration) return@guarded
                    proxyConnecting = false
                    viaProxy = res?.getBoolean("bound") == true
                    if (viaProxy) {
                        desired = null
                        if (session != ServiceHooks.generation || !visible || !wanted()) {
                            send(Rect(), "代理连接时会话已结束")
                        } else {
                            update("代理连接后")
                        }
                    } else retryAfter = SystemClock.uptimeMillis() + 3000
                }
            }
        }
    }

    private fun proxyTatans(c: Context, rect: Rect, suppress: Boolean): Bundle? = try {
        c.contentResolver.call(proxyUri, "tatansPassThrough", null, Bundle().apply {
            putInt("left", rect.left)
            putInt("top", rect.top)
            putInt("right", rect.right)
            putInt("bottom", rect.bottom)
            putBinder("token", clientToken)
            putBoolean("suppress", suppress)
        })
    } catch (t: Throwable) {
        L.hookError("TatansBridge.proxyTatans", t)
        null
    }

    private fun disconnectProxy(c: Context) {
        worker().post {
            try {
                c.contentResolver.call(
                    proxyUri,
                    "tatansPassThrough",
                    null,
                    Bundle().apply {
                        putBoolean("disconnect", true)
                        putBoolean("suppress", false)
                    }
                )
            } catch (_: Throwable) {
            }
        }
    }

    private fun disconnect() {
        val oldRemote = remote
        val oldConnection = connection
        val wasBound = bound
        val wasProxy = viaProxy || proxyConnecting
        connGeneration++
        connection = null
        binding = false
        bound = false
        remote = null
        viaProxy = false
        proxyConnecting = false
        desired = null
        worker().post {
            if (oldRemote != null && oldRemote.isBinderAlive) {
                runCatching { resetTatansSuppression(oldRemote) }
                runCatching { transactPassThrough(oldRemote, Rect()) }
            }
            if (wasBound && oldConnection != null) runCatching { ctx?.unbindService(oldConnection) }
            currentSuppressed = null
            currentArea = null
            applied = null
        }
        if (wasProxy) ctx?.let { disconnectProxy(it) }
    }

    private var listenedRoot: View? = null
    private var imeInputViewId = 0
    @Volatile
    private var lastKnownPanelOpen = false
    private val layoutUpdateRunner = Runnable { ServiceHooks.guarded("TatansBridge.layout") { update("布局变化") } }
    private val layoutListener = ViewTreeObserver.OnGlobalLayoutListener {
        main.removeCallbacks(layoutUpdateRunner)
        main.post(layoutUpdateRunner)
    }

    private fun unlisten() {
        main.removeCallbacks(layoutUpdateRunner)
        val root = listenedRoot ?: return
        listenedRoot = null
        try {
            root.viewTreeObserver.removeOnGlobalLayoutListener(layoutListener)
        } catch (t: Throwable) {
            L.hookError("TatansBridge.unlisten", t)
        }
    }

    /** 键盘显示：按键盘区域设置穿透，布局变化时跟着更新 */
    fun onShown() {
        if (!visible) talkmanDirty = talkmanUsed
        visible = true
        refresh("键盘显示")
        val root = imeRoot()
        if (listenedRoot !== root) {
            unlisten()
            if (root != null) try {
                root.viewTreeObserver.addOnGlobalLayoutListener(layoutListener)
                listenedRoot = root
            } catch (t: Throwable) {
                L.hookError("TatansBridge.listen", t)
            }
        }
        ServiceHooks.later(150, "TatansBridge.shown") { update("键盘显示") }
    }

    fun onHidden() {
        visible = false
        ServiceHooks.guarded("TatansBridge.unlisten") { unlisten() }
        ServiceHooks.guarded("TatansBridge.clear") { send(Rect(), "键盘收起", suppress = false) }
        ServiceHooks.guarded("Talkman.clear") {
            if (talkmanUsed) sendTalkman(Rect(), "键盘收起")
        }
    }

    private fun imeRoot(): View? = try {
        ViewA11yHooks.service?.window?.window?.decorView
    } catch (_: Throwable) {
        null
    }

    /** 读屏焦点界面开着时不穿透（这些界面要用读屏焦点浏览） */
    private fun readerPanelOpen(): Boolean {
        // 超级联想面板开时撤穿透（ours.10 桥联想门）：面板顶替键盘板区，
        // 不撤穿透天坦会在键盘区矩形内穿透、面板控件摸不到
        val open = CustomToolbar.editing() || SuperAssocAnnounce.isOpen() ||
            imeRoot()?.let { Panels.find(it) } != null
        lastKnownPanelOpen = open
        return open
    }

    fun panelOpen(): Boolean = try { readerPanelOpen() } catch (_: Throwable) { false }

    /** ACTION_MOVE 热路径使用：结合布局更新缓存与活跃面板引用，避免每次移动全树 DFS */
    fun panelOpenFast(): Boolean = lastKnownPanelOpen || CustomToolbar.editing() ||
        SuperAssocAnnounce.isOpen() || Panels.active() != null

    fun clearPassThrough(why: String) {
        if (remote != null || viaProxy) {
            send(Rect(), why, suppress = false)
        }
    }

    /** 天坦读屏在全屏且整屏穿透时启用 16/8192 事件屏蔽（面板打开、双击键盘或退出全屏立刻解除） */
    private fun wantTatansSuppress(panelOpen: Boolean): Boolean =
        visible && ServiceHooks.allowsPassThrough() && FullscreenMode.active && FullscreenMode.wanted && A11yState.recording &&
            VirtualKeys.keepFocus && !panelOpen

    @Suppress("DEPRECATION")
    private fun tatansFullRect(c: Context?, fallback: Rect): Rect {
        if (c == null) return fallback
        return try {
            val wm = c.getSystemService(Context.WINDOW_SERVICE) as? android.view.WindowManager ?: return fallback
            val p = android.graphics.Point()
            wm.defaultDisplay?.getSize(p)
            if (p.x > 0 && p.y > 0) Rect(0, 0, p.x, p.y) else fallback
        } catch (_: Throwable) {
            fallback
        }
    }

    private fun computeWant(panelOpen: Boolean): Rect {
        val want = Rect()
        if (!visible || !ServiceHooks.allowsPassThrough()) return want
        // 双击输入时按键交给读屏焦点，不穿透
        val full = FullscreenMode.windowRect()
        if (full != null && A11yState.recording && !panelOpen) {
            want.set(full)
            if (!VirtualKeys.keepFocus) {
                want.bottom = minOf(want.bottom, FullscreenMode.keyboardTopOnScreen())
                if (want.isEmpty) want.setEmpty()
            }
        } else if (visible && Config.b("tatansFast") && A11yState.active && VirtualKeys.enabled && VirtualKeys.keepFocus && !panelOpen) {
            val root = imeRoot()
            val area = root?.let { r ->
                if (imeInputViewId == 0) imeInputViewId = r.resources.getIdentifier("ime_inputview", "id", r.context.packageName)
                if (imeInputViewId != 0) r.findViewById<View>(imeInputViewId) else null
            }
            if (area != null && area.isShown && area.width > 0 && area.height > 0) {
                val loc = IntArray(2)
                area.getLocationOnScreen(loc)
                want.set(loc[0], loc[1], loc[0] + area.width, loc[1] + area.height)
                // 工具栏上方（翻译栏）用读屏焦点，不穿透：穿透从工具栏上边开始。
                // 超级联想面板在工具栏下方顶替板区、走摸读路，靠 readerPanelOpen 联想门撤穿透
                root?.let { VirtualKeys.toolbarTop(it) }?.let { top ->
                    if (top > want.top && top < want.bottom) want.top = top
                }
            }
        }
        return want
    }

    fun update(why: String) {
        val tatans = (remote != null || viaProxy) && wanted()
        val talkman = try {
            talkmanWanted()
        } catch (_: Throwable) {
            false
        }
        if (!tatans && !talkman) return
        try {
            val panelOpen = readerPanelOpen()
            val want = computeWant(panelOpen)
            if (tatans) {
                val suppress = wantTatansSuppress(panelOpen)
                val tatansWant = if (suppress) tatansFullRect(ctx, want) else want
                send(tatansWant, why, suppress)
            }
            if (talkman) {
                val targetPkg = activeTalkmanPackage() ?: talkmanLastPkg
                if (targetPkg != talkmanLastPkg && !talkmanLastSent.isEmpty) {
                    sendTalkman(Rect(), "切换解说包", talkmanLastPkg)
                }
                if (talkmanDirty || talkmanPending != null || want != talkmanLastSent || targetPkg != talkmanLastPkg) {
                    sendTalkman(want, why, targetPkg)
                }
            }
        } catch (t: Throwable) {
            L.hookError("TatansBridge.update", t)
        }
    }

    @Volatile private var desired: Pair<Rect, Boolean>? = null
    private var talkmanPending: Rect? = null
    private var talkmanDirty = false
    private val retryTransmission = Runnable { refresh("传输重试") }

    private fun retry() {
        main.removeCallbacks(retryTransmission)
        main.postDelayed(retryTransmission, 1000)
    }

    private fun sendTalkman(r: Rect, why: String, targetPkg: String = activeTalkmanPackage() ?: talkmanLastPkg) {
        val c = ctx ?: return
        val pkg = if (ReaderDetection.isTalkman(targetPkg)) targetPkg else TALKMAN
        val copy = Rect(r)
        talkmanUsed = true
        if (talkmanPending == copy && talkmanLastPkg == pkg) return
        talkmanPending = copy
        talkmanLastPkg = pkg
        val session = ServiceHooks.generation
        worker().post {
            val ok = try {
                val area = if (copy.isEmpty) Rect(-1, 0, 0, 0) else copy
                c.sendBroadcast(Intent(TALKMAN_SHOW).putExtra(TALKMAN_RECT, area).setPackage(pkg)
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND))
                true
            } catch (t: Throwable) {
                L.w("解说直发失败（$why，$pkg），尝试代理")
                runCatching {
                    c.contentResolver.call(proxyUri, "talkmanPassThrough", null, Bundle().apply {
                        putInt("left", copy.left); putInt("top", copy.top)
                        putInt("right", copy.right); putInt("bottom", copy.bottom)
                        putString("pkg", pkg)
                    })?.getBoolean("applied") == true
                }.getOrDefault(false)
            }
            main.post {
                ServiceHooks.guarded("Talkman.callback") {
                    if (talkmanPending !== copy) return@guarded
                    talkmanPending = null
                    talkmanDirty = !ok
                    if (ok) {
                        talkmanLastSent.set(copy)
                        if (why != "广播补发") main.postDelayed({
                            if (session == ServiceHooks.generation && talkmanPending == null &&
                                talkmanLastSent == copy && talkmanLastPkg == pkg)
                                sendTalkman(copy, "广播补发", pkg)
                        }, 650)
                    }
                    if (!copy.isEmpty && (session != ServiceHooks.generation || !visible || !ServiceHooks.allowsPassThrough())) {
                        sendTalkman(Rect(), "旧会话返回", pkg)
                    } else if (!ok) retry()
                    else if (visible && session != ServiceHooks.generation) update("新会话")
                }
            }
        }
    }

    private fun send(r: Rect, why: String, suppress: Boolean = false) {
        val b = remote
        val c = ctx ?: return
        if (binding || (b == null && !viaProxy)) return
        val request = Rect(r) to suppress
        if (desired == request) {
            if (r.isEmpty && !wanted() && applied?.let { it.generation == connGeneration && it.area.isEmpty && !it.suppressed } == true)
                disconnect()
            return
        }
        desired = request
        val generation = connGeneration
        worker().post {
            if (generation != connGeneration || (!request.first.isEmpty && desired !== request)) return@post
            try {
                if (b == null) {
                    check(proxyTatans(c, request.first, suppress)?.getBoolean("applied") == true)
                } else if (suppress) {
                    transactPassThrough(b, request.first)
                    if (currentSuppressed != true) transactPerformAction(b, ACTION_IME_EXPANDED)
                } else {
                    // 上一条即使在主线程已过期，只要远端执行过，仍必须撤销。
                    val needReset = currentSuppressed != false || request.first.isEmpty
                    val reset = runCatching { if (needReset) resetTatansSuppression(b) }
                    transactPassThrough(b, request.first)
                    reset.getOrThrow()
                }
                currentSuppressed = suppress
                currentArea = Rect(request.first)
                applied = Applied(generation, Rect(currentArea!!), suppress)
                main.post {
                    if (generation == connGeneration && desired === request && !wanted()) disconnect()
                }
            } catch (t: Throwable) {
                currentSuppressed = null
                currentArea = null
                applied = null
                L.hookError("TatansBridge.send($why)", t)
                main.post {
                    if (generation == connGeneration && desired === request) {
                        desired = null
                        if (!visible) main.postDelayed({
                            if (generation == connGeneration && !visible && desired == null) send(Rect(), "重试撤销")
                        }, 1000) else retry()
                    }
                }
            }
        }
    }

    private fun resetTatansSuppression(b: IBinder) {
        val collapsed = runCatching { transactPerformAction(b, ACTION_IME_COLLAPSED) }
        transactInputModeChanged(b, false)
        collapsed.getOrThrow()
    }

    private fun transactSetImeConnection(b: IBinder, generation: Long) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.writeStrongBinder(b)
            data.writeStrongBinder(imeConnBinder(generation))
            check(b.transact(TX_SET_IME_CONNECTION, data, reply, 0))
            reply.readException()
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun transactPerformAction(b: IBinder, action: Int) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.writeStrongBinder(b)
            data.writeInt(action)
            data.writeString("")
            check(b.transact(TX_PERFORM_ACTION, data, reply, 0))
            reply.readException()
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun transactInputModeChanged(b: IBinder, fullScreen: Boolean) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.writeStrongBinder(b)
            data.writeInt(if (fullScreen) 1 else 0)
            check(b.transact(TX_ON_INPUT_MODE_CHANGED, data, reply, 0))
            reply.readException()
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun transactPassThrough(b: IBinder, r: Rect) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            val left = if (r.isEmpty) -1 else r.left
            val top = if (r.isEmpty) 0 else r.top
            val right = if (r.isEmpty) 0 else r.right
            val bottom = if (r.isEmpty) 0 else r.bottom
            data.writeInterfaceToken(DESCRIPTOR)
            data.writeStrongBinder(b)
            data.writeInt(left)
            data.writeInt(top)
            data.writeInt(right)
            data.writeInt(bottom)
            check(b.transact(TX_SET_PASS_THROUGH, data, reply, 0))
            reply.readException()
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    /**
     * TX4 剪贴板推送：把复制的文本推给天坦读屏剪贴板仓储。parcel 照
     * 读屏服务端 Stub 原文（case 4：readStrongBinder→readString→
     * writeNoException）——接口令牌→writeStrongBinder(服务自己的 Binder)
     * →writeString(文本)→transact(4, flags=0)→readException，无返回值。
     * 服务端记账路不调模式门，直通剪贴板仓储；去重在读屏侧（同文只刷时间）。
     *
     * 同步事务，须后台线程调用（读屏主线程忙时 transact 会等）。
     * 调用方（ClipPushWire）已过开关/去重门控。
     *
     * 代理路（viaProxy）不推、记账跳过：代理协议（SettingsProvider 的
     * tatansPassThrough）只带穿透区域与抑制标志，没有 TX4 通道；为剪贴板
     * 扩代理协议要改模块进程一侧，侵入大。直连失败走代理的机器上本功能
     * 不生效，日志行带 viaProxy=true 可分辨（ClipPushWire 跳过行）。
     * 返回 [ClipPushPolicy.Outcome]：Sent 只证明 transact 被接受，
     * 不证明读屏已记账（记账与否看天坦剪贴板列表）。
     * 记账行只记文本长度＋结果，不记文本内容。
     */
    fun sendClipPush(text: String): ClipPushPolicy.Outcome {
        val bridgeBefore = isConnected
        val b = remote
        val outcome = if (b == null) {
            ClipPushPolicy.Outcome.NotConnected
        } else {
            transactClip(b, text)
        }
        L.i(
            "[CLIP-PUSH] " + ClipPushPolicy.pushLine(
                text.length, ClipPushPolicy.resultLabel(outcome), bridgeBefore, isConnected
            ) + if (viaProxy) " viaProxy=true" else ""
        )
        return outcome
    }

    /** 一次 TX4 transact：transact 返回值与异常类型分开记，供结果分类。 */
    private fun transactClip(b: IBinder, text: String): ClipPushPolicy.Outcome {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        var transactOk: Boolean? = null
        var errorKind: String? = null
        try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.writeStrongBinder(b)
            data.writeString(text)
            transactOk = b.transact(TX_CLIP_PUSH, data, reply, 0)
            // transact 返回 false 时 reply 无意义，不读异常（读了也是假账）
            if (transactOk) reply.readException()
        } catch (t: Throwable) {
            L.e("天坦读屏 TX4 剪贴板推送失败", t)
            errorKind = t.javaClass.simpleName
        } finally {
            data.recycle()
            reply.recycle()
        }
        return ClipPushPolicy.classify(connected = true, transactOk = transactOk, errorKind = errorKind)
    }

    /**
     * TX7 代点（复合版 ours.2 发送关键词）：请天坦读屏按词表顺序找同名
     * 按钮代点（发送/评论/发表…），parcel 照我方 fork 实证形状——
     * 接口令牌→writeStrongBinder(服务自己的 Binder)→writeStringList(词表)
     * →transact(7, flags=0)→readException→readInt 非 0 即点上。
     * 同步事务，须后台线程调用（读屏主线程忙时 transact 会等）。
     * 代理路无此通道（同 TX4），remote 为 null 直接返回 false。
     * 记账只记词数与结果，不记词表内容。
     */
    fun performClick(nodeTexts: List<String>): Boolean {
        val b = remote ?: return false
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        var ok = false
        try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.writeStrongBinder(b)
            data.writeStringList(nodeTexts)
            if (b.transact(TX_PERFORM_CLICK, data, reply, 0)) {
                reply.readException()
                ok = reply.readInt() != 0
            }
        } catch (t: Throwable) {
            L.e("天坦读屏 TX7 performClick 失败", t)
        } finally {
            data.recycle()
            reply.recycle()
        }
        L.i("[SEND-WORDS] TX7 词数=${nodeTexts.size} 结果=${if (ok) "点上" else "未找到"}")
        return ok
    }
}
