package io.github.doubaoa11y.hook

/**
 * 豆包 1.5.13 官方自带无障碍层压制的纯逻辑判定（无 Android 依赖，可单测）。
 *
 * 背景见 work/composite-1513-mapping.md §4/§5：1.5.13 新增整层官方无障碍
 * （KeyboardView 虚拟节点 helper、InputViewRoot 悬停路由、ImeAccessibility.Binding
 * 通用绑定、候选 native 播报），与模块自己的无障碍层冲突。压制条件只看
 * moduleOn、不看读屏是否激活：helper/Binding 在视图创建/attach 时一次性决定，
 * 若按读屏状态判断，读屏关着时建好的键盘会带官方层，之后开读屏即冲突。
 * 代价：关掉 moduleOn 后官方层要等输入法进程重建才恢复。
 *
 * 混淆成员一律按形状定位（参数/返回/静态性），不写死单字母名，
 * 抗下一轮混淆轮换；形状不唯一时不猜，返回 null 走降级。
 */
object OfficialA11ySuppressorPolicy {

    enum class ProcessKind { MAIN, SETTING, OTHER }

    fun classifyProcess(processName: String?, targetPackage: String): ProcessKind = when (processName) {
        targetPackage -> ProcessKind.MAIN
        "$targetPackage:Setting" -> ProcessKind.SETTING
        else -> ProcessKind.OTHER
    }

    /** 每个进程要装的压制组。Setting 进程不压：1.5.13 官方设置页标签（v4 整树绑定）
     *  是开关行唯一现成标签源，ours.1-4 压掉 Binding 后我方补名未在真机生效，
     *  语音页开关整排无名。键盘冲突只在主进程，Setting 放行官方、我方只补复选缺口。 */
    data class Plan(
        val keyboardHelper: Boolean,
        val hoverDispatch: Boolean,
        val binding: Boolean,
        val announceAndFocus: Boolean,
        val candidateSpeech: Boolean,
        val helperFallback: Boolean,
        val touchRouterBypass: Boolean,
    )

    fun plan(kind: ProcessKind): Plan = when (kind) {
        ProcessKind.MAIN -> Plan(
            keyboardHelper = true,
            hoverDispatch = true,
            binding = true,
            announceAndFocus = true,
            candidateSpeech = true,
            helperFallback = true,
            touchRouterBypass = true,
        )
        ProcessKind.SETTING -> Plan(
            keyboardHelper = false,
            hoverDispatch = false,
            binding = false,
            announceAndFocus = false,
            candidateSpeech = false,
            helperFallback = false,
            touchRouterBypass = false,
        )
        ProcessKind.OTHER -> Plan(
            keyboardHelper = false,
            hoverDispatch = false,
            binding = false,
            announceAndFocus = false,
            candidateSpeech = false,
            helperFallback = false,
            touchRouterBypass = false,
        )
    }

    fun shouldSuppress(moduleOn: Boolean): Boolean = moduleOn

    /** setIdName 第二参、setCandidateSpeechEnabled 参数：moduleOn 时强制 false，关时原样透传。 */
    fun forcedFlag(moduleOn: Boolean, original: Boolean): Boolean =
        if (moduleOn) false else original

    /**
     * Binding 的 update/apply 中央点形状：无参 void 实例方法。
     * 1.5.13 已证唯一（attach/detach 带 View 参）。
     */
    fun isBindingUpdateMethod(paramCount: Int, returnsVoid: Boolean, isStatic: Boolean): Boolean =
        paramCount == 0 && returnsVoid && !isStatic

    /** Binding 里保存旧状态的 restore lambda 字段类型（1.5.13 已证唯一）。 */
    fun isRestoreFieldType(typeName: String): Boolean = typeName == "kotlin.jvm.internal.m"

    /**
     * ImeAccessibility 播报/焦点入口形状（静态 void，首参 View）：
     * 播报 (View, CharSequence)、入场焦点 (View, Function0, Function0)，
     * 以及 (View) 的简单绑定与请求焦点（两者都压，不必区分）。
     * 主绑定入口 (View, Fn0, Fn0, Fn0, Z) 不在此列，靠 Binding 中央压制覆盖；
     * 查询方法 (View)Z 返回非 void，不动。
     */
    fun isAnnounceOrFocusMethod(isStatic: Boolean, returnsVoid: Boolean, paramTypeNames: List<String>): Boolean {
        if (!isStatic || !returnsVoid) return false
        if (paramTypeNames.firstOrNull() != "android.view.View") return false
        return when (paramTypeNames.size) {
            1 -> true
            2 -> paramTypeNames[1] == "java.lang.CharSequence"
            3 -> paramTypeNames[1] == "kotlin.jvm.functions.Function0" &&
                paramTypeNames[2] == "kotlin.jvm.functions.Function0"
            else -> false
        }
    }

    /** 宿主 View 是否自己重写了 dispatchHoverEvent（只 hook 真重写的，不给没重写的凭空加一层）。 */
    fun isHoverOverride(methodName: String, paramTypeNames: List<String>): Boolean =
        methodName == "dispatchHoverEvent" && paramTypeNames == listOf("android.view.MotionEvent")

    /**
     * 重写了 dispatchHoverEvent 的宿主 View（KeyboardView 单独处理，不在此表）。
     * 1.5.13 共 9 个重写类，减去 KeyboardView 为这 8 个；类名均未混淆。
     */
    val HOVER_HOSTS = listOf(
        "com.bytedance.android.input.keyboard.areacontrol.InputViewRoot",
        "com.bytedance.common_biz.tool_bar.view.views.CandidateListView",
        "com.bytedance.common_biz.tool_bar.view.views.CandidateIdleView",
        "com.bytedance.common_biz.tool_bar.view.views.CandidateDrawRecyclerView",
        "com.bytedance.common_biz.more_candidate.MoreCandidateView",
        "com.bytedance.common_biz.more_candidate.Pinyin9SplitCandidateView",
        "com.bytedance.common_biz.tool_box.ToolboxKeyboardView",
        "com.bytedance.android.input.keyboard.WizardSelectChineseBoard",
    )

    /** 宿主 View 是否自己重写了 dispatchTouchEvent。 */
    fun isTouchOverride(methodName: String, paramTypeNames: List<String>): Boolean =
        methodName == "dispatchTouchEvent" && paramTypeNames == listOf("android.view.MotionEvent")

    /**
     * 1.5.13 重写 dispatchTouchEvent 且先过官方触摸路由的宿主（ASC 当版逐个核）：
     * 路由在触摸探索开时吞掉全部触摸、不分发子控件，模块 tapView 合成点击
     * （抬手点原生工具栏/候选）死在根视图这一层。只对模块自己注入的合成
     * 点击恢复 ViewGroup 标准子分发，真手指触摸走官方路由不动。
     */
    val TOUCH_HOSTS = listOf(
        "com.bytedance.android.input.keyboard.areacontrol.InputViewRoot",
        "com.bytedance.common_biz.tool_bar.view.views.CandidateListView",
        "com.bytedance.common_biz.tool_bar.view.views.CandidateIdleView",
        "com.bytedance.common_biz.tool_bar.view.views.CandidateDrawRecyclerView",
    )

    fun shouldBypassTouchRouter(moduleOn: Boolean, injecting: Boolean): Boolean =
        moduleOn && injecting

    enum class KeyboardHover { PASS_THROUGH, CONSUME, HANDLED_TRUE, HANDLED_FALSE, FALLBACK_VIEW_GROUP }

    /**
     * KeyboardView 悬停判定，复刻上游原 ViewGroup hook 里的 KeyboardView 分支：
     * 读屏未激活不接管；工具栏编辑中吞掉；虚拟按键处理了按其结果；
     * 虚拟按键不接管（null）时回退 ViewGroup 标准子分发。
     */
    fun decideKeyboardHover(active: Boolean, toolbarEditing: Boolean, virtualHandled: Boolean?): KeyboardHover = when {
        !active -> KeyboardHover.PASS_THROUGH
        toolbarEditing -> KeyboardHover.CONSUME
        virtualHandled == true -> KeyboardHover.HANDLED_TRUE
        virtualHandled == false -> KeyboardHover.HANDLED_FALSE
        else -> KeyboardHover.FALLBACK_VIEW_GROUP
    }

    /** 方法形状（供混淆成员定位）：参数类型用 JVM 类名，基本类型用 int/boolean 等关键字名。 */
    data class MethodShape(
        val name: String,
        val paramTypeNames: List<String>,
        val returnsVoid: Boolean,
        val isStatic: Boolean,
    )

    private fun pickByShape(
        methods: List<MethodShape>,
        paramTypeNames: List<String>,
        preferredNames: List<String>,
    ): MethodShape? {
        val byShape = methods.filter {
            !it.isStatic && it.returnsVoid && it.paramTypeNames == paramTypeNames
        }
        for (name in preferredNames) {
            byShape.firstOrNull { it.name == name }?.let { return it }
        }
        return byShape.singleOrNull()
    }

    /**
     * ImeStepSlider 选档方法：1.5.13 是 g(I,Z,Z)（第二参控动画、第三参传监听器，
     * 官方无障碍 lambda 调 g(step, false, true)），1.5.9 及以前是 f(I)。
     * 先按新形状、再按旧形状；已知名字优先，形状唯一时按形状认。
     */
    fun chooseStepSelectMethod(methods: List<MethodShape>): MethodShape? =
        pickByShape(methods, listOf("int", "boolean", "boolean"), listOf("g"))
            ?: pickByShape(methods, listOf("int"), listOf("f"))

    /** ImeStepSlider 进度通知方法：1.5.13 是 h(Z)，1.5.9 及以前是 g(Z)。 */
    fun chooseStepNotifyMethod(methods: List<MethodShape>): MethodShape? =
        pickByShape(methods, listOf("boolean"), listOf("h", "g"))

    /** 智能整理 fallback 消费者候选：1.5.13 是 x3，旧版 y3/l3 保留兜底。 */
    val SMART_ORGANIZE_CONSUMERS = listOf(
        "com.bytedance.android.input.smart_organize.x3",
        "com.bytedance.android.input.smart_organize.y3",
        "com.bytedance.android.input.smart_organize.l3",
    )

    /** 第一个真正带单参 SmartOrganizeFallbackReason 方法的候选类胜出。 */
    fun chooseSmartOrganizeConsumer(
        candidates: Map<String, List<MethodShape>>,
        reasonTypeName: String,
    ): String? = SMART_ORGANIZE_CONSUMERS.firstOrNull { name ->
        candidates[name]?.any { it.paramTypeNames == listOf(reasonTypeName) } == true
    }

    /**
     * 键盘类型切换 lambda：编号随版本变（1.5.4 $49、1.5.5 $51、1.5.13 $180），
     * 已知编号优先，其余按前缀兜底。
     */
    fun chooseBoardTypeLambda(declaredNames: Set<String>): String? =
        listOf(
            "lambda\$onKeyboardBoardTypeChanged\$180",
            "lambda\$onKeyboardBoardTypeChanged\$49",
            "lambda\$onKeyboardBoardTypeChanged\$51",
        ).firstOrNull { it in declaredNames }
            ?: declaredNames.firstOrNull { it.startsWith("lambda\$onKeyboardBoardTypeChanged\$") }
}
