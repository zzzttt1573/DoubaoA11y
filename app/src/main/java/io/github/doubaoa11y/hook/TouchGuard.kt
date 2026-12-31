package io.github.doubaoa11y.hook

/** 多读屏只使用区域穿透与实际收到的事件；不改变用户全局触摸浏览状态。 */
object TouchGuard {
    private const val REAPPLY_COOLDOWN_MS = 1500L
    private var lastReapplyAt = 0L

    val isPaused: Boolean get() = ReaderControl.requested
    val needsLiftToType: Boolean get() = false
    fun pause(force: Boolean = false) {
        if (force) {
            ServiceHooks.guarded("TouchGuard.pause.tatans") { TatansBridge.reapply("全屏区域补发") }
            ServiceHooks.guarded("TouchGuard.pause.reader") { ReaderControl.reapply("全屏区域补发") }
        } else {
            TatansBridge.refresh("全屏区域")
            ReaderControl.sync()
        }
    }

    /** 全屏状态下意外收到悬停事件时触发（节流防刷），自动拉起已失效的读屏触摸穿透。 */
    fun reapplyPassThrough(why: String) {
        if (!ServiceHooks.windowShown) return
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastReapplyAt < REAPPLY_COOLDOWN_MS) return
        lastReapplyAt = now
        ServiceHooks.guarded("TouchGuard.reapply.tatans") { TatansBridge.reapply(why) }
        ServiceHooks.guarded("TouchGuard.reapply.reader") { ReaderControl.reapply(why) }
    }
    fun resume(why: String) {
        if (!ServiceHooks.windowShown) return
        ReaderControl.sync()
        ServiceHooks.guarded("TouchGuard.clear") { TatansBridge.clearPassThrough(why) }
        ServiceHooks.guarded("TouchGuard.refresh") { TatansBridge.refresh(why) }
    }
    private var panelUpdatePending = false
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    fun syncPanel() {
        if (panelUpdatePending) return
        panelUpdatePending = true
        main.post {
            panelUpdatePending = false
            if (ServiceHooks.windowShown) {
                ServiceHooks.guarded("TouchGuard.panel") { TatansBridge.update("面板变化") }
                ReaderControl.sync()
                ServiceHooks.guarded("TouchGuard.toolbar") { ModuleEntries.toolbar() }
            }
        }
    }
    fun describe(): String = when (A11yState.readerPackage) {
        "com.bjbyhd.voiceback", "com.bjbyhd.screenreader", "com.dianming.phoneapp" -> ReaderControl.describe()
        ReaderDetection.XINZHI -> XinzhiPassThrough.describe()
        in ReaderDetection.manualDirectReaders -> {
            val name = if (A11yState.readerPackage == "io.github.aaron_gh.sandfly") "SandFly" else "Backtalk"
            "$name：按实际收到的触摸或悬停操作，可在读屏 Direct touch 中切换豆包输入法直触"
        }
        "com.android.tback" -> "按实际事件使用区域穿透或悬停手势"
        else -> if (ReaderDetection.isTalkman(A11yState.readerPackage)) {
            "按实际事件使用区域穿透或悬停手势"
        } else {
            "保留触摸浏览，使用悬停和读屏无障碍动作；用户关闭触摸浏览时使用直接触摸"
        }
    }
}
