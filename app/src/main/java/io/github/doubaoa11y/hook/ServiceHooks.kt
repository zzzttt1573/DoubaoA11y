package io.github.doubaoa11y.hook

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.view.inputmethod.EditorInfo
import io.github.doubaoa11y.ModuleRuntime
import io.github.doubaoa11y.ConfigSpec

/**
 * ImeService：拿到 Context 后初始化设置、无障碍状态、朗读，并注册设置广播。
 */
object ServiceHooks {
    const val CLS = "com.bytedance.android.doubaoime.ImeService"

    private var initialized = false
    private var receiverRegistered = false
    internal var appContext: Context? = null
        private set
    private var editorIdentity: String? = null
    private var editorConnection: android.view.inputmethod.InputConnection? = null

    /**
     * 防闪退安全模式最小化挂载：不安装任何键盘绘制/输入/候选/手势/工具栏业务 hook，
     * 仅挂接 Application.onCreate 与 ImeService.onCreate 以尽早初始化 LogStore 并注册日志/状态广播，
     * 让豆包以纯净原版形态弹出键盘，并支持用户在模块首页一键复制 Android 11+ 系统崩溃日志。
     */
    fun installSafeMode(cl: ClassLoader) {
        Hooker.method(android.app.Application::class.java, "onCreate", arrayOf(),
            SafeHook("SafeMode.Application.onCreate", after = { p ->
                (p.thisObject as? Context)?.let { initSafeMode(it) }
            }))
        val c = Hooker.findClassQuiet(CLS, cl) ?: return
        Hooker.method(c, "onCreate", arrayOf(), SafeHook("SafeMode.ImeService.onCreate", after = { p ->
            (p.thisObject as? Context)?.let { initSafeMode(it) }
        }))
    }

    private fun initSafeMode(service: Context) {
        val ctx = service.applicationContext ?: service
        appContext = ctx
        ensureCommandReceiver(ctx)
        if (initialized) return
        guarded("SafeMode.hostVersion") {
            val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            hostVersion = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
        }
        guarded("SafeMode.LogStore.init") { LogStore.init(ctx) }
        initialized = true
        L.w("防闪退安全模式已就绪（原因=${BootGuard.reason}，仅保留日志采集与状态广播）")
    }

    fun install(cl: ClassLoader) {
        val c = Hooker.findClass(CLS, cl) ?: return
        Hooker.method(c, "onCreate", arrayOf(), SafeHook("ImeService.onCreate", after = { p ->
            ViewA11yHooks.service = p.thisObject as? android.inputmethodservice.InputMethodService
            init(p.thisObject as Context)
        }))
        Hooker.method(c, "onStartInputView", arrayOf(EditorInfo::class.java, Boolean::class.javaPrimitiveType!!),
            SafeHook("onStartInputView", after = { p ->
                if (A11yState.blockedByOfficialA11y) return@SafeHook
                if (ViewA11yHooks.service !== p.thisObject) return@SafeHook
                ensureCommandReceiver(p.thisObject as Context)
                cancelHide("onStartInputView")
                cancelFinish()
                if (!windowShown && actualWindowVisible()) beginWindow()
                val ei = p.args[0] as? EditorInfo
                val pulled = appContext?.let { Config.pull(it) } == true
                if (pulled) ToolbarInject.refreshToolbar()
                EditOptions.reset()
                EditOptions.onSelection(ei?.initialSelStart ?: -1, ei?.initialSelEnd ?: -1)
                UndoHistory.onSelection(ei?.initialSelStart ?: -1, ei?.initialSelEnd ?: -1)
                EditActions.onWindowHidden()
                ClipboardNav.onKeyboardShown()
                PhraseNav.onKeyboardShown()
                val identity = "${ei?.packageName}/${ei?.fieldId}/${ei?.inputType}"
                val ic = ViewA11yHooks.service?.currentInputConnection
                val sameEditor = editorIdentity == identity
                val restarting = p.args[1] == true
                if (editorConnection !== ic || !sameEditor || !restarting) {
                    editorConnection = ic
                    if (!sameEditor) KeyboardOps.onNativeSendStateChanged(null)
                    KeyboardOps.onStartInputView(sameEditor = sameEditor, restarting = restarting)
                    KeyboardOps.cancelOrganizeWatch()
                    Voice.onInputEnd()
                    UndoHistory.clear("换输入框")
                    UndoHistory.onSelection(ei?.initialSelStart ?: -1, ei?.initialSelEnd ?: -1)
                    Candidates.editorChanged(ei?.initialSelStart ?: -1, ei?.initialSelEnd ?: -1)
                    editorIdentity = identity
                }
                FullscreenMode.refresh("换输入框")
                L.i("onStartInputView 应用=${ei?.packageName} 输入类型=0x${Integer.toHexString(ei?.inputType ?: 0)} 回车动作=0x${Integer.toHexString(ei?.imeOptions ?: 0)} 重启=${p.args[1]}")
            }))
        val integer = Int::class.javaPrimitiveType!!
        Hooker.method(c, "onUpdateSelection", Array(6) { integer }, SafeHook("candidate.selection", after = { p ->
            if (!A11yState.recording) return@SafeHook
            val a = p.args
            val oldSelStart = a[0] as? Int ?: -1
            val oldSelEnd = a[1] as? Int ?: -1
            val newSelStart = a[2] as? Int ?: -1
            val newSelEnd = a[3] as? Int ?: -1
            val candStart = a[4] as? Int ?: -1
            val candEnd = a[5] as? Int ?: -1
            EditOptions.onSelection(newSelStart, newSelEnd)
            UndoHistory.onSelection(newSelStart, newSelEnd)
            Candidates.onExternalSelection(newSelStart, newSelEnd, candStart, candEnd)
            EditActions.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd)
            if (KeyboardOps.isWatchingOrganize) KeyboardOps.onEditorTextMayHaveChanged()
        }))
        installHideHooks(cl)
        Hooker.method(c, "onComputeInsets", arrayOf(android.inputmethodservice.InputMethodService.Insets::class.java),
            SafeHook("fullscreen.insets", after = { p -> FullscreenMode.onComputeInsets(p.args[0]) }))
        Hooker.method(c, "onDestroy", arrayOf(), SafeHook("fullscreen.destroy", before = { p ->
            if (ViewA11yHooks.service !== p.thisObject) return@SafeHook
            endWindow("onDestroy")
            ViewA11yHooks.service = null
        }))
        Hooker.method(c, "onWindowShown", arrayOf(), SafeHook("onWindowShown", after = { p ->
            if (ViewA11yHooks.service !== p.thisObject) return@SafeHook
            guarded("A11yState.refreshState") { A11yState.refreshState("键盘显示") }
            beginWindow()
            LogStore.ensureCrashHandler(appContext)
            L.i("键盘窗口显示（${A11yState.describe()}）")
            if (A11yState.recording) ViewA11yHooks.dumpTreeLater("键盘显示后")
            // 豆包刚启动时键盘没切换过，收不到切换回调，不知道是九键还是全键：显示时查一次
            if (KeyboardState.boardName.isEmpty() && Config.b("queryNative")) try {
                JniHooks.queryBoardType("键盘切换后（首次显示）")
            } catch (t: Throwable) {
                L.hookError("queryBoardType", t)
            }
            KeyboardState.onShown()
            ClipboardNav.onKeyboardShown()
            PhraseNav.onKeyboardShown()
            FullscreenMode.onWindowShown()
            ReaderControl.sync()
            ModuleEntries.toolbar()
            if (FullscreenMode.wanted) {
                EditActions.onWindowShown()
            }
            ViewA11yHooks.service?.window?.window?.decorView?.let { StretchPanel.watch(it) }
            if (A11yState.recording && KeyboardViewHooks.isEmpty()) KeyboardViewHooks.requestFullRedraw("键盘显示时键位表为空")
        }))
        Hooker.method(c, "onWindowHidden", arrayOf(), SafeHook("onWindowHidden", after = { p ->
            if (ViewA11yHooks.service !== p.thisObject) return@SafeHook
            val announce = windowShown || pendingHide != null
            endWindow("onWindowHidden")
            if (announce) hideSoon("onWindowHidden")
        }))
        for ((name, args) in listOf("onFinishInputView" to arrayOf<Class<*>>(Boolean::class.javaPrimitiveType!!),
            "onFinishInput" to emptyArray<Class<*>>())) {
            // Xposed 需要 hook 实际声明该方法的类，包括继承的框架实现。
            guarded("install.$name") {
                Hooker.method(c.getMethod(name, *args).declaringClass, name, args, SafeHook(name, after = { p ->
                    if (ViewA11yHooks.service === p.thisObject && windowShown) reviewFinish(name)
                }))
            }
        }
    }

    internal var windowShown = false
        private set
    @Volatile internal var generation = 0L
        private set
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val sessionTasks = android.os.Handler(android.os.Looper.getMainLooper())
    private var pendingHide: Runnable? = null
    private var pendingFinish: Runnable? = null

    internal inline fun guarded(label: String, action: () -> Unit) {
        try { action() } catch (t: Throwable) { L.hookError(label, t) }
    }

    internal fun later(ms: Long, label: String, action: () -> Unit) {
        val session = generation
        sessionTasks.postDelayed({
            if (windowShown && generation == session) guarded(label, action)
        }, ms)
    }

    private fun actualWindowVisible(): Boolean = try {
        val service = ViewA11yHooks.service
        val decor = service?.window?.window?.peekDecorView()
        service != null && service.isInputViewShown && decor?.isAttachedToWindow == true &&
            decor.windowVisibility == android.view.View.VISIBLE &&
            (service.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isInteractive &&
            !(service.getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager).isKeyguardLocked
    } catch (t: Throwable) {
        L.hookError("ServiceHooks.windowVisible", t)
        false
    }

    internal fun allowsPassThrough() = windowShown && actualWindowVisible()

    private fun beginWindow() {
        cancelHide("显示")
        cancelFinish()
        if (!windowShown) { generation++; Config.allowProbe() }
        windowShown = true
        if (VirtualKeys.enabled && A11yState.recording) {
            guarded("UsageTracker.recordToday") { UsageTracker.recordToday(appContext) }
        }
        guarded("ReaderControl.shown") { ReaderControl.shown() }
        guarded("TatansBridge.onShown") { TatansBridge.onShown() }
    }

    internal fun endWindow(why: String) {
        generation++
        windowShown = false
        editorConnection = null
        guarded("KeyboardViewHooks.endTouchWindow") { KeyboardViewHooks.endTouchWindow() }
        guarded("Panels.onWindowHidden") { Panels.onWindowHidden() }
        guarded("cancelSessionTasks") { sessionTasks.removeCallbacksAndMessages(null) }
        guarded("cancelHide") { cancelHide(why) }
        guarded("cancelFinish") { cancelFinish() }
        guarded("ReaderControl.hidden") { ReaderControl.hidden() }
        guarded("TatansBridge.onHidden") { TatansBridge.onHidden() }
        guarded("FullscreenMode.onWindowHidden") { FullscreenMode.onWindowHidden() }
        guarded("EditOptions.reset") { EditOptions.reset() }
        guarded("EditActions.onWindowHidden") { EditActions.onWindowHidden() }
        guarded("UndoHistory.clear") { UndoHistory.clear("收起键盘:$why") }
        guarded("ClipboardNav.onKeyboardHidden") { ClipboardNav.onKeyboardHidden() }
        guarded("PhraseNav.onKeyboardHidden") { PhraseNav.onKeyboardHidden() }
        guarded("KeyboardOps.onWindowHidden") { KeyboardOps.onWindowHidden() }
        if (android.os.SystemClock.uptimeMillis() >= skipStopSpeechOnNextHideUntil) {
            guarded("Speaker.stop") { Speaker.stop() }
        } else {
            skipStopSpeechOnNextHideUntil = 0L
        }
        guarded("KeyboardOps.resetVoice") { KeyboardOps.resetVoice() }
        guarded("Voice.onInputEnd") { Voice.onInputEnd() }
        guarded("Candidates.reset") { Candidates.editorChanged() }
        guarded("VirtualKeys.reset") { VirtualKeys.reset() }
        guarded("EditPanel.close") { EditPanel.close() }
    }

    private fun cancelFinish() {
        pendingFinish?.let(main::removeCallbacks)
        pendingFinish = null
    }

    private fun reviewFinish(from: String) {
        cancelFinish()
        val session = generation
        pendingFinish = Runnable {
            pendingFinish = null
            if (session == generation && windowShown && !actualWindowVisible()) guarded(from) { hideRequested(from) }
        }.also { main.postDelayed(it, 120) }
    }

    private fun hideSoon(from: String) {
        cancelHide(from)
        pendingHide = Runnable {
            pendingHide = null
            if (!windowShown) guarded(from) { KeyboardState.onHidden() }
        }.also { main.postDelayed(it, 80) }
    }

    @Volatile
    private var skipStopSpeechOnNextHideUntil = 0L

    /** 发送并收起键盘时跳过本次收起播报与打断，确保只完整播报“已发送”。 */
    fun suppressHideSpeechOnce(ms: Long = 1500L) {
        skipStopSpeechOnNextHideUntil = android.os.SystemClock.uptimeMillis() + ms
        KeyboardState.suppressNextHide(ms)
    }

    private fun cancelHide(from: String) {
        val r = pendingHide ?: return
        main.removeCallbacks(r)
        pendingHide = null
        L.i("取消收起提示（$from）")
    }

    private fun hideRequested(from: String) {
        if (!windowShown) return
        endWindow(from)
        hideSoon(from)
    }

    /** 明确的隐藏请求立即恢复读屏。updateEditorToolType 只能作为朗读提示。 */
    private fun installHideHooks(cl: ClassLoader) {
        val ims = android.inputmethodservice.InputMethodService::class.java
        for (name in listOf("requestHideSelf", "hideWindow")) {
            Hooker.byName(ims, name, SafeHook(name, before = { p ->
                if (ViewA11yHooks.service === p.thisObject) hideRequested(name)
            }))
        }
        val impl = Hooker.findClassQuiet("android.inputmethodservice.InputMethodService\$InputMethodImpl", cl) ?: return
        fun has(n: String) = impl.declaredMethods.any { it.name == n }
        for (n in listOf("hideSoftInput", "hideSoftInputWithToken")) {
            if (has(n)) Hooker.byName(impl, n, SafeHook(n, before = { _ -> hideRequested(n) }))
        }

        for (n in listOf("showSoftInput", "showSoftInputWithToken")) {
            if (has(n)) Hooker.byName(impl, n, SafeHook(n, before = { _ -> cancelHide(n) }))
        }
    }

    var hostVersion = 0L
        private set

    private fun init(service: Context) {
        val ctx = service.applicationContext ?: service
        appContext = ctx
        if (initialized) {
            if (!A11yState.blockedByOfficialA11y) ensureCommandReceiver(ctx)
            return
        }
        var hostVersionName = ""
        guarded("豆包版本") {
            val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            hostVersion = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
            hostVersionName = pi.versionName ?: ""
        }
        if (ConfigSpec.isOfficialA11yDoubao(hostVersion, hostVersionName)) {
            A11yState.blockForOfficialA11y()
            initialized = true
            L.w("ServiceHooks.init 兜底拦截：豆包版本 ${hostVersionName.ifEmpty { hostVersion.toString() }}（$hostVersion）官方已内置无障碍，模块已熔断停用")
            return
        }
        ensureCommandReceiver(ctx)
        guarded("Config.load") { Config.load(ctx) }
        guarded("Config.pull") { Config.pull(ctx) }
        guarded("LogStore.init") { LogStore.init(ctx) }
        guarded("Speaker.init") { Speaker.init(ctx) }
        guarded("Haptic.init") { Haptic.init(ctx) }
        guarded("ReaderControl.init") { ReaderControl.init(ctx) }
        guarded("Sound.init") { Sound.init(ctx) }
        guarded("A11yState.init") { A11yState.init(ctx) }
        guarded("ClipboardNav.init") { ClipboardNav.init(ctx) }
        guarded("PhraseNav.init") { PhraseNav.init(ctx) }
        guarded("TatansBridge.init") { TatansBridge.init(ctx) }
        guarded("ToolbarInject.onHostReady") { ToolbarInject.onHostReady() }
        guarded("ServiceHooks.screenReceiver") { registerScreenReceiver(ctx) }
        guarded("JniHooks.traceAll") { if (Config.b("traceAllJni")) JniHooks.installTraceAll() }
        initialized = true
        main.postDelayed({ BootGuard.markHealthy(ctx) }, 5000L)
        L.i("模块初始化结束。${versionInfo(ctx)}。${A11yState.describe()}。${Hooker.summary()}。设置：${Config.summary()}")
    }

    private fun ensureCommandReceiver(service: Context) {
        if (receiverRegistered) return
        guarded("ServiceHooks.commandReceiver") {
            registerReceiver(service.applicationContext ?: service)
            receiverRegistered = true
            L.i("设置广播已注册")
        }
    }

    private fun registerScreenReceiver(ctx: Context) {
        val screen = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                guarded("ServiceHooks.screen") {
                    when (i.action) {
                        Intent.ACTION_SCREEN_OFF, Intent.ACTION_CLOSE_SYSTEM_DIALOGS -> endWindow(i.action.orEmpty())
                    }
                }
            }
        }
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_CLOSE_SYSTEM_DIALOGS) }
        if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(screen, filter, Context.RECEIVER_NOT_EXPORTED)
        else ctx.registerReceiver(screen, filter)

    }

    fun versionLine(ctx: Context): String = versionInfo(ctx)

    private fun versionInfo(ctx: Context): String = try {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
        val warn = if (!ConfigSpec.isSupportedDoubao(code, pi.versionName)) "（注意：模块适配 ${ConfigSpec.SUPPORTED_NAMES}，版本不同可能有部分功能失效）" else ""
        "豆包输入法 ${pi.versionName}（$code）$warn"
    } catch (t: Throwable) {
        "豆包版本未知"
    }

    private fun runtimeMode(context: Context): ModuleRuntime = try {
        val env = RuntimeEnv.detect(context)
        when {
            !env.isLspatch -> ModuleRuntime.ROOT
            env.useManager == true -> ModuleRuntime.MANAGER
            env.useManager == false -> ModuleRuntime.INTEGRATED
            else -> ModuleRuntime.UNKNOWN
        }
    } catch (t: Throwable) {
        L.hookError("ServiceHooks.runtimeMode", t)
        ModuleRuntime.UNKNOWN
    }

    private fun statusExtras(context: Context, intent: Intent) = android.os.Bundle().apply {
        val key = io.github.doubaoa11y.SettingsProvider.REQUEST_ID
        if (intent.hasExtra(key)) putLong(key, intent.getLongExtra(key, -1))
        if (intent.getStringExtra(ConfigSpec.EXTRA_CMD) == ConfigSpec.CMD_STATUS) {
            putString(ModuleRuntime.EXTRA, runtimeMode(context).name)
            putString(io.github.doubaoa11y.SponsorPromptPolicy.EXTRA_ACTIVE_DATES, UsageTracker.datesCsv(context))
        }
        putInt("moduleVersion", ConfigSpec.MODULE_VERSION_CODE)
        putBoolean("active", if (BootGuard.active) false else VirtualKeys.enabled)
        putBoolean("safeMode", BootGuard.active)
        if (BootGuard.active) putString("safeModeReason", BootGuard.reason)
        if (!BootGuard.active) {
            putBoolean("sync_upperGestureOn", Config.upperOn)
            putInt("sync_upperGestureMode", Config.i("upperGestureMode").let { if (it == ConfigSpec.UPPER_ON) ConfigSpec.UPPER_ON else ConfigSpec.UPPER_CANDIDATES })
            for (key in ConfigSpec.TOOLBAR_TOGGLE_KEYS) putBoolean("sync_$key", Config.b(key))
        }
    }

    private fun registerReceiver(ctx: Context) {
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                try {
                    val cmd = intent.getStringExtra(ConfigSpec.EXTRA_CMD)
                    if (cmd == ConfigSpec.CMD_LAYOUT_PRESET_CHECK || cmd == ConfigSpec.CMD_LAYOUT_PRESET_APPLY) {
                        if (isOrderedBroadcast) {
                            setResultExtras(NativeLayoutPreset.handle(ctx, intent))
                            resultCode = Activity.RESULT_OK
                        }
                        return
                    }
                    if (cmd == ConfigSpec.CMD_NATIVE_BACKUP || cmd == ConfigSpec.CMD_NATIVE_RESTORE ||
                        (cmd == ConfigSpec.CMD_LOG_SAVE && !intent.getStringExtra(ConfigSpec.EXTRA_NATIVE_TOKEN).isNullOrEmpty())) {
                        val token = intent.getStringExtra(ConfigSpec.EXTRA_NATIVE_TOKEN).orEmpty()
                        val xferUri = intent.getStringExtra(ConfigSpec.EXTRA_NATIVE_URI)
                            ?.takeIf { it.isNotEmpty() }
                            ?.let { android.net.Uri.parse(it) }
                            ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
                        val includeClipboard = intent.getBooleanExtra(ConfigSpec.EXTRA_NATIVE_INCLUDE_CLIPBOARD, false)
                        val pending = goAsync()
                        Thread({
                            try {
                                val res = when (cmd) {
                                    ConfigSpec.CMD_NATIVE_BACKUP -> NativeBackup.exportBackup(ctx, token, xferUri, includeClipboard)
                                    ConfigSpec.CMD_NATIVE_RESTORE -> NativeBackup.stageRestore(ctx, token, xferUri)
                                    else -> LogStore.exportToXfer(ctx, token, xferUri)
                                }
                                pending.resultCode = Activity.RESULT_OK
                                pending.resultData = res
                                pending.setResultExtras(android.os.Bundle().apply {
                                    putBoolean("nativeOk", true)
                                })
                            } catch (t: Throwable) {
                                L.e("豆包原生备份/恢复失败（cmd=$cmd）", t)
                                pending.resultCode = Activity.RESULT_CANCELED
                                pending.resultData = t.message ?: t.javaClass.simpleName
                                pending.setResultExtras(android.os.Bundle().apply {
                                    putBoolean("nativeOk", false)
                                })
                            } finally {
                                pending.finish()
                            }
                        }, "DoubaoNativeBackup").start()
                        return
                    }
                    if (BootGuard.active) {
                        if (cmd == ConfigSpec.CMD_LOG_COPY) {
                            val ordered = isOrderedBroadcast
                            val extras = if (ordered) statusExtras(ctx, intent) else null
                            val pending = goAsync()
                            Thread({
                                try {
                                    val message = LogStore.copy(ctx)
                                    if (ordered) {
                                        pending.resultCode = Activity.RESULT_OK
                                        pending.resultData = message
                                        pending.setResultExtras(extras)
                                    }
                                } catch (t: Throwable) {
                                    L.hookError("ServiceHooks.safeMode.logCopy", t)
                                    if (ordered) {
                                        pending.resultCode = Activity.RESULT_OK
                                        pending.resultData = "复制日志失败：${t.message ?: t.javaClass.simpleName}"
                                        pending.setResultExtras(extras)
                                    }
                                } finally {
                                    pending.finish()
                                }
                            }, "DoubaoSafeLogCopy").start()
                            return
                        }
                        val safeMsg = when (cmd) {
                            ConfigSpec.CMD_LOG_SAVE -> LogStore.save(ctx)
                            ConfigSpec.CMD_LOG_CLEAR -> LogStore.clear()
                            ConfigSpec.CMD_EXIT_SAFE_MODE -> {
                                if (BootGuard.exitSafeMode(ctx)) "已重置安全模式标记。请强行停止豆包输入法后再弹出一次键盘以恢复正常模式。"
                                else "重置安全模式标记失败，请稍后重试。"
                            }
                            else -> shortStatus(ctx)
                        }
                        if (isOrderedBroadcast) {
                            resultCode = Activity.RESULT_OK
                            resultData = safeMsg
                            setResultExtras(statusExtras(ctx, intent))
                        }
                        return
                    }
                    handle(intent)
                    if (cmd == ConfigSpec.CMD_LOG_COPY) {
                        val ordered = isOrderedBroadcast
                        val extras = if (ordered) statusExtras(ctx, intent) else null
                        val pending = goAsync()
                        Thread({
                            try {
                                val message = LogStore.copy(ctx)
                                if (ordered) {
                                    pending.resultCode = Activity.RESULT_OK
                                    pending.resultData = message
                                    pending.setResultExtras(extras)
                                }
                            } catch (t: Throwable) {
                                L.hookError("ServiceHooks.logCopy", t)
                                if (ordered) {
                                    pending.resultCode = Activity.RESULT_OK
                                    pending.resultData = "复制日志失败：${t.message ?: t.javaClass.simpleName}"
                                    pending.setResultExtras(extras)
                                }
                            } finally {
                                pending.finish()
                            }
                        }, "DoubaoLogCopy").start()
                        return
                    }
                    val msg = when (cmd) {
                        ConfigSpec.CMD_EDIT_ADD -> EditHooks.setToolbar(true)
                        ConfigSpec.CMD_EDIT_REMOVE -> EditHooks.setToolbar(false)
                        ConfigSpec.CMD_LOG_SAVE -> LogStore.save(ctx)
                        ConfigSpec.CMD_LOG_CLEAR -> LogStore.clear()
                        ConfigSpec.CMD_EXIT_SAFE_MODE -> {
                            BootGuard.exitSafeMode(ctx)
                            "当前未处于安全模式，已清空启动计数。"
                        }
                        ConfigSpec.CMD_NATIVE_SCAN -> NativeBackup.scanDataTree(ctx)
                        ConfigSpec.CMD_NATIVE_RESTORE_STATUS -> NativeBackup.readRestoreStatus(ctx)
                        else -> null
                    }
                    if (isOrderedBroadcast) {
                        resultCode = Activity.RESULT_OK
                        resultData = msg ?: if (cmd == null) "已保存" else shortStatus(ctx)
                        // 豆包里正在运行的模块版本及在输入法内直接切换过的开关状态
                        setResultExtras(statusExtras(ctx, intent))
                        L.i("状态：${status(ctx)}")
                    }
                } catch (t: Throwable) {
                    L.e("处理设置广播出错", t)
                }
            }
        }
        val f = IntentFilter(ConfigSpec.ACTION_CONFIG)
        if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(r, f, Context.RECEIVER_EXPORTED)
        else ctx.registerReceiver(r, f)
    }

    private fun handle(intent: Intent) {
        val ex = intent.extras
        val cmd = intent.getStringExtra(ConfigSpec.EXTRA_CMD)
        val logWasOn = Config.b("runLog")
        if (cmd == ConfigSpec.CMD_RESET) {
            Config.clearDirty("upperGestureOn")
            Config.clearDirty("upperGestureMode")
            for (k in ConfigSpec.TOOLBAR_TOGGLE_KEYS) Config.clearDirty(k)
            Config.clearDirty("toolbarCustomOrder")
            Config.reset()
        }
        val imeSyncKeys = ConfigSpec.TOOLBAR_TOGGLE_KEYS.toSet()
        if (ex != null) {
            for (item in ConfigSpec.items) {
                if (!ex.containsKey(item.key)) continue
                if (item.key == "upperGestureOn") {
                    if (cmd == ConfigSpec.CMD_STATUS && Config.isDirty(item.key)) {
                        Config.setUpperOnFromIme(appContext, Config.upperOn)
                        continue
                    } else if (cmd != ConfigSpec.CMD_STATUS) {
                        Config.clearDirty(item.key)
                    }
                } else if (item.key in imeSyncKeys) {
                    if (cmd == ConfigSpec.CMD_STATUS && Config.isDirty(item.key)) {
                        Config.setFromIme(appContext, item.key, Config.b(item.key))
                        continue
                    } else if (cmd != ConfigSpec.CMD_STATUS) {
                        Config.clearDirty(item.key)
                    }
                }
                Config.set(item.key, ex.getBoolean(item.key, item.default))
            }
            for (item in ConfigSpec.intItems) {
                if (!ex.containsKey(item.key)) continue
                if (item.key == "upperGestureMode") {
                    if (cmd == ConfigSpec.CMD_STATUS && Config.isDirty(item.key)) {
                        Config.setUpperModeFromIme(appContext, Config.i("upperGestureMode"))
                        continue
                    } else if (cmd != ConfigSpec.CMD_STATUS) {
                        Config.clearDirty(item.key)
                    }
                }
                Config.setInt(item.key, ex.getInt(item.key, item.default))
            }
            for (item in ConfigSpec.strItems) {
                if (!ex.containsKey(item.key)) continue
                if (item.key == "toolbarCustomOrder") {
                    if (cmd == ConfigSpec.CMD_STATUS && Config.isDirty(item.key)) {
                        Config.setStrFromIme(appContext, item.key, Config.s(item.key))
                        continue
                    } else if (cmd != ConfigSpec.CMD_STATUS) {
                        Config.clearDirty(item.key)
                    }
                }
                Config.setStr(item.key, ex.getString(item.key).orEmpty().take(16000))
            }
            if (ex.containsKey(ConfigSpec.EXTRA_CUSTOM_WORDS)) Config.setCustomWords(ex.getString(ConfigSpec.EXTRA_CUSTOM_WORDS) ?: "")
        }
        Config.allowProbe()
        appContext?.let { Config.pull(it) }
        LogStore.onConfig(logWasOn)
        L.i("收到设置（cmd=$cmd）：${Config.summary()}")
        TatansBridge.refresh("设置变化")
        A11yState.refresh("设置变化")
        FullscreenMode.refresh("设置变化")
        ModuleEntries.toolbar()
        ToolbarInject.refreshToolbar()
        Sound.onConfigChanged()
        Haptic.refresh()
        if (!FullscreenMode.wanted) EditOptions.reset()
        Speaker.stop()
        if (cmd == ConfigSpec.CMD_DUMP) {
            L.forceUntil = android.os.SystemClock.uptimeMillis() + 3000
            KeyboardViewHooks.dumpAll("手动输出")
            JniHooks.queryBoardType("手动查询")
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                try {
                    ViewA11yHooks.dumpTree("手动输出")
                } catch (t: Throwable) {
                    L.e("输出控件树失败", t)
                }
            }
        }
    }

    /** 设置页显示的简短状态：模块是否生效、豆包版本、读屏和触摸浏览 */
    fun shortStatus(ctx: Context): String {
        if (BootGuard.active) {
            return "已自动进入防闪退安全模式（仅保留日志采集，暂停无障碍接管）。"
        }
        val ver = try {
            val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            val code = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
            if (ConfigSpec.isSupportedDoubao(code, pi.versionName)) ""
            else "当前豆包输入法版本 ${pi.versionName}，无障碍未测试该版本，可能有兼容问题。"
        } catch (t: Throwable) {
            ""
        }
        val on = when {
            !A11yState.moduleOn -> "模块总开关已关"
            VirtualKeys.enabled -> "模块已生效"
            else -> "模块未接管键盘（读屏没开）"
        }
        val tail = if (ver.isNotEmpty()) "。$ver" else "。"
        return "$on。${A11yState.describeShort()}$tail"
    }

    fun status(ctx: Context): String =
        "模块已在豆包输入法中加载。${versionInfo(ctx)}。${A11yState.describe()}。${Hooker.summary()}。${KeyboardViewHooks.status()}。活跃日期=${UsageTracker.datesCsv(ctx)}"
}
