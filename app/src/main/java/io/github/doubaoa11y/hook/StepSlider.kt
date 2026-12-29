package io.github.doubaoa11y.hook

import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import de.robv.android.xposed.XposedHelpers

/**
 * 豆包设置页里的分档滑块（ImeStepSlider，候选字大小等）是自己画的，读屏看不出是滑块，也拖不动。
 * 这里把它报成标准滑块：读屏上下滑（调节）一次换一档，读出当前档位。
 * 换档调用滑块自己的“选中第几档”方法，和手指拖动后松开一样，会通知豆包保存设置。
 * 设置页不一定在输入法进程里，所以这里不看模块启用状态，只改这个控件的无障碍信息。
 */
object StepSlider {
    private const val CLS = "com.bytedance.common_biz.ui.widget.ImeStepSlider"
    private var cls: Class<*>? = null

    fun install(cl: ClassLoader) {
        val c = Hooker.findClassQuiet(CLS, cl) ?: run {
            L.w("找不到分档滑块 $CLS")
            return
        }
        cls = c
        // 普通 View，不能点也没有文字，系统不把它报给读屏；量好大小后标成重要、可聚焦
        Hooker.method(c, "onSizeChanged", arrayOf(Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!),
            SafeHook("StepSlider.size", after = { p ->
                val v = p.thisObject as View
                v.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                v.isFocusable = true
            }))
        Hooker.method(View::class.java, "onInitializeAccessibilityNodeInfo", arrayOf(AccessibilityNodeInfo::class.java),
            SafeHook("StepSlider.node", after = { p ->
                val v = p.thisObject as View
                if (!c.isInstance(v)) return@SafeHook
                describe(v, p.args[0] as AccessibilityNodeInfo)
            }))
        Hooker.method(View::class.java, "performAccessibilityAction", arrayOf(Int::class.javaPrimitiveType!!, Bundle::class.java),
            SafeHook("StepSlider.action", before = { p ->
                val v = p.thisObject as View
                if (!c.isInstance(v)) return@SafeHook
                if (act(v, p.args[0] as Int, p.args[1] as Bundle?)) p.result = true
            }))
    }

    private class Members(val type: Class<*>) {
        val list = XposedHelpers.findFieldIfExists(type, "l")
        val getter = generateSequence<Class<*>>(type) { it.superclass }.mapNotNull {
            XposedHelpers.findMethodExactIfExists(it, "getCurrentStep")
        }.firstOrNull()
        val alternatives by lazy {
            generateSequence<Class<*>>(type) { it.superclass }.takeWhile { it != View::class.java }
                .flatMap { it.declaredFields.asSequence() }
                .filter { List::class.java.isAssignableFrom(it.type) }
                .filter { field -> runCatching { field.isAccessible = true }.isSuccess }.toList()
        }
        private val warnings = HashSet<String>()
        @Synchronized fun warn(reason: String) {
            if (warnings.add(reason)) L.w("分档滑块 ${type.name}：$reason")
        }
    }

    private val cache = java.util.concurrent.ConcurrentHashMap<Class<*>, Members>()
    private fun members(v: View) = cache.computeIfAbsent(v.javaClass) { Members(it) }

    private fun steps(v: View): List<*>? {
        val m = members(v)
        (runCatching { m.list?.get(v) }.getOrNull() as? List<*>)?.let { return it }
        m.warn("档位列表按字段类型降级查找")
        return m.alternatives.firstNotNullOfOrNull { field -> runCatching { field.get(v) }.getOrNull() as? List<*> }
    }

    private fun current(v: View): Int? {
        val m = members(v)
        val value = try { m.getter?.invoke(v) as? Int } catch (_: Throwable) { null }
        if (value == null) m.warn("无法读取当前档位")
        return value
    }

    private fun label(list: List<*>, i: Int): String {
        val s = list.getOrNull(i)
        return if (s is CharSequence && s.isNotBlank()) s.toString() else "第${i + 1}档"
    }

    /** 滑块旁边的标题文字（同一个父控件里的第一个文字） */
    private fun title(v: View): String? {
        var p = v.parent as? ViewGroup
        var depth = 0
        while (p != null && depth < 3) {
            for (i in 0 until p.childCount) {
                val c = p.getChildAt(i)
                if (c === v) continue
                val t = (c as? TextView)?.text?.toString()?.trim()
                if (!t.isNullOrEmpty()) return t
            }
            p = p.parent as? ViewGroup
            depth++
        }
        return null
    }

    private fun state(v: View, list: List<*>, i: Int): String = "${label(list, i)}，第${i + 1}档，共${list.size}档"

    private fun describe(v: View, info: AccessibilityNodeInfo) {
        val list = steps(v) ?: return
        if (list.isEmpty()) return
        val i = current(v)?.coerceIn(list.indices) ?: return
        info.className = "android.widget.SeekBar"
        info.contentDescription = title(v) ?: "滑块"
        val st = state(v, list, i)
        if (Build.VERSION.SDK_INT >= 30) info.stateDescription = st else info.text = st
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(
            AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT, 0f, (list.size - 1).toFloat(), i.toFloat())
        info.isFocusable = true
        info.isScrollable = true
        if (i < list.size - 1) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        if (i > 0) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
    }

    private fun act(v: View, action: Int, args: Bundle?): Boolean {
        val list = steps(v) ?: return false
        if (list.isEmpty()) return false
        val i = current(v)?.coerceIn(list.indices) ?: return false
        val target = when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> i + 1
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> i - 1
            android.R.id.accessibilityActionSetProgress ->
                args?.getFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, i.toFloat())?.toInt() ?: i
            else -> return false
        }.coerceIn(0, list.size - 1)
        if (target != i) select(v, list.size, target)
        val actual = current(v) ?: return true
        val st = state(v, list, actual.coerceIn(list.indices))
        L.i("分档滑块「${title(v) ?: ""}」：$st")
        v.announceForAccessibility(if (target == i) "已到头，$st" else st)
        return true
    }

    /**
     * 选中第 n 档：滑块自己的选档方法（会通知豆包保存），再把滑块移到那一档。
     * 选档方法 1.5.13 改名 g(I,Z,Z)（官方无障碍 lambda 调 g(档, false, true)），
     * 旧版 f(I)；按形状定位，不写死字母（见 OfficialA11ySuppressorPolicy）。
     */
    private fun select(v: View, count: Int, n: Int) {
        try {
            val methods = declaredMethodShapes(v.javaClass)
            val chosen = OfficialA11ySuppressorPolicy.chooseStepSelectMethod(methods.map { it.second })
                ?: throw NoSuchMethodException("ImeStepSlider 选档方法形状未命中")
            val m = methods.first { it.second == chosen }.first.apply { isAccessible = true }
            if (m.parameterTypes.size == 3) m.invoke(v, n, false, true) else m.invoke(v, n)
        } catch (t: Throwable) {
            L.e("分档滑块选档失败", t)
            return
        }
        try {
            val progress = if (count > 1) n * 100 / (count - 1) else 0
            XposedHelpers.callMethod(v, "setProgress", progress, false)
        } catch (_: Throwable) {
        }
        v.invalidate()
    }
}

/**
 * 宿主类（不含 View/Object）声明方法的形状表，供混淆成员按形状定位。
 * 参数类型名与 Policy 的约定一致：基本类型为 int/boolean 等关键字名。
 */
internal fun declaredMethodShapes(
    type: Class<*>,
): List<Pair<java.lang.reflect.Method, OfficialA11ySuppressorPolicy.MethodShape>> =
    generateSequence<Class<*>>(type) { it.superclass }
        .takeWhile { it != View::class.java && it != Any::class.java }
        .flatMap { it.declaredMethods.asSequence() }
        .map { m ->
            m to OfficialA11ySuppressorPolicy.MethodShape(
                name = m.name,
                paramTypeNames = m.parameterTypes.map { it.name },
                returnsVoid = m.returnType == Void.TYPE,
                isStatic = java.lang.reflect.Modifier.isStatic(m.modifiers),
            )
        }
        .toList()
