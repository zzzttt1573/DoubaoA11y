package io.github.doubaoa11y.hook

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import de.robv.android.xposed.XposedBridge
import java.lang.ref.WeakReference

/**
 * 超级联想适配（ours.10 搬旧模块丙丁+桥门，按 1.5.13 锚点重写）：
 * 面板是真 View 树，但候选整表异步到达、点选整句上屏都没有任何
 * 无障碍播报，标题行关闭键 30dp 小盒被满幅标题盖死，官方 1.5.13
 * 一件没修。本对象补三件：
 *
 *  1. 面板信号：构造钩挂附着监听维护 [isOpen]，附着/脱附各调一次
 *     TatansBridge.update（桥联想门，readerPanelOpen 并入 isOpen，
 *     与播报开关无关）。
 *  2. 播报（开关 superAssocSpeak 默认关）：到达播「超级联想 共 N 条」
 *     （布局回调数候选项、300ms 去抖）；上屏确认 hook
 *     KeyboardJni.commitString 记账来源串 super_association 的请求，
 *     InputHooks 落字时三条全立才播「已上屏：…」（判据见
 *     AssocAnnouncePolicy，旧 caller 特征帧判据在 1.5.13 已失效）。
 *  3. 关闭转调 [dismiss]：形状定位 InputViewRoot 关闭方法（两参/
 *     三参形），调用后验面板真脱附，未脱附返回 false 回退真按钮
 *     合成点击（焦点标志门会让转调空转）。
 *
 * 发送后联想不在此列：Java 层无观察面，不做。
 */
object SuperAssocAnnounce {

    const val PANEL_CLASS =
        "com.bytedance.android.input.keyboard.superassociation.SuperAssociationView"
    private const val ITEM_CLASS =
        "com.bytedance.android.input.keyboard.superassociation.SuperAssociationCandidatesView\$b"
    private const val INPUT_VIEW_ROOT_CLASS =
        "com.bytedance.android.input.keyboard.areacontrol.InputViewRoot"
    private const val CLOSE_REASON_CLASS =
        "com.bytedance.android.input.keyboard.superassociation.SuperAssociationCloseReason"

    /** 条数稳定确认的去抖窗 */
    private const val STABLE_MS = 300L

    /** 同一句上屏确认的抑制窗（双通道重复落字防双播） */
    private const val CONFIRM_DEDUPE_MS = 1200L

    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var panelRef: WeakReference<View>? = null

    @Volatile
    private var panelAttached = false

    private var pendingCount = -1
    private var lastAnnounced = 0
    private var lastConfirmText: String? = null
    private var lastConfirmAt = 0L

    /** 最近一次 super_association 来源 commitString 请求记账 */
    @Volatile
    private var requestText: String? = null

    @Volatile
    private var requestAt = 0L

    private fun enabled(): Boolean =
        Config.b("moduleOn") && Config.b("superAssocSpeak")

    /** 面板是否开着（天坦桥联想门用，与播报开关无关）。 */
    fun isOpen(): Boolean = panelAttached

    fun install(cl: ClassLoader) {
        val panel = Hooker.findClassQuiet(PANEL_CLASS, cl) ?: run {
            L.i("超级联想面板类不在场，播报/桥门跳过（旧版豆包）")
            return
        }
        try {
            XposedBridge.hookAllConstructors(panel, SafeHook("SuperAssoc.ctor", after = { p ->
                (p.thisObject as? View)?.let { onPanelCreated(it) }
            }))
        } catch (t: Throwable) {
            L.hookError("SuperAssocAnnounce.install", t)
            return
        }
        installCommitStringHook(cl)
        InputHooks.onCommit { _, text, _ -> onCommit(text) }
        L.i("超级联想播报已装（开关 superAssocSpeak=${Config.b("superAssocSpeak")}，面板类已找到）")
    }

    /**
     * 上屏请求记账：hook KeyboardJni.commitString(String,Z,String,
     * StartupCallback) 精确签名，第三参逐字 super_association 才记。
     * 类/方法找不到记缺失行跳过（到达播报与桥门不受影响）。
     */
    private fun installCommitStringHook(cl: ClassLoader) {
        val jni = Hooker.findClassQuiet(JniHooks.CLS, cl) ?: run {
            L.w("超级联想上屏记账：找不到 KeyboardJni，确认播报跳过")
            return
        }
        val m = jni.declaredMethods.firstOrNull {
            it.name == "commitString" && it.parameterTypes.size == 4 &&
                it.parameterTypes[0] == String::class.java &&
                it.parameterTypes[1] == Boolean::class.javaPrimitiveType &&
                it.parameterTypes[2] == String::class.java
        } ?: run {
            L.w("超级联想上屏记账：commitString 四参形状未命中，确认播报跳过")
            return
        }
        Hooker.hookMember(m, SafeHook("SuperAssoc.commitString", before = { p ->
            val source = p.args.getOrNull(2) as? String
            if (AssocAnnouncePolicy.isSuperAssocSource(source)) {
                requestText = p.args.getOrNull(0) as? String
                requestAt = SystemClock.uptimeMillis()
                L.i("超级联想上屏请求记账「${requestText?.take(24)}」")
            }
        }))
    }

    private fun onPanelCreated(panel: View) {
        panel.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            private var layoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null

            override fun onViewAttachedToWindow(v: View) {
                panelRef = WeakReference(v)
                panelAttached = true
                pendingCount = -1
                lastAnnounced = 0
                val listener = ViewTreeObserver.OnGlobalLayoutListener { onLayout(v) }
                layoutListener = listener
                v.viewTreeObserver.addOnGlobalLayoutListener(listener)
                L.i("超级联想面板开启")
                try {
                    TatansBridge.update("联想打开")
                } catch (_: Throwable) {
                }
            }

            override fun onViewDetachedFromWindow(v: View) {
                if (panelRef?.get() === v) panelAttached = false
                layoutListener?.let {
                    try {
                        v.viewTreeObserver.removeOnGlobalLayoutListener(it)
                    } catch (_: Throwable) {
                    }
                }
                layoutListener = null
                main.removeCallbacks(stableCheck)
                pendingCount = -1
                lastAnnounced = 0
                L.i("超级联想面板关闭")
                try {
                    TatansBridge.update("联想关闭")
                } catch (_: Throwable) {
                }
            }
        })
    }

    private fun onLayout(panel: View) {
        if (!enabled() || !panelAttached) return
        val count = countItems(panel)
        if (count == pendingCount) return
        pendingCount = count
        main.removeCallbacks(stableCheck)
        main.postDelayed(stableCheck, STABLE_MS)
    }

    private val stableCheck: Runnable = Runnable {
        val panel = panelRef?.get() ?: return@Runnable
        if (!enabled() || !panelAttached || !panel.isAttachedToWindow) return@Runnable
        val count = countItems(panel)
        if (count != pendingCount) {
            pendingCount = count
            main.postDelayed(stableCheck, STABLE_MS)
            return@Runnable
        }
        if (count == lastAnnounced) return@Runnable
        lastAnnounced = count
        val text = AssocAnnouncePolicy.arrivalText(count) ?: return@Runnable
        L.i("超级联想候选到达 条数=$count")
        Speaker.speak(text)
    }

    private fun countItems(root: View): Int {
        var n = if (root.javaClass.name == ITEM_CLASS) 1 else 0
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) n += countItems(root.getChildAt(i))
        }
        return n
    }

    private fun onCommit(text: String) {
        if (!enabled()) return
        val age = SystemClock.uptimeMillis() - requestAt
        val speak = AssocAnnouncePolicy.confirmationText(
            text, panelAttached, requestText, age,
        ) ?: return
        val now = SystemClock.uptimeMillis()
        if (speak == lastConfirmText && now - lastConfirmAt < CONFIRM_DEDUPE_MS) return
        lastConfirmText = speak
        lastConfirmAt = now
        // 记账消费掉，同一请求不重复确认下一句同文落字
        requestText = null
        L.i("超级联想上屏确认「${text.take(24)}」")
        Speaker.speak(speak)
    }

    // ---------------- 丁 · 面板关闭转调 ----------------

    /**
     * 转调宿主官方拆除：从面板内任一视图向上找 InputViewRoot，
     * 按形状定位关闭方法（不写死混淆名 w/n/p），两参形传
     * (true, MANUAL)，三参形传 (true, MANUAL, null)——与真关闭
     * 按钮监听同参同路。调用后校验面板真脱附：焦点标志门关闭时
     * 转调空转、面板还在，返回 false 让调用方回退真按钮合成点击。
     * 任何一环对不上返回 false，异常全兜底。
     */
    fun dismiss(from: View): Boolean {
        return try {
            var cur: View? = from
            var ivr: View? = null
            while (cur != null) {
                if (cur.javaClass.name == INPUT_VIEW_ROOT_CLASS) {
                    ivr = cur
                    break
                }
                cur = cur.parent as? View
            }
            val target = ivr ?: return false
            val reasonCls = Class.forName(
                CLOSE_REASON_CLASS, false, target.javaClass.classLoader,
            )
            val manual = reasonCls.enumConstants
                ?.firstOrNull { (it as? Enum<*>)?.name == "MANUAL" } ?: return false
            val candidates = target.javaClass.declaredMethods.filter {
                !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                    it.returnType == Void.TYPE
            }
            val arity = AssocClosePolicy.chooseDismissArity(
                candidates.map { m -> m.parameterTypes.map { it.name } },
            ) ?: run {
                L.w("超级联想关闭形状未唯一命中，回退真按钮")
                return false
            }
            val m = candidates.first {
                AssocClosePolicy.isDismissShape(it.parameterTypes.map { t -> t.name }) &&
                    it.parameterTypes.size == arity
            }
            m.isAccessible = true
            if (arity == 2) m.invoke(target, true, manual)
            else m.invoke(target, true, manual, null)
            val panel = panelRef?.get()
            val detached = panel == null || !panel.isAttachedToWindow || !panelAttached
            L.i("超级联想标题行左段转调关闭 arity=$arity 脱附=$detached")
            detached
        } catch (t: Throwable) {
            L.hookError("SuperAssocAnnounce.dismiss", t)
            false
        }
    }
}
