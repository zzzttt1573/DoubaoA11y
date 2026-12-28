package io.github.doubaoa11y.hook

import android.os.Handler
import android.os.Looper
import de.robv.android.xposed.XposedHelpers
import java.lang.reflect.Modifier

/**
 * KeyboardJni：原生层回调 Java 的静态方法。阶段 0 只记日志，参数原样输出。
 */
object JniHooks {
    const val CLS = "com.bytedance.android.doubaoime.KeyboardJni"

    var jniClass: Class<*>? = null
        private set
    private val main = Handler(Looper.getMainLooper())

    /** 需要记录的回调（按名称 hook 全部重载） */
    private val callbacks = listOf(
        "PlayKeyClick",
        "DoFunctionKey",
        "DoCommit",
        "notifyCandidateBarPinyin",
        "notifyCandidateBarSnapshot",
        "notifyCandidateBarToolbarTab",
        "notifyMoreCandidateSnapshot",
        "onKeyboardBoardTypeChanged",
        "StartAsrOnSpaceLPress",
        "AsrStopCommand",
        "showToast",
        "hideToast",
        "onSendStateChanged",
        "triggerLongPressVibrate",
    )

    fun install(cl: ClassLoader) {
        val c = Hooker.findClass(CLS, cl) ?: return
        jniClass = c
        installPinyinLocationHook(c, cl)
        for (name in callbacks) {
            Hooker.byName(c, name, SafeHook("KeyboardJni.$name", before = { p ->
                if (A11yState.recording && Config.b("logJni")) {
                    L.i("JNI $name/${p.args.size}参 线程=${Thread.currentThread().name} ${Fmt.args(p.args)}")
                }
                if (name == "showToast" && A11yState.recording) {
                    val msg = p.args.firstOrNull { it is CharSequence && it.isNotBlank() }?.toString()?.trim()
                    if (!msg.isNullOrEmpty()) KeyboardOps.onToolbarTip(msg)
                }
            }))
        }

        // 调试：豆包自己加载更多候选时的参数（Java 调原生的实例方法）
        Hooker.byName(c, "onCandidateBarCandidateLoadMore", SafeHook("KeyboardJni.loadMore", before = { p ->
            if (A11yState.recording && Config.b("logJni")) L.i("JNI onCandidateBarCandidateLoadMore ${Fmt.args(p.args)}")
        }))

        // 空格长按在语音启动前取消后，拦住原生层迟到的 StartAsrOnSpaceLPress，避免卡住语音面板
        val intType = Int::class.javaPrimitiveType!!
        val spaceAsrGuard = SafeHook("space.cancelAsr", before = { p ->
            if (A11yState.recording && VirtualKeys.shouldBlockSpaceAsr()) {
                L.i("拦截已取消的空格长按语音 StartAsrOnSpaceLPress")
                p.result = null
            }
        })
        if (!Hooker.method(c, "StartAsrOnSpaceLPress", arrayOf(intType, intType), spaceAsrGuard)) {
            L.w("StartAsrOnSpaceLPress(int, int) 未命中，降级按方法名拦截")
            Hooker.byName(c, "StartAsrOnSpaceLPress", spaceAsrGuard)
        }

        // 手写落笔完成发起识别：无论是否经过直接触摸通道，均在此标记手写会话与输入活跃时间，
        // 避免长耗时落笔导致随后 setComposingText/onUpdateSelection 被误判为外部光标移动，或被 movedOnSinceTap 吞读首候选。
        Hooker.byName(c, "recognizeHandwriting", SafeHook("candidate.handwriting", before = {
            if (A11yState.recording) Candidates.markHandwriting()
        }))

        // 候选栏更新：朗读第一个候选
        Hooker.byName(c, "notifyCandidateBarSnapshot", SafeHook("candidate.speak", after = { p ->
            Candidates.onSnapshot(p.args)
        }))

        // 删除全部拼音不一定再发候选快照，拼音栏清空也要结束候选导航。
        Hooker.method(c, "notifyCandidateBarPinyin", arrayOf(String::class.java, String::class.java),
            SafeHook("candidate.pinyinCleared", after = { p ->
                if (p.args.size == 2 && p.args.all { it == null || (it is String && it.isBlank()) }) {
                    Candidates.onPinyinCleared()
                }
            }))

        // 1.5.5 删除最后一个拼音时只切回闲置工具栏，不发送空候选/空拼音快照。
        // tab=0 是豆包的 show idle 分支；其他 tab 不代表结束组字，不能清理。
        Hooker.method(c, "notifyCandidateBarToolbarTab",
            arrayOf(Int::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!),
            SafeHook("candidate.toolbarTab", after = { p ->
                // 等原生删除调用返回再查询，避免回调中引擎状态尚未更新。
                if (p.args.getOrNull(0) == 0) main.post { Candidates.onToolbarIdle() }
            }))

        // 键盘类型切换：真正的处理被 post 到主线程，处理完再查询类型。
        // 这个 lambda 的编号随豆包版本变：1.5.4 是 $49，1.5.5 是 $51，豆包里有哪个就钩哪个
        val declared = try {
            c.declaredMethods.map { it.name }.toSet()
        } catch (t: Throwable) {
            L.hookError("boardTypeChanged.names", t)
            emptySet()
        }
        // 捕获豆包用户词库 owner 路径供常用语手势直连读取
        if ("initKeyboard" in declared) {
            Hooker.byName(c, "initKeyboard", SafeHook("KeyboardJni.initKeyboard", before = { p ->
                PhraseNav.onInitKeyboard(p.args)
            }))
        }
        if ("upgradeCommonPhraseDict" in declared) {
            Hooker.byName(c, "upgradeCommonPhraseDict", SafeHook("KeyboardJni.upgradeCommonPhraseDict", before = { p ->
                PhraseNav.onOwnerUpdated(p.args)
            }))
        }
        val lambdaName = listOf("lambda\$onKeyboardBoardTypeChanged\$49", "lambda\$onKeyboardBoardTypeChanged\$51")
            .firstOrNull { it in declared }
            ?: declared.firstOrNull { it.startsWith("lambda\$onKeyboardBoardTypeChanged\$") }
        val queried = lambdaName != null && Hooker.byName(c, lambdaName, SafeHook("boardTypeChanged.lambda", after = { _ ->
            if (A11yState.recording && Config.b("queryNative")) queryBoardType("键盘切换后")
            if (A11yState.recording) ViewA11yHooks.dumpTreeLater("键盘切换后")
        }))
        if (!queried) {
            // 降级：自己 post 一次
            Hooker.byName(c, "onKeyboardBoardTypeChanged", SafeHook("boardTypeChanged.post", after = { _ ->
                if (A11yState.recording && Config.b("queryNative")) main.postDelayed({ queryBoardType("键盘切换后(降级)") }, 50)
            }))
        }
    }

    /**
     * 跟随豆包原生“拼音显示位置”设置（pinyin_location_style）：
     * 当用户设为“拼音显示在候选栏（0）”时，豆包在搜索框（kIME_ACTION_SEARCH）仍会走
     * applyCompStrWithResult 的搜索框分支强行写 setComposingText，导致上屏时读屏朗读“你好替换了nh”。
     * 在 isSupportPinyinInEditor() 返回 false 即可让引擎与 Java 侧统一走候选栏拼音，不干扰“编辑框显示（1）”。
     */
    private fun installPinyinLocationHook(c: Class<*>, cl: ClassLoader) {
        try {
            val target = c.getDeclaredMethod("isSupportPinyinInEditor")
            require(Modifier.isStatic(target.modifiers) && target.returnType == Boolean::class.javaPrimitiveType)
            val settings = cl.loadClass("com.bytedance.android.input.common.SettingsConfigNext")
            val read = settings.getDeclaredMethod("d", String::class.java)
            require(Modifier.isStatic(read.modifiers))
            read.isAccessible = true
            val logged = java.util.concurrent.atomic.AtomicBoolean()
            var key: String? = null
            Hooker.hookMember(target, SafeHook("KeyboardJni.pinyinLocation", before = { p ->
                if (!A11yState.recording) return@SafeHook
                val ctx = ServiceHooks.appContext ?: ViewA11yHooks.service ?: return@SafeHook
                try {
                    val settingKey = key ?: run {
                        val id = ctx.resources.getIdentifier("pinyin_location_style", "string", ctx.packageName)
                        if (id == 0) {
                            key = ""
                            error("未找到 pinyin_location_style 字符串资源")
                        }
                        ctx.getString(id).also { key = it }
                    }
                    if (settingKey.isNotEmpty() && read.invoke(null, settingKey) == 0) {
                        p.result = false
                    }
                } catch (t: Throwable) {
                    if (logged.compareAndSet(false, true)) L.hookError("读取豆包拼音位置设置失败，沿用豆包原逻辑", t)
                }
            }))
        } catch (t: Throwable) {
            L.hookError("JniHooks.pinyinLocation 不可用，沿用豆包原逻辑", t)
        }
    }

    fun jni(): Any? = try {
        XposedHelpers.callStaticMethod(jniClass, "getKeyboardJni")
    } catch (t: Throwable) {
        L.hookError("getKeyboardJni", t)
        null
    }

    /** 当前是不是英文键盘（键盘切换后查询得到） */
    @Volatile
    var isEnglish = false
        private set

    /** 查询键盘类型（这几个原生方法豆包自己也在主线程调用，安全） */
    fun queryBoardType(why: String) {
        val j = jni() ?: return
        val sb = StringBuilder("键盘类型（$why）：")
        var type: String? = null
        var kbd: Int? = null
        for (m in listOf("getKeyboardType", "getCurrentKbdType", "IsEnglishKeyboard")) {
            val r = try {
                val v = XposedHelpers.callMethod(j, m)
                if (m == "getKeyboardType") type = v as? String
                if (m == "getCurrentKbdType") kbd = v as? Int
                Fmt.arg(v)
            } catch (t: Throwable) {
                "出错:${t.javaClass.simpleName}"
            }
            sb.append(m).append('=').append(r).append(' ')
            if (m == "IsEnglishKeyboard") isEnglish = r == "true"
        }
        L.i(sb.toString())
        if (why.startsWith("键盘切换后")) KeyboardState.onBoard(type, kbd)
    }

    /** 调试：跟踪 KeyboardJni 全部非原生静态方法（跳过 get/is 开头和 lambda，量依然很大） */
    fun installTraceAll() {
        val c = jniClass ?: return
        var n = 0
        for (m in c.declaredMethods) {
            val mod = m.modifiers
            if (!Modifier.isStatic(mod) || Modifier.isNative(mod) || m.isSynthetic) continue
            val name = m.name
            if (name in callbacks || name.startsWith("lambda$") || name.startsWith("access$") ||
                name.startsWith("get") || name.startsWith("is")) continue
            if (Hooker.hookMember(m, SafeHook("trace.$name", before = { p ->
                    if (A11yState.recording) L.i("JNI跟踪 ${Hooker.sig(m)} ${Fmt.args(p.args)}")
                }))) n++
        }
        L.i("已开启 KeyboardJni 全量跟踪：$n 个方法")
    }
}
