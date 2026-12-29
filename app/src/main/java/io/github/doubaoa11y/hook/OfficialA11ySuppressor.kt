package io.github.doubaoa11y.hook

import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import de.robv.android.xposed.XposedBridge
import io.github.doubaoa11y.ConfigSpec
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 压制豆包 1.5.13 官方自带无障碍层，避免与模块自己的无障碍层双节点/双播报/悬停被截。
 * 方案与证据见 work/composite-1513-mapping.md §5，共六个 hook 点：
 * 1. KeyboardView.setIdName 第二参强制 false —— 官方虚拟节点 helper 只在此处创建，核心一招；
 * 2. 9 个重写 dispatchHoverEvent 的宿主 View 恢复 ViewGroup 标准子分发（KeyboardView 走虚拟按键分支）；
 * 3. ImeAccessibility$Binding 中央 update 压制（入口与直接构造最终都调它）；
 * 4. ImeAccessibility 播报/焦点入口 + 候选 native 播报关停；
 * 5. 已创建 helper 的兜底中和（moduleOn 中途打开、键盘已带 helper 的窗口）；
 * 6. Setting 进程只压 Binding（见 Policy.plan）。
 *
 * 条件只看 moduleOn（理由见 OfficialA11ySuppressorPolicy）：关掉 moduleOn 后，
 * 官方无障碍要等输入法进程重建才恢复。旧版豆包没有这些类/方法时静默跳过，不计缺失。
 * 混淆成员一律形状定位，不写死单字母名；dispatchTouchEvent 只对模块合成点击放行（ours.9）。
 */
object OfficialA11ySuppressor {

    private const val KEYBOARD_VIEW = "com.bytedance.android.input.keyboard.KeyboardView"
    private const val IME_A11Y = "com.bytedance.common_biz.ui.accessibility.ImeAccessibility"
    private const val BINDING = "com.bytedance.common_biz.ui.accessibility.ImeAccessibility\$Binding"

    private val viewGroupHover: Method? by lazy {
        runCatching {
            ViewGroup::class.java.getDeclaredMethod("dispatchHoverEvent", MotionEvent::class.java)
        }.getOrNull()
    }

    private val viewGroupTouch: Method? by lazy {
        runCatching {
            ViewGroup::class.java.getDeclaredMethod("dispatchTouchEvent", MotionEvent::class.java)
        }.getOrNull()
    }

    fun install(cl: ClassLoader, processName: String?) {
        val plan = OfficialA11ySuppressorPolicy.plan(
            OfficialA11ySuppressorPolicy.classifyProcess(processName, ConfigSpec.TARGET_PACKAGE)
        )
        val kbView = Hooker.findClassQuiet(KEYBOARD_VIEW, cl)
        var installed = 0
        if (plan.keyboardHelper && kbView != null) installed += hookSetIdName(kbView)
        if (plan.hoverDispatch) installed += hookHoverDispatch(cl, kbView)
        if (plan.binding) installed += hookBinding(cl)
        if (plan.announceAndFocus) installed += hookAnnounceAndFocus(cl)
        if (plan.candidateSpeech) installed += hookCandidateSpeech(cl)
        if (plan.helperFallback && kbView != null) installed += hookHelperFallback(kbView)
        if (plan.touchRouterBypass) installed += hookTouchDispatch(cl)
        if (installed > 0) {
            L.i(
                "官方无障碍层压制已安装 $installed 处（进程=$processName）；" +
                    "模块总开关关闭后需重启输入法，豆包自带无障碍才会恢复"
            )
        }
    }

    private fun moduleOn(): Boolean =
        OfficialA11ySuppressorPolicy.shouldSuppress(Config.b("moduleOn"))

    /** 只 hook 本类确实声明的精确签名；旧版没有就静默跳过，不走按名降级、不计缺失。 */
    private fun hookExact(
        cls: Class<*>?,
        name: String,
        params: Array<Class<*>>,
        hook: SafeHook,
    ): Int {
        if (cls == null) return 0
        val m = cls.declaredMethods.firstOrNull {
            it.name == name && it.parameterTypes.contentEquals(params)
        } ?: return 0
        return if (Hooker.hookMember(m, hook)) 1 else 0
    }

    // Hook 1：阻止键盘 helper 创建（核心）
    private fun hookSetIdName(kbView: Class<*>): Int = hookExact(
        kbView, "setIdName",
        arrayOf(Int::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!),
        SafeHook("Suppress.setIdName", before = { p ->
            val original = p.args.getOrNull(1) as? Boolean ?: return@SafeHook
            p.args[1] = OfficialA11ySuppressorPolicy.forcedFlag(moduleOn(), original)
        }),
    )

    // Hook 2：恢复 hover 分发
    private fun hookHoverDispatch(cl: ClassLoader, kbView: Class<*>?): Int {
        val superHover = viewGroupHover ?: return 0
        var count = 0
        for (name in OfficialA11ySuppressorPolicy.HOVER_HOSTS) {
            val cls = Hooker.findClassQuiet(name, cl) ?: continue
            val m = cls.declaredMethods.firstOrNull {
                OfficialA11ySuppressorPolicy.isHoverOverride(
                    it.name, it.parameterTypes.map { t -> t.name }
                )
            } ?: continue
            val ok = Hooker.hookMember(m, SafeHook("Suppress.hover.${cls.simpleName}", before = { p ->
                if (!moduleOn()) return@SafeHook
                // 模拟 super.dispatchHoverEvent：绕过官方重写与上游 ViewGroup hook，
                // 直调 ViewGroup 实现做标准子分发；子控件的悬停照常进各自的 hook。
                p.result = XposedBridge.invokeOriginalMethod(
                    superHover, p.thisObject, arrayOf(p.args[0])
                ) as? Boolean ?: false
            }))
            if (ok) count++
        }
        // KeyboardView 单独处理：复刻上游原 ViewGroup hook 的 KeyboardView 分支
        if (kbView != null) {
            count += hookExact(
                kbView, "dispatchHoverEvent", arrayOf(MotionEvent::class.java),
                SafeHook("Suppress.hover.KeyboardView", before = { p ->
                    val active = A11yState.active
                    val editing = active && CustomToolbar.editing()
                    val v = p.thisObject as? View ?: return@SafeHook
                    val ev = p.args.getOrNull(0) as? MotionEvent ?: return@SafeHook
                    val handled = if (active && !editing) VirtualKeys.onHover(v, ev) else null
                    when (OfficialA11ySuppressorPolicy.decideKeyboardHover(active, editing, handled)) {
                        OfficialA11ySuppressorPolicy.KeyboardHover.PASS_THROUGH -> Unit
                        OfficialA11ySuppressorPolicy.KeyboardHover.CONSUME ->
                            p.result = false
                        OfficialA11ySuppressorPolicy.KeyboardHover.HANDLED_TRUE ->
                            p.result = true
                        OfficialA11ySuppressorPolicy.KeyboardHover.HANDLED_FALSE ->
                            p.result = false
                        OfficialA11ySuppressorPolicy.KeyboardHover.FALLBACK_VIEW_GROUP ->
                            p.result = XposedBridge.invokeOriginalMethod(
                                superHover, v, arrayOf(ev)
                            ) as? Boolean ?: false
                    }
                }),
            )
        }
        return count
    }

    // Hook 3：Binding 中央压制
    private fun hookBinding(cl: ClassLoader): Int {
        val binding = Hooker.findClassQuiet(BINDING, cl) ?: return 0
        val update = binding.declaredMethods.singleOrNull {
            OfficialA11ySuppressorPolicy.isBindingUpdateMethod(
                it.parameterTypes.size, it.returnType == Void.TYPE, Modifier.isStatic(it.modifiers)
            )
        }
        if (update == null) {
            L.w("官方无障碍 Binding 形状不唯一，跳过中央压制（类=${binding.name}）")
            return 0
        }
        val restoreField: Field? = binding.declaredFields.singleOrNull {
            OfficialA11ySuppressorPolicy.isRestoreFieldType(it.type.name)
        }?.apply { isAccessible = true }
        val ok = Hooker.hookMember(update, SafeHook("Suppress.Binding.update", before = { p ->
            if (!moduleOn()) return@SafeHook
            // 已 apply 过的先还原（delegate/important/子树禁用一并撤销），再跳过本次 update。
            // detach 时官方对 restore 有空判，置 null 安全（映射报告 §5.4 已证）。
            val restore = restoreField?.get(p.thisObject)
            if (restore != null) {
                runCatching { restore.javaClass.getMethod("invoke").invoke(restore) }
                    .onFailure { L.hookError("Suppress.Binding.restore", it) }
                runCatching { restoreField.set(p.thisObject, null) }
            }
            p.result = null
        }))
        return if (ok) 1 else 0
    }

    // Hook 4a：播报/焦点入口（仅主进程；Setting 进程不压，见 Policy.plan）
    private fun hookAnnounceAndFocus(cl: ClassLoader): Int {
        val imeA11y = Hooker.findClassQuiet(IME_A11Y, cl) ?: return 0
        var count = 0
        for (m in imeA11y.declaredMethods) {
            val hit = OfficialA11ySuppressorPolicy.isAnnounceOrFocusMethod(
                Modifier.isStatic(m.modifiers),
                m.returnType == Void.TYPE,
                m.parameterTypes.map { it.name },
            )
            if (!hit) continue
            val ok = Hooker.hookMember(
                m,
                SafeHook("Suppress.ImeAccessibility.${m.name}", before = { p ->
                    if (moduleOn()) p.result = null
                }),
            )
            if (ok) count++
        }
        return count
    }

    // Hook 4b：候选 native 播报关停（双播报的另一半）
    private fun hookCandidateSpeech(cl: ClassLoader): Int {
        val jni = Hooker.findClassQuiet(JniHooks.CLS, cl) ?: return 0
        var count = 0
        count += hookExact(
            jni, "setCandidateSpeechEnabled", arrayOf(Boolean::class.javaPrimitiveType!!),
            SafeHook("Suppress.candidateSpeech", before = { p ->
                val original = p.args.getOrNull(0) as? Boolean ?: return@SafeHook
                p.args[0] = OfficialA11ySuppressorPolicy.forcedFlag(moduleOn(), original)
            }),
        )
        count += hookExact(
            jni, "notifyCandidateAnnouncement",
            arrayOf(Boolean::class.javaPrimitiveType!!, String::class.java),
            SafeHook("Suppress.candidateAnnouncement", before = { p ->
                if (moduleOn()) p.result = null
            }),
        )
        return count
    }

    // Hook 5（兜底）：已创建 helper 的中和
    private fun hookHelperFallback(kbView: Class<*>): Int = hookExact(
        kbView, "setAccessibilityInputActive", arrayOf(Boolean::class.javaPrimitiveType!!),
        SafeHook("Suppress.setAccessibilityInputActive", before = { p ->
            if (!moduleOn()) return@SafeHook
            p.args[0] = false
            (p.thisObject as? View)?.let { neutralizeHelper(it) }
        }),
    )

    /**
     * 合成点击放行（ours.9 定罪）：1.5.13 四个宿主重写 dispatchTouchEvent
     * 先过官方触摸路由（InputViewRoot 的 y7.o0.c / CandidateIdleView 的
     * lm.w4.f），触摸探索开时路由吞掉全部触摸不分发子控件，模块 tapView
     * 合成 DOWN/UP 死在根层、原生工具栏点了没反应。ours.8 中和 helper
     * 没命中（helper 嵌在 lm.u4.h，宿主字段里没有），且即便命中也救不了
     * 根层吞噬。修法：只在模块注入合成点击期间（VirtualKeys.injecting）
     * 恢复 ViewGroup 标准子分发，真手指触摸走官方路由不动。
     */
    private fun hookTouchDispatch(cl: ClassLoader): Int {
        val superTouch = viewGroupTouch ?: return 0
        var count = 0
        for (name in OfficialA11ySuppressorPolicy.TOUCH_HOSTS) {
            val cls = Hooker.findClassQuiet(name, cl) ?: continue
            val m = cls.declaredMethods.firstOrNull {
                OfficialA11ySuppressorPolicy.isTouchOverride(
                    it.name, it.parameterTypes.map { t -> t.name }
                )
            } ?: continue
            val ok = Hooker.hookMember(m, SafeHook("Suppress.touch.${cls.simpleName}", before = { p ->
                if (!OfficialA11ySuppressorPolicy.shouldBypassTouchRouter(moduleOn(), VirtualKeys.injecting)) {
                    return@SafeHook
                }
                p.result = XposedBridge.invokeOriginalMethod(
                    superTouch, p.thisObject, arrayOf(p.args[0])
                ) as? Boolean ?: false
            }))
            if (ok) count++
        }
        return count
    }

    private fun neutralizeHelper(v: View) {
        // 字段名未混淆；兜底按形状找：类型父类为 ExploreByTouchHelper 的字段
        val f = generateSequence<Class<*>>(v.javaClass) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .firstOrNull {
                it.name == "mAccessibilityHelper" ||
                    it.type.superclass?.name ==
                    "androidx.customview.widget.ExploreByTouchHelper"
            }
            ?.apply { isAccessible = true } ?: return
        if (f.get(v) == null) return
        // 清 delegate：经宿主 classloader 反射 ViewCompat，避免模块直接依赖宿主的 androidx 版本
        runCatching {
            val hostCl = v.javaClass.classLoader
            val vc = hostCl.loadClass("androidx.core.view.ViewCompat")
            vc.getMethod(
                "setAccessibilityDelegate", View::class.java,
                hostCl.loadClass("androidx.core.view.AccessibilityDelegateCompat"),
            ).invoke(null, v, null)
        }.onFailure { L.hookError("Suppress.neutralizeHelper.delegate", it) }
        runCatching { f.set(v, null) }
            .onFailure { L.hookError("Suppress.neutralizeHelper.field", it) }
        v.sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        L.i("官方键盘 helper 已兜底中和（moduleOn 中途打开的窗口）")
    }
}
