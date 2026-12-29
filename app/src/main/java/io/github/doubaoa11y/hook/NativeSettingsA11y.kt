package io.github.doubaoa11y.hook

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.CompoundButton
import android.widget.TextView
import de.robv.android.xposed.XposedHelpers
import java.util.Collections
import java.util.WeakHashMap

/**
 * 豆包自己的设置页（:Setting 进程）补无障碍信息。思路来自社区 fork 0.6.8，按本项目重写。
 *
 * - 开关（SwitchCompat）：有状态没名字，补上行标题，状态读“已开启/已关闭”。
 * - 首页三行开关被整行透明点击层盖着，焦点落在点击层上，在它身上补名字和状态。
 * - 自绘复选框（ImeCheckBox）：状态不在无障碍树里，补“可勾选”和当前状态，单选组读“已选中/未选中”。
 * - 连续滑块（ImeStepSlider 的百分比样式）：报成标准滑块，读屏上下滑一次调 10%。
 *   有档位列表的分档样式归 StepSlider，两边不重叠。
 * - 智能联想三选一入口（复合版 ours.2 恢复 fork 通法四，上游重写时漏掉）：
 *   行根补正名＋单选选中态，行内文本过白名单才绑。
 *
 * 只挂 AccessibilityDelegate、只在方法执行后补信息，不改豆包的点击、保存和界面。
 * 模块总开关关着就什么都不补。
 */
object NativeSettingsA11y {
    private const val WIDGET_PKG = "com.bytedance.common_biz.ui.widget."
    private const val LIST_ITEM = WIDGET_PKG + "ImeListItemView"
    private const val TITLE_IMAGE_ITEM = WIDGET_PKG + "ImeTitleImageItemView"
    private const val TITLE_PROGRESS = WIDGET_PKG + "ImeTitleProgressView"
    private const val CHECKBOX = WIDGET_PKG + "ImeCheckBox"
    private const val CHECKBOX_LIST = WIDGET_PKG + "ImeCheckBoxList"
    private const val SLIDER = WIDGET_PKG + "ImeStepSlider"
    private const val MAIN_FRAGMENT = "com.bytedance.android.input.fragment.settings.MainFragment"
    private const val BASE_FRAGMENT =
        "com.bytedance.android.input.fragment.settings.BaseSettingsFragment"
    private const val ASSO_FRAGMENT =
        "com.bytedance.android.input.fragment.settings.IntelligentAssociationFragment"
    private const val CARD_ID_NAME = "settings_image_check_box"

    /** 首页被透明点击层整行盖住的三个开关 */
    private val OVERLAY_NAMES = listOf(
        "clickable_view_enable_report_inputdata",
        "clickable_view_enable_cloud",
        "clickable_view_enable_ai_assistant",
    )

    private var rowClasses: List<Class<*>> = emptyList()
    private var checkboxCls: Class<*>? = null
    private var checkboxListCls: Class<*>? = null
    private var sliderCls: Class<*>? = null

    /** 已挂过的控件，防止重复挂；弱引用，页面关了自动释放 */
    private val attached: MutableSet<View> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

    /** 设置页进程从模块 Provider 读取总开关；读取失败不改宿主界面。 */
    @Volatile
    private var moduleOn: Boolean? = null

    private fun on(ctx: Context?): Boolean {
        moduleOn?.let { return it }
        if (ctx != null) refreshModuleOn(ctx)
        // 读不到总开关时默认开（旧 fork 口径）：补标签只加语义，
        // 失败缓存成关会让整页标签永久缺席且无从察觉（ours.1-4 嫌疑）。
        return moduleOn ?: true
    }

    @Suppress("DEPRECATION")
    private fun refreshModuleOn(ctx: Context) {
        moduleOn = try {
            // 与模块设置页使用同一个数据源，避免 :Setting 进程的偏好缓存过期。
            ctx.contentResolver.call(io.github.doubaoa11y.SettingsProvider.URI, "dump", null, null)
                ?.getBoolean("moduleOn", true)
        } catch (t: Throwable) {
            L.e("设置页读取模块总开关失败，按默认开补标签", t)
            null
        }
    }

    fun install(cl: ClassLoader) {
        rowClasses = listOf(LIST_ITEM, TITLE_IMAGE_ITEM, TITLE_PROGRESS)
            .mapNotNull { Hooker.findClassQuiet(it, cl) }
        checkboxCls = Hooker.findClassQuiet(CHECKBOX, cl)
        checkboxListCls = Hooker.findClassQuiet(CHECKBOX_LIST, cl)
        sliderCls = Hooker.findClassQuiet(SLIDER, cl)
        // 1.5.13 官方设置页整树绑定（v4）在场时，开关/滑块/整行标签归官方，
        // 我方只补官方没覆盖的自绘复选（语音页口水词等单选）与联想入口，
        // 不再整树扫漏抢 delegate（双层打架正是 ours.3/4 无效形态）。
        val officialSettings = Hooker.findClassQuiet(
            "com.bytedance.android.input.fragment.settings.v4", cl
        ) != null
        if (officialSettings) {
            installCheckBoxes()
            installAssoEntries(cl)
            installCheckListLabeling(cl)
            installUnsupportedUnlock(cl)
            L.i("官方设置页无障碍在场：只补复选缺口+解锁暂不支持行，不抢官方标签")
        } else {
            installMainPage(cl)
            installSwitches()
            installCheckBoxes()
            installSliders()
            installAssoEntries(cl)
            installGenericSweep(cl)
            installUnsupportedUnlock(cl)
        }
        L.i("豆包设置页无障碍已装：行类 ${rowClasses.size}/3，复选框 ${checkboxCls != null}，滑块 ${sliderCls != null}")
    }

    // ---------------- 开关：有状态，没名字 ----------------

    private fun installSwitches() {
        // 开关的初值和点击切换都走 setChecked，在它之后挂上补名字的 Delegate
        Hooker.method(
            CompoundButton::class.java, "setChecked", arrayOf(Boolean::class.javaPrimitiveType!!),
            SafeHook("NativeSettingsA11y.switch", after = { p ->
                val sw = p.thisObject as? CompoundButton ?: return@SafeHook
                if (!on(sw.context)) return@SafeHook
                attachSwitchDelegate(sw)
                refreshSwitchFields(sw)
            })
        )
    }

    /** 开关所在的设置行；不在设置行里的开关不管 */
    private fun settingsRowOf(v: View): View? {
        var p = v.parent as? View
        var depth = 0
        while (p != null && depth < 10) {
            if (rowClasses.any { it.isInstance(p) }) return p
            p = p.parent as? View
            depth++
        }
        return null
    }

    private fun attachSwitchDelegate(sw: CompoundButton) {
        if (!attached.add(sw)) return
        sw.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                try {
                    val cb = host as? CompoundButton ?: return
                    titleForToggle(cb)?.let { info.contentDescription = it }
                    info.isCheckable = true
                    info.isChecked = cb.isChecked
                    if (Build.VERSION.SDK_INT >= 30) info.stateDescription = switchState(cb.isChecked)
                } catch (t: Throwable) {
                    L.hookError("NativeSettingsA11y.switchNode", t)
                }
            }
        }
    }

    /** 控件自己的描述也写一份，读屏不重建节点时也能拿到 */
    private fun refreshSwitchFields(sw: CompoundButton) {
        try {
            titleForToggle(sw)?.let { sw.contentDescription = it }
            if (Build.VERSION.SDK_INT >= 30) sw.stateDescription = switchState(sw.isChecked)
        } catch (t: Throwable) {
            L.hookError("NativeSettingsA11y.refreshSwitch", t)
        }
    }

    private fun switchState(checked: Boolean) =
        SettingsLabelPolicy.switchState(checked)

    /** 开关标题：已知设置行优先；不在已知行类里就逐级往上找同行文字（语音页等新行型）。 */
    private fun titleForToggle(v: View): String? {
        settingsRowOf(v)?.let { rowTitle(it, v)?.let { t -> return t } }
        var p = v.parent as? View
        var depth = 0
        while (p != null && depth < 6) {
            val t = SettingsLabelPolicy.titleOf(
                listOf(
                    (findById(p, "item_title") as? TextView)?.text?.toString(),
                    (findById(p, "check_box_text") as? TextView)?.text?.toString(),
                    firstText(p, v),
                )
            )
            // 只认近身一两层的文字，避免把整页标题安到开关头上
            if (t != null && depth <= 2) return t
            p = p.parent as? View
            depth++
        }
        return null
    }

    /** 行标题：先按 id 找，找不到用行里第一段文字（跳过开关本身） */
    private fun rowTitle(row: View, exclude: View?): String? {
        for (name in listOf("item_title", "progress_item_title")) {
            val t = (findById(row, name) as? TextView)?.text?.toString()?.trim()
            if (!t.isNullOrEmpty()) return t
        }
        return firstText(row, exclude)
    }

    private fun findById(root: View, name: String): View? = try {
        val id = root.resources.getIdentifier(name, "id", root.context.packageName)
        if (id != 0) root.findViewById(id) else null
    } catch (_: Throwable) {
        null
    }

    private fun firstText(root: View, exclude: View?): String? {
        if (root === exclude || root is CompoundButton) return null
        if (root is TextView) {
            val t = root.text?.toString()?.trim()
            if (!t.isNullOrEmpty()) return t
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) firstText(root.getChildAt(i), exclude)?.let { return it }
        }
        return null
    }

    private fun findSwitch(row: View): CompoundButton? {
        for (name in listOf("item_switch_button", "item_switch", "progress_item_switch")) {
            (findById(row, name) as? CompoundButton)?.let { return it }
        }
        return firstSwitch(row)
    }

    private fun firstSwitch(root: View): CompoundButton? {
        if (root is CompoundButton) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) firstSwitch(root.getChildAt(i))?.let { return it }
        }
        return null
    }

    // ---------------- 首页：透明点击层盖着的开关 ----------------

    private fun installMainPage(cl: ClassLoader) {
        val frag = Hooker.findClassQuiet(MAIN_FRAGMENT, cl) ?: run {
            L.w("豆包设置页无障碍：找不到设置首页，首页点击层跳过")
            return
        }
        Hooker.method(frag, "onViewCreated", arrayOf(View::class.java, Bundle::class.java),
            SafeHook("NativeSettingsA11y.mainPage", after = { p ->
                val root = p.args[0] as? View ?: return@SafeHook
                // 每次进设置首页重读总开关：在模块设置里刚改过的，回到豆包设置就生效
                refreshModuleOn(root.context)
                if (moduleOn == false) return@SafeHook
                root.post { if (on(root.context)) ModuleEntries.settings(root) }
                for (name in OVERLAY_NAMES) findById(root, name)?.let { attachOverlayDelegate(it) }
            }))
    }

    private fun attachOverlayDelegate(ov: View) {
        if (!attached.add(ov)) return
        try {
            ov.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            ov.isFocusable = true
        } catch (_: Throwable) {
        }
        ov.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                try {
                    val row = overlayRow(host) ?: return
                    rowTitle(row, null)?.let { info.contentDescription = it }
                    val sw = findSwitch(row) ?: return
                    info.className = "android.widget.Switch"
                    info.isCheckable = true
                    info.isChecked = sw.isChecked
                    if (Build.VERSION.SDK_INT >= 30) info.stateDescription = switchState(sw.isChecked)
                } catch (t: Throwable) {
                    L.hookError("NativeSettingsA11y.overlayNode", t)
                }
            }
        }
    }

    /** 点击层盖住的行：布局里点击层紧跟在行后面，同一个父容器里往前找 */
    private fun overlayRow(ov: View): View? {
        val parent = ov.parent as? ViewGroup ?: return null
        for (i in parent.indexOfChild(ov) - 1 downTo 0) {
            val c = parent.getChildAt(i)
            if (rowClasses.any { it.isInstance(c) }) return c
        }
        return null
    }

    // ---------------- 自绘复选框：状态不在无障碍树里 ----------------

    private fun installCheckBoxes() {
        val cls = checkboxCls ?: run {
            L.w("豆包设置页无障碍：找不到 ImeCheckBox，复选框跳过")
            return
        }
        Hooker.method(cls, "setChecked", arrayOf(Boolean::class.javaPrimitiveType!!),
            SafeHook("NativeSettingsA11y.checkSet", after = { p ->
                val cb = p.thisObject as? View ?: return@SafeHook
                if (on(cb.context)) attachCheckBox(cb)
            }))
        // 布局里直接给初值的复选框不走 setChecked，挂到窗口时补
        Hooker.method(View::class.java, "onAttachedToWindow", emptyArray(),
            SafeHook("NativeSettingsA11y.checkAttach", after = { p ->
                val v = p.thisObject as? View ?: return@SafeHook
                if (cls.isInstance(v) && on(v.context)) attachCheckBox(v)
            }))
    }

    private fun attachCheckBox(cb: View) {
        try {
            val target = checkTarget(cb)
            val label = checkLabel(cb, target)
            val radio = isRadioGroup(cb)
            // 直写控件本身：读屏焦点落在复选图/整行时不靠节点重建也能读到名字
            // （语音页单选列表此前只挂 Delegate，焦点停在无名图片上读不出）
            val checked = checkState(cb)
            if (!label.isNullOrEmpty()) {
                cb.contentDescription = label
                if (target !== cb && target.contentDescription.isNullOrBlank()) {
                    target.contentDescription = label
                }
            }
            if (checked != null && Build.VERSION.SDK_INT >= 30) {
                val st = SettingsLabelPolicy.checkState(checked, radio)
                cb.stateDescription = st
                if (target !== cb) target.stateDescription = st
            }
            try {
                cb.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                target.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                target.isFocusable = true
                if (Build.VERSION.SDK_INT >= 28) {
                    target.isScreenReaderFocusable = true
                    cb.isScreenReaderFocusable = true
                }
            } catch (_: Throwable) {
            }
            attachCheckDelegate(target, cb, label, radio)
            if (target !== cb) attachCheckDelegate(cb, cb, label, radio)
        } catch (t: Throwable) {
            L.hookError("NativeSettingsA11y.attachCheckBox", t)
        }
    }

    private fun attachCheckDelegate(stop: View, cb: View, label: String?, radio: Boolean) {
        // 每次刷新都重挂：官方 Binding restore 会清 delegate，attached 守卫会挡住重挂（ours.3 真机漏标签嫌疑）
        attached.add(stop)
        stop.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                try {
                    // 状态每次现读，和图片保持一致
                    val checked = checkState(cb) ?: return
                    val live = checkLabel(cb, checkTarget(cb)) ?: label
                    if (!live.isNullOrEmpty()) info.contentDescription = live
                    info.className = if (radio) "android.widget.RadioButton" else "android.widget.CheckBox"
                    info.isCheckable = true
                    info.isChecked = checked
                    if (Build.VERSION.SDK_INT >= 30) {
                        info.stateDescription =
                            SettingsLabelPolicy.checkState(checked, radio)
                    }
                } catch (t: Throwable) {
                    L.hookError("NativeSettingsA11y.checkNode", t)
                }
            }
        }
    }

    /** 读屏焦点停在哪：图片选择卡就是整张卡，其他是复选框的父容器（整行） */
    private fun checkTarget(cb: View): View {
        var p = cb.parent as? View
        var depth = 0
        while (p != null && depth < 6) {
            if (entryName(p) == CARD_ID_NAME) return p
            p = p.parent as? View
            depth++
        }
        return (cb.parent as? View) ?: cb
    }

    private fun checkLabel(cb: View, target: View): String? {
        var option: String? = null
        for (name in listOf("check_box_text", "item_text")) {
            val t = (findById(target, name) as? TextView)?.text?.toString()?.trim()
            if (!t.isNullOrEmpty()) { option = t; break }
        }
        if (option == null) option = firstText(target, cb)
        return SettingsLabelPolicy.groupLabel(sectionTitleOf(cb), option)
    }

    /** 单选列表的组标题：列表在父容器里的前一个兄弟（ImeImageTextComponent 分组头）文字。 */
    private fun sectionTitleOf(cb: View): String? {
        var list: View? = cb
        var depth = 0
        while (list != null && depth < 6 && checkboxListCls?.isInstance(list) != true) {
            list = list.parent as? View; depth++
        }
        val l = list?.takeIf { checkboxListCls?.isInstance(it) == true } ?: return null
        val parent = l.parent as? ViewGroup ?: return null
        for (i in parent.indexOfChild(l) - 1 downTo 0) {
            val sib = parent.getChildAt(i)
            if (checkboxListCls?.isInstance(sib) == true) break
            firstText(sib, null)?.let { return it }
        }
        return null
    }

    /** 单选列表逐行同步直写标签（setItems 后立刻，不等 post）：行+复选图都写组名，选项，状态。 */
    private fun labelCheckList(list: View) {
        if (list !is ViewGroup) return
        for (i in 0 until list.childCount) {
            val row = list.getChildAt(i)
            val cb = findToggle(row) ?: continue
            attachCheckBox(cb)
            // 行本身也直写（焦点可能停行根，不停复选图）
            val label = checkLabel(cb, row)
            if (!label.isNullOrEmpty()) row.contentDescription = label
            val checked = checkState(cb)
            if (checked != null && Build.VERSION.SDK_INT >= 30) {
                row.stateDescription = SettingsLabelPolicy.checkState(checked, radio = true)
            }
            try {
                row.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                row.isFocusable = true
            } catch (_: Throwable) {}
        }
    }

    /** 列表里、选择卡里的是单选；同一页有两个以上的也是单选组；只有一个才是真复选 */
    private fun isRadioGroup(cb: View): Boolean {
        var p = cb.parent as? View
        var depth = 0
        while (p != null && depth < 8) {
            if (checkboxListCls?.isInstance(p) == true) return true
            if (entryName(p) == CARD_ID_NAME) return true
            p = p.parent as? View
            depth++
        }
        val root = cb.rootView ?: return false
        return countCheckBoxes(root) >= 2
    }

    private fun countCheckBoxes(root: View, limit: Int = 2): Int {
        var n = if (checkboxCls?.isInstance(root) == true) 1 else 0
        if (root is ViewGroup) for (i in 0 until root.childCount) {
            if (n >= limit) break
            n += countCheckBoxes(root.getChildAt(i), limit - n)
        }
        return n
    }

    /** ImeCheckBox 的选中状态存在布尔字段 a 里；字段名变了就找它唯一的布尔字段 */
    private val stateFields = HashMap<Class<*>, java.lang.reflect.Field?>()
    private val warnedStates = HashSet<Class<*>>()

    @Synchronized
    private fun checkState(cb: View): Boolean? {
        val cls = cb.javaClass
        return try {
            if (!stateFields.containsKey(cls)) {
                stateFields[cls] = null
                val named = XposedHelpers.findFieldIfExists(cls, "a")
                    ?.takeIf { it.type == Boolean::class.javaPrimitiveType }
                val field = named
                    ?: cls.declaredFields.singleOrNull {
                        it.type == Boolean::class.javaPrimitiveType && !java.lang.reflect.Modifier.isStatic(it.modifiers)
                    }
                field?.isAccessible = true
                stateFields[cls] = field
                if (named == null) L.w("复选框状态字段降级 ${cls.name}：${field?.name ?: "未知"}")
            }
            stateFields[cls]?.getBoolean(cb)
        } catch (t: Throwable) {
            if (warnedStates.add(cls)) L.hookError("NativeSettingsA11y.checkState ${cls.name}", t)
            null
        }
    }

    private fun entryName(v: View): String? = try {
        if (v.id != View.NO_ID) v.resources.getResourceEntryName(v.id) else null
    } catch (_: Throwable) {
        null
    }

    // ---------------- 百分比滑块 ----------------

    private fun installSliders() {
        val cls = sliderCls ?: run {
            L.w("豆包设置页无障碍：找不到 ImeStepSlider，滑块跳过")
            return
        }
        Hooker.method(View::class.java, "onInitializeAccessibilityNodeInfo",
            arrayOf(AccessibilityNodeInfo::class.java),
            SafeHook("NativeSettingsA11y.sliderNode", after = { p ->
                val v = p.thisObject as? View ?: return@SafeHook
                if (!cls.isInstance(v) || !isProgressSlider(v) || !on(v.context)) return@SafeHook
                describeProgress(v, p.args[0] as AccessibilityNodeInfo)
            }))
        Hooker.method(View::class.java, "performAccessibilityAction",
            arrayOf(Int::class.javaPrimitiveType!!, Bundle::class.java),
            SafeHook("NativeSettingsA11y.sliderAction", before = { p ->
                val v = p.thisObject as? View ?: return@SafeHook
                if (!cls.isInstance(v) || !isProgressSlider(v) || !on(v.context)) return@SafeHook
                if (actProgress(v, p.args[0] as Int, p.args[1] as? Bundle)) p.result = true
            }))
    }

    /** 百分比样式：样式字段 v 为 1，并且没有档位列表（有档位列表的归 StepSlider） */
    private fun isProgressSlider(v: View): Boolean = try {
        if (XposedHelpers.getIntField(v, "v") != 1) false
        else (try { XposedHelpers.getObjectField(v, "l") as? List<*> } catch (_: Throwable) { null }).isNullOrEmpty()
    } catch (_: Throwable) {
        false
    }

    private fun progressOf(v: View): Int = try {
        (XposedHelpers.callMethod(v, "getProgress") as? Int) ?: 0
    } catch (_: Throwable) {
        0
    }

    private fun sliderTitle(v: View): String? {
        settingsRowOf(v)?.let { row -> rowTitle(row, v)?.let { return it } }
        var p = v.parent as? ViewGroup
        var depth = 0
        while (p != null && depth < 3) {
            firstText(p, v)?.let { return it }
            p = p.parent as? ViewGroup
            depth++
        }
        return null
    }

    private fun describeProgress(v: View, info: AccessibilityNodeInfo) {
        val progress = progressOf(v).coerceIn(0, 100)
        info.className = "android.widget.SeekBar"
        info.contentDescription = sliderTitle(v) ?: "滑块"
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(
            AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT, 0f, 100f, progress.toFloat()
        )
        if (Build.VERSION.SDK_INT >= 30) info.stateDescription = "$progress%"
        info.isFocusable = true
        info.isScrollable = true
        if (progress < 100) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        if (progress > 0) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
    }

    private fun actProgress(v: View, action: Int, args: Bundle?): Boolean {
        val cur = progressOf(v).coerceIn(0, 100)
        val target = when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> cur + 10
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> cur - 10
            android.R.id.accessibilityActionSetProgress ->
                args?.getFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, cur.toFloat())?.toInt() ?: cur
            else -> return false
        }.coerceIn(0, 100)
        if (target != cur) {
            try {
                XposedHelpers.callMethod(v, "setProgress", target, false)
                // 滑块自己的“值变了”通知，和手指拖完松开走同一条路，豆包才会保存；
                // 1.5.13 改名 h(Z)，旧版 g(Z)，按形状定位（见 OfficialA11ySuppressorPolicy）
                val methods = declaredMethodShapes(v.javaClass)
                val chosen = OfficialA11ySuppressorPolicy.chooseStepNotifyMethod(methods.map { it.second })
                    ?: throw NoSuchMethodException("ImeStepSlider 进度通知方法形状未命中")
                methods.first { it.second == chosen }.first
                    .apply { isAccessible = true }
                    .invoke(v, true)
            } catch (t: Throwable) {
                L.hookError("NativeSettingsA11y.sliderSet", t)
                return false
            }
        }
        try {
            v.announceForAccessibility("$target%")
        } catch (_: Throwable) {
        }
        return true
    }

    // ---------------- 智能联想三选一入口（fork 通法四恢复） ----------------
    // 「智能联想」页每档一行：行根可点击、ImeCheckBox 只管勾选图、TextView
    // 文本运行时写入（语音／超级联想／语音 + 超级联想）。读屏只读到无名
    // 「样式一」。钩 fragment 写文本/刷勾选的 e0/g0 后置（1.5.13 ASC 核过
    // 两法仍在、首参 binding），行内文本过 AssoEntryPolicy 白名单才给行根
    // 挂 Delegate；标签与勾选态节点生成时现读，不合白名单静默不绑。

    private fun installAssoEntries(cl: ClassLoader) {
        val frag = Hooker.findClassQuiet(ASSO_FRAGMENT, cl) ?: run {
            L.w("豆包设置页无障碍：找不到智能联想页，联想入口补名跳过")
            return
        }
        val hook = SafeHook("NativeSettingsA11y.assoEntry", after = { p ->
            val binding = p.args.getOrNull(0) ?: return@SafeHook
            attachAssoRow(binding)
        })
        Hooker.byName(frag, "e0", hook)
        Hooker.byName(frag, "g0", hook)
    }

    private fun attachAssoRow(binding: Any) {
        try {
            val root = XposedHelpers.callMethod(binding, "getRoot") as? View ?: return
            if (!on(root.context)) return
            if (root in attached) return
            val labelView = findByEntryName(root, "check_box_text") as? TextView ?: return
            val label = AssoEntryPolicy.labelFor(labelView.text?.toString()) ?: return
            val cb = findByEntryName(root, "check_box") ?: return
            if (!attached.add(root)) return
            root.contentDescription = label
            root.accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(
                    host: View, info: AccessibilityNodeInfo
                ) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    try {
                        val live = AssoEntryPolicy.labelFor(labelView.text?.toString())
                        info.contentDescription = live ?: label
                        val checked = checkState(cb) ?: false
                        info.className = "android.widget.RadioButton"
                        info.isCheckable = true
                        info.isChecked = checked
                        if (Build.VERSION.SDK_INT >= 30) {
                            info.stateDescription = AssoEntryPolicy.stateText(checked)
                        }
                    } catch (t: Throwable) {
                        L.hookError("NativeSettingsA11y.assoNode", t)
                    }
                }
            }
            L.i("联想栏入口已补名：$label")
        } catch (t: Throwable) {
            L.hookError("NativeSettingsA11y.attachAssoRow", t)
        }
    }

    private fun findByEntryName(root: View, name: String): View? {
        if (entryName(root) == name) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findByEntryName(root.getChildAt(i), name)?.let { return it }
            }
        }
        return null
    }

    // ---------------- 全设置页扫漏（ours.3） ----------------
    // 语音页以下单选列表、以及其他设置页不在已知行类里的开关/可点行，
    // 靠逐个钩子漏了。进页后整树扫一遍：开关、复选、可点无名行补标签。
    // 只在 :Setting 进程、模块总开关开时跑；不改点击与保存。

    /** 单选列表建行/改选后逐行补名（官方在场时也装，只碰复选行）。 */
    private fun installCheckListLabeling(cl: ClassLoader) {
        checkboxListCls?.let { cls ->
            val listHook = SafeHook("NativeSettingsA11y.checkList", after = { p ->
                val v = p.thisObject as? View ?: return@SafeHook
                if (on(v.context)) { labelCheckList(v); v.post { labelCheckList(v) } }
            })
            Hooker.byName(cls, "setItems", listHook)
            Hooker.byName(cls, "a", listHook)
            Hooker.byName(cls, "setSelectedIndex", listHook)
            Hooker.byName(cls, "setRecommendation", listHook)
        }
    }

    private fun installGenericSweep(cl: ClassLoader) {
        val base = Hooker.findClassQuiet(BASE_FRAGMENT, cl) ?: run {
            L.w("豆包设置页无障碍：找不到设置基类，全页扫漏跳过")
            return
        }
        val hook = SafeHook("NativeSettingsA11y.sweep", after = { p ->
            val root = (p.args.getOrNull(0) as? View)
                ?: (try {
                    XposedHelpers.callMethod(p.thisObject, "getView") as? View
                } catch (_: Throwable) {
                    null
                }) ?: return@SafeHook
            if (!on(root.context)) return@SafeHook
            sweepTree(root)
            root.post { if (on(root.context)) sweepTree(root) }
            root.postDelayed({ if (on(root.context)) sweepTree(root) }, 400)
            root.postDelayed({ if (on(root.context)) sweepTree(root) }, 1200)
        })
        Hooker.method(base, "onViewCreated", arrayOf(View::class.java, Bundle::class.java), hook)
        Hooker.method(base, "onResume", emptyArray(), hook)
        // 官方 Binding update/restore 可能清掉我方 delegate/important，之后重补宿主子树
        Hooker.findClassQuiet(
            "com.bytedance.common_biz.ui.accessibility.ImeAccessibility\$Binding", cl
        )?.let { binding ->
            val update = binding.declaredMethods.singleOrNull {
                it.parameterTypes.isEmpty() && it.returnType == Void.TYPE &&
                    !java.lang.reflect.Modifier.isStatic(it.modifiers)
            }
            if (update != null) {
                Hooker.hookMember(update, SafeHook("NativeSettingsA11y.bindingRelabel", after = { p ->
                    val host = try {
                        XposedHelpers.getObjectField(p.thisObject, "a") as? View
                    } catch (_: Throwable) { null } ?: return@SafeHook
                    if (on(host.context)) host.post { sweepTree(host) }
                }))
            }
        }
        // 单选列表动态建行：建完/改选后补扫该列表
        checkboxListCls?.let { cls ->
            val listHook = SafeHook("NativeSettingsA11y.checkList", after = { p ->
                val v = p.thisObject as? View ?: return@SafeHook
                if (on(v.context)) { labelCheckList(v); v.post { labelCheckList(v) } }
            })
            Hooker.byName(cls, "setItems", listHook)
            Hooker.byName(cls, "a", listHook)
            Hooker.byName(cls, "setSelectedIndex", listHook)
            Hooker.byName(cls, "setRecommendation", listHook)
        }
    }

    private fun sweepTree(root: View) {
        try {
            sweepView(root)
            L.i("设置页标签扫漏完成 root=${root.javaClass.simpleName}")
        } catch (t: Throwable) {
            L.hookError("NativeSettingsA11y.sweepTree", t)
        }
    }

    private fun sweepView(v: View) {
        when {
            v is CompoundButton -> {
                attachSwitchDelegate(v)
                refreshSwitchFields(v)
            }
            checkboxCls?.isInstance(v) == true -> attachCheckBox(v)
            else -> labelClickableRow(v)
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) sweepView(v.getChildAt(i))
        }
    }

    private fun labelClickableRow(v: View) {
        val ownText = (v as? TextView)?.text?.toString()
        val descendant = if (v is ViewGroup) firstText(v, null) else null
        // 已补过名的行也要刷新（delegate 可能被官方 restore 清掉）；CD 与行内文字不同才不盖
        val cd = v.contentDescription?.toString()
        if (!v.isClickable || !ownText.isNullOrBlank() || descendant.isNullOrBlank()) return
        if (!cd.isNullOrBlank() && cd != descendant.trim() &&
            !cd.startsWith(descendant.trim())) return
        val toggle = findToggle(v)
        val clickableKids = countClickableDescendants(v)
        if (!SettingsLabelPolicy.isLeafRow(clickableKids, toggle != null)) return
        val label = descendant?.trim() ?: return
        v.contentDescription = label
        try {
            v.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            v.isFocusable = true
        } catch (_: Throwable) {
        }
        if (toggle != null) {
            attached.add(v)
            v.accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(
                    host: View, info: AccessibilityNodeInfo
                ) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    try {
                        info.contentDescription = firstText(host, null) ?: label
                        val checked = toggleChecked(toggle) ?: return
                        info.isCheckable = true
                        info.isChecked = checked
                        if (Build.VERSION.SDK_INT >= 30) {
                            info.stateDescription = if (toggle is CompoundButton) {
                                SettingsLabelPolicy.switchState(checked)
                            } else {
                                SettingsLabelPolicy.checkState(checked, radio = true)
                            }
                        }
                    } catch (t: Throwable) {
                        L.hookError("NativeSettingsA11y.rowNode", t)
                    }
                }
            }
        }
    }

    private fun findToggle(root: View): View? {
        if (root is CompoundButton || checkboxCls?.isInstance(root) == true) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) findToggle(root.getChildAt(i))?.let { return it }
        }
        return null
    }

    private fun toggleChecked(toggle: View): Boolean? =
        if (toggle is CompoundButton) toggle.isChecked else checkState(toggle)

    private fun countClickableDescendants(root: View): Int {
        var n = 0
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val c = root.getChildAt(i)
                if (c.isClickable) n++
                n += countClickableDescendants(c)
            }
        }
        return n
    }

    // ---------------- 解锁官方「暂不支持设置」行（ours.6） ----------------
    // 官方白名单外 13 行绑「××，暂不支持设置」且撤 ACTION_CLICK，
    // :Setting 不压官方 Binding 故原样露出。按 SettingsUnlockPolicy 判定
    // （标签后缀剥名覆盖无 id 版式行，已知 id 用行标题兜底）事后重绑
    // delegate：正名 + 恢复点击（perform 时调行本体 performClick，
    // 进子页走豆包原生点击路）。官方 Binding 在 attach/触摸探索变化时
    // 会重 apply 覆盖，防覆盖三路：Binding update 后重扫宿主子树、
    // 进页多时点重扫、节点生成/点击执行时末线拦截。

    /** 已解锁行 -> 正名；官方覆盖 delegate 后靠它认回重绑（弱引用随页面释放）。 */
    private val unlocked: MutableMap<View, String> =
        Collections.synchronizedMap(WeakHashMap())

    private val unlockLogged: MutableSet<String> =
        Collections.synchronizedSet(HashSet())

    private fun installUnsupportedUnlock(cl: ClassLoader) {
        // 进页重扫（与扫漏同款多时点，动态建行/官方迟绑都盖住）
        Hooker.findClassQuiet(BASE_FRAGMENT, cl)?.let { base ->
            val hook = SafeHook("NativeSettingsA11y.unlockSweep", after = { p ->
                val root = (p.args.getOrNull(0) as? View)
                    ?: (try {
                        XposedHelpers.callMethod(p.thisObject, "getView") as? View
                    } catch (_: Throwable) {
                        null
                    }) ?: return@SafeHook
                if (!on(root.context)) return@SafeHook
                sweepUnlock(root)
                root.post { if (on(root.context)) sweepUnlock(root) }
                root.postDelayed({ if (on(root.context)) sweepUnlock(root) }, 400)
                root.postDelayed({ if (on(root.context)) sweepUnlock(root) }, 1200)
            })
            Hooker.method(base, "onViewCreated", arrayOf(View::class.java, Bundle::class.java), hook)
            Hooker.method(base, "onResume", emptyArray(), hook)
        }
        // 官方 Binding update 后重扫宿主子树（restore/重 apply 抹掉的补回来）
        Hooker.findClassQuiet(
            "com.bytedance.common_biz.ui.accessibility.ImeAccessibility\$Binding", cl
        )?.let { binding ->
            val update = binding.declaredMethods.singleOrNull {
                OfficialA11ySuppressorPolicy.isBindingUpdateMethod(
                    it.parameterTypes.size, it.returnType == Void.TYPE,
                    java.lang.reflect.Modifier.isStatic(it.modifiers),
                )
            }
            if (update != null) {
                Hooker.hookMember(update, SafeHook("NativeSettingsA11y.unlockRelabel", after = { p ->
                    val host = try {
                        XposedHelpers.getObjectField(p.thisObject, "a") as? View
                    } catch (_: Throwable) { null } ?: return@SafeHook
                    if (on(host.context)) host.post { sweepUnlock(host) }
                }))
            }
        }
        // 末线一：节点生成时若官方标签又冒出来，当场剥名+恢复点击动作，
        // 并排队重绑 delegate（本次节点已修正，下次走我方 delegate）。
        Hooker.method(View::class.java, "onInitializeAccessibilityNodeInfo",
            arrayOf(AccessibilityNodeInfo::class.java),
            SafeHook("NativeSettingsA11y.unlockNode", after = { p ->
                val v = p.thisObject as? View ?: return@SafeHook
                val info = p.args[0] as? AccessibilityNodeInfo ?: return@SafeHook
                val cd = info.contentDescription?.toString() ?: return@SafeHook
                if (!cd.contains("暂不支持设置") && !cd.contains("已停用")) return@SafeHook
                if (!on(v.context)) return@SafeHook
                val label = SettingsUnlockPolicy.unlockLabel(entryName(v), cd, null)
                    ?: return@SafeHook
                info.contentDescription = label
                info.isEnabled = true
                info.isClickable = true
                info.isFocusable = true
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
                unlocked[v] = label
                v.post { if (on(v.context)) applyUnlock(v, label) }
            }))
        // 末线二：官方 delegate 还在时双击执行被它吞掉，点击直达行本体。
        Hooker.method(View::class.java, "performAccessibilityAction",
            arrayOf(Int::class.javaPrimitiveType!!, Bundle::class.java),
            SafeHook("NativeSettingsA11y.unlockClick", before = { p ->
                if ((p.args[0] as? Int) != AccessibilityNodeInfo.ACTION_CLICK) return@SafeHook
                val v = p.thisObject as? View ?: return@SafeHook
                val known = unlocked.containsKey(v) ||
                    v.contentDescription?.toString()?.let { it.contains("暂不支持设置") || it.contains("已停用") } == true
                if (!known || !on(v.context)) return@SafeHook
                // 我方 delegate 在场时它自己会处理；这里只兜官方 delegate 覆盖的情形，
                // 两路都调 performClick 不会双触发（before 设 result 即短路原方法）。
                p.result = v.performClick()
            }))
    }

    private fun sweepUnlock(root: View) {
        try {
            sweepUnlockView(root)
        } catch (t: Throwable) {
            L.hookError("NativeSettingsA11y.sweepUnlock", t)
        }
    }

    private fun sweepUnlockView(v: View) {
        val id = entryName(v)
        val known = unlocked[v]
        val title = if (known == null && SettingsUnlockPolicy.isUnlockId(id)) {
            rowTitle(v, null) ?: firstText(v, null)
        } else null
        val label = known ?: SettingsUnlockPolicy.unlockLabel(
            id, v.contentDescription?.toString(), title,
        )
        if (label != null) applyUnlock(v, label)
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) sweepUnlockView(v.getChildAt(i))
        }
    }

    private fun applyUnlock(v: View, label: String) {
        unlocked[v] = label
        try {
            v.contentDescription = label
            v.isEnabled = true
            v.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            v.isFocusable = true
            if (Build.VERSION.SDK_INT >= 28) v.isScreenReaderFocusable = true
        } catch (_: Throwable) {
        }
        // 每次都重挂：官方重 apply 会换掉 delegate，守卫挡重挂正是 ours.3 教训。
        v.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                try {
                    info.contentDescription = unlocked[host] ?: label
                    info.isEnabled = true
                    info.isClickable = true
                    info.isFocusable = true
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
                    // 行内带开关的（如短信权限）状态一并报，不因换 delegate 丢状态
                    val toggle = findToggle(host)
                    val checked = toggle?.let { toggleChecked(it) }
                    if (toggle != null && checked != null) {
                        info.isCheckable = true
                        info.isChecked = checked
                        if (Build.VERSION.SDK_INT >= 30) {
                            info.stateDescription = if (toggle is CompoundButton) {
                                SettingsLabelPolicy.switchState(checked)
                            } else {
                                SettingsLabelPolicy.checkState(checked, radio = true)
                            }
                        }
                    }
                } catch (t: Throwable) {
                    L.hookError("NativeSettingsA11y.unlockNodeInfo", t)
                }
            }

            override fun performAccessibilityAction(
                host: View, action: Int, args: Bundle?,
            ): Boolean {
                if (action == AccessibilityNodeInfo.ACTION_CLICK) {
                    return host.performClick()
                }
                return super.performAccessibilityAction(host, action, args)
            }
        }
        if (unlockLogged.add("${entryName(v) ?: "?"}:$label")) {
            L.i("设置页暂不支持行已解锁：$label（id=${entryName(v) ?: "无"}）")
        }
    }
}
