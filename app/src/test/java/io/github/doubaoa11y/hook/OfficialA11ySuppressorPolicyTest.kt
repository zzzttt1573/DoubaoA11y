package io.github.doubaoa11y.hook

import io.github.doubaoa11y.ConfigSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfficialA11ySuppressorPolicyTest {

    @Test
    fun supportedVersionsInclude1513ButNotFabricated1512() {
        assertTrue(ConfigSpec.isSupportedDoubao(100513012L, "1.5.13"))
        assertEquals("1.5.13", ConfigSpec.SUPPORTED_VERSIONS[100513012L])
        assertFalse(ConfigSpec.SUPPORTED_VERSIONS.values.contains("1.5.12"))
    }

    @Test
    fun processClassification() {
        val pkg = ConfigSpec.TARGET_PACKAGE
        assertEquals(OfficialA11ySuppressorPolicy.ProcessKind.MAIN, OfficialA11ySuppressorPolicy.classifyProcess(pkg, pkg))
        assertEquals(OfficialA11ySuppressorPolicy.ProcessKind.SETTING, OfficialA11ySuppressorPolicy.classifyProcess("$pkg:Setting", pkg))
        assertEquals(OfficialA11ySuppressorPolicy.ProcessKind.OTHER, OfficialA11ySuppressorPolicy.classifyProcess("$pkg:push", pkg))
        assertEquals(OfficialA11ySuppressorPolicy.ProcessKind.OTHER, OfficialA11ySuppressorPolicy.classifyProcess(null, pkg))
    }

    @Test
    fun planMainSuppressesEverythingSettingOnlyBinding() {
        val main = OfficialA11ySuppressorPolicy.plan(OfficialA11ySuppressorPolicy.ProcessKind.MAIN)
        assertTrue(main.keyboardHelper)
        assertTrue(main.hoverDispatch)
        assertTrue(main.binding)
        assertTrue(main.announceAndFocus)
        assertTrue(main.candidateSpeech)
        assertTrue(main.helperFallback)

        val setting = OfficialA11ySuppressorPolicy.plan(OfficialA11ySuppressorPolicy.ProcessKind.SETTING)
        assertFalse(setting.keyboardHelper)
        assertFalse(setting.hoverDispatch)
        assertFalse(setting.binding) // Setting 放行官方设置页标签
        assertFalse(setting.announceAndFocus)
        assertFalse(setting.candidateSpeech)
        assertFalse(setting.helperFallback)

        val other = OfficialA11ySuppressorPolicy.plan(OfficialA11ySuppressorPolicy.ProcessKind.OTHER)
        assertFalse(other.binding)
        assertFalse(other.keyboardHelper)
    }

    @Test
    fun suppressionFollowsModuleOnOnly() {
        assertTrue(OfficialA11ySuppressorPolicy.shouldSuppress(moduleOn = true))
        assertFalse(OfficialA11ySuppressorPolicy.shouldSuppress(moduleOn = false))
        // setIdName 第二参 / 候选播报开关：moduleOn 时强制 false，关时原样透传
        assertFalse(OfficialA11ySuppressorPolicy.forcedFlag(moduleOn = true, original = true))
        assertFalse(OfficialA11ySuppressorPolicy.forcedFlag(moduleOn = true, original = false))
        assertTrue(OfficialA11ySuppressorPolicy.forcedFlag(moduleOn = false, original = true))
        assertFalse(OfficialA11ySuppressorPolicy.forcedFlag(moduleOn = false, original = false))
    }

    @Test
    fun bindingUpdateShapeIsUniqueNoArgVoidInstanceMethod() {
        assertTrue(OfficialA11ySuppressorPolicy.isBindingUpdateMethod(paramCount = 0, returnsVoid = true, isStatic = false))
        assertFalse(OfficialA11ySuppressorPolicy.isBindingUpdateMethod(paramCount = 1, returnsVoid = true, isStatic = false))
        assertFalse(OfficialA11ySuppressorPolicy.isBindingUpdateMethod(paramCount = 0, returnsVoid = false, isStatic = false))
        assertFalse(OfficialA11ySuppressorPolicy.isBindingUpdateMethod(paramCount = 0, returnsVoid = true, isStatic = true))
        assertTrue(OfficialA11ySuppressorPolicy.isRestoreFieldType("kotlin.jvm.internal.m"))
        assertFalse(OfficialA11ySuppressorPolicy.isRestoreFieldType("android.view.View"))
    }

    @Test
    fun announceAndFocusShapeMatching() {
        val view = "android.view.View"
        val fn0 = "kotlin.jvm.functions.Function0"
        // 播报 (View, CharSequence)
        assertTrue(OfficialA11ySuppressorPolicy.isAnnounceOrFocusMethod(true, true, listOf(view, "java.lang.CharSequence")))
        // 入场焦点 (View, Function0, Function0)
        assertTrue(OfficialA11ySuppressorPolicy.isAnnounceOrFocusMethod(true, true, listOf(view, fn0, fn0)))
        // 简单绑定与请求焦点都是 (View)，一并压
        assertTrue(OfficialA11ySuppressorPolicy.isAnnounceOrFocusMethod(true, true, listOf(view)))
        // 主绑定入口 (View, Fn0, Fn0, Fn0, Z) 不压，靠 Binding 中央压制覆盖
        assertFalse(OfficialA11ySuppressorPolicy.isAnnounceOrFocusMethod(true, true, listOf(view, fn0, fn0, fn0, "boolean")))
        // 候选变体首参 ImageView、LinearLayout 变体都不命中
        assertFalse(OfficialA11ySuppressorPolicy.isAnnounceOrFocusMethod(true, true, listOf("android.widget.ImageView", "boolean", "java.lang.Object")))
        assertFalse(OfficialA11ySuppressorPolicy.isAnnounceOrFocusMethod(true, true, listOf("android.widget.LinearLayout", fn0)))
        // 查询方法 f(View)Z 返回非 void，不动
        assertFalse(OfficialA11ySuppressorPolicy.isAnnounceOrFocusMethod(true, false, listOf(view)))
        // 非静态不命中
        assertFalse(OfficialA11ySuppressorPolicy.isAnnounceOrFocusMethod(false, true, listOf(view)))
        // 三参但不是 Function0 形状不命中
        assertFalse(OfficialA11ySuppressorPolicy.isAnnounceOrFocusMethod(true, true, listOf(view, "java.lang.String", "int")))
    }

    @Test
    fun hoverOverrideShapeMatching() {
        assertTrue(OfficialA11ySuppressorPolicy.isHoverOverride("dispatchHoverEvent", listOf("android.view.MotionEvent")))
        assertFalse(OfficialA11ySuppressorPolicy.isHoverOverride("dispatchTouchEvent", listOf("android.view.MotionEvent")))
        assertFalse(OfficialA11ySuppressorPolicy.isHoverOverride("dispatchHoverEvent", emptyList()))
    }

    @Test
    fun keyboardHoverDecision() {
        val d = OfficialA11ySuppressorPolicy::decideKeyboardHover
        // 读屏未激活：不接管，官方/原路照走（与上游原 ViewGroup 分支同条件）
        assertEquals(OfficialA11ySuppressorPolicy.KeyboardHover.PASS_THROUGH, d(false, false, null))
        assertEquals(OfficialA11ySuppressorPolicy.KeyboardHover.PASS_THROUGH, d(false, true, true))
        // 工具栏编辑中：吞掉
        assertEquals(OfficialA11ySuppressorPolicy.KeyboardHover.CONSUME, d(true, true, null))
        // 虚拟按键已处理/未处理
        assertEquals(OfficialA11ySuppressorPolicy.KeyboardHover.HANDLED_TRUE, d(true, false, true))
        assertEquals(OfficialA11ySuppressorPolicy.KeyboardHover.HANDLED_FALSE, d(true, false, false))
        // 虚拟按键不接管：回退 ViewGroup 标准子分发
        assertEquals(OfficialA11ySuppressorPolicy.KeyboardHover.FALLBACK_VIEW_GROUP, d(true, false, null))
    }

    private fun shape(name: String, vararg params: String, returnsVoid: Boolean = true, isStatic: Boolean = false) =
        OfficialA11ySuppressorPolicy.MethodShape(name, params.toList(), returnsVoid, isStatic)

    @Test
    fun stepSliderSelectPrefersNewShapeThenOldName() {
        // 1.5.13：g(I,Z,Z) 在，f 已变成 f()Z
        val v1513 = listOf(
            shape("f", returnsVoid = false),
            shape("g", "int", "boolean", "boolean"),
            shape("h", "boolean"),
        )
        assertEquals("g", OfficialA11ySuppressorPolicy.chooseStepSelectMethod(v1513)?.name)
        assertEquals("h", OfficialA11ySuppressorPolicy.chooseStepNotifyMethod(v1513)?.name)
        // 1.5.9 及以前：f(I) 选档、g(Z) 通知
        val v159 = listOf(shape("f", "int"), shape("g", "boolean"))
        assertEquals("f", OfficialA11ySuppressorPolicy.chooseStepSelectMethod(v159)?.name)
        assertEquals("g", OfficialA11ySuppressorPolicy.chooseStepNotifyMethod(v159)?.name)
        // 混淆名再轮换：形状唯一时按形状认，不写死字母
        val rotated = listOf(shape("q", "int", "boolean", "boolean"), shape("w", "boolean"))
        assertEquals("q", OfficialA11ySuppressorPolicy.chooseStepSelectMethod(rotated)?.name)
        assertEquals("w", OfficialA11ySuppressorPolicy.chooseStepNotifyMethod(rotated)?.name)
        // 形状不唯一且无已知名字：不猜
        val ambiguous = listOf(
            shape("q", "int", "boolean", "boolean"),
            shape("w", "int", "boolean", "boolean"),
        )
        assertNull(OfficialA11ySuppressorPolicy.chooseStepSelectMethod(ambiguous))
        assertNull(OfficialA11ySuppressorPolicy.chooseStepSelectMethod(emptyList()))
        assertNull(OfficialA11ySuppressorPolicy.chooseStepNotifyMethod(emptyList()))
    }

    @Test
    fun smartOrganizeConsumerOrderPutsX3First() {
        val candidates = OfficialA11ySuppressorPolicy.SMART_ORGANIZE_CONSUMERS
        assertEquals("com.bytedance.android.input.smart_organize.x3", candidates.first())
        assertTrue(candidates.contains("com.bytedance.android.input.smart_organize.y3"))
        assertTrue(candidates.contains("com.bytedance.android.input.smart_organize.l3"))
        // 第一个真正带单参消费者方法的候选胜出
        val reason = "com.bytedance.android.input.smart_organize.SmartOrganizeFallbackReason"
        val withMethod = mapOf(
            candidates[0] to listOf(shape("d", reason, returnsVoid = false, isStatic = true)),
            candidates[1] to emptyList(),
        )
        assertEquals(candidates[0], OfficialA11ySuppressorPolicy.chooseSmartOrganizeConsumer(withMethod, reason))
        val onlyOld = mapOf(
            candidates[0] to emptyList(),
            candidates[1] to listOf(shape("a", reason)),
        )
        assertEquals(candidates[1], OfficialA11ySuppressorPolicy.chooseSmartOrganizeConsumer(onlyOld, reason))
        assertNull(OfficialA11ySuppressorPolicy.chooseSmartOrganizeConsumer(emptyMap(), reason))
    }

    @Test
    fun boardTypeLambdaPrefers1513NumberThenPrefixFallback() {
        val names1513 = setOf("lambda\$onKeyboardBoardTypeChanged\$180", "lambda\$other\$1")
        assertEquals(
            "lambda\$onKeyboardBoardTypeChanged\$180",
            OfficialA11ySuppressorPolicy.chooseBoardTypeLambda(names1513),
        )
        val namesOld = setOf("lambda\$onKeyboardBoardTypeChanged\$49")
        assertEquals(
            "lambda\$onKeyboardBoardTypeChanged\$49",
            OfficialA11ySuppressorPolicy.chooseBoardTypeLambda(namesOld),
        )
        val namesUnknown = setOf("lambda\$onKeyboardBoardTypeChanged\$999")
        assertEquals(
            "lambda\$onKeyboardBoardTypeChanged\$999",
            OfficialA11ySuppressorPolicy.chooseBoardTypeLambda(namesUnknown),
        )
        assertNull(OfficialA11ySuppressorPolicy.chooseBoardTypeLambda(setOf("onKeyboardBoardTypeChanged")))
    }

    @Test
    fun hoverHostsCoverNineOfficialOverridesMinusKeyboardView() {
        val hosts = OfficialA11ySuppressorPolicy.HOVER_HOSTS
        assertEquals(8, hosts.size)
        assertTrue(hosts.contains("com.bytedance.android.input.keyboard.areacontrol.InputViewRoot"))
        assertFalse(hosts.any { it.endsWith(".KeyboardView") })
        assertEquals(hosts.size, hosts.toSet().size)
    }

    @Test
    fun touchHostsCoverFourOfficialTouchOverrides() {
        val hosts = OfficialA11ySuppressorPolicy.TOUCH_HOSTS
        assertEquals(4, hosts.size)
        assertTrue(hosts.contains("com.bytedance.android.input.keyboard.areacontrol.InputViewRoot"))
        assertTrue(hosts.contains("com.bytedance.common_biz.tool_bar.view.views.CandidateIdleView"))
        assertEquals(hosts.size, hosts.toSet().size)
        assertTrue(OfficialA11ySuppressorPolicy.isTouchOverride("dispatchTouchEvent", listOf("android.view.MotionEvent")))
        assertFalse(OfficialA11ySuppressorPolicy.isTouchOverride("dispatchHoverEvent", listOf("android.view.MotionEvent")))
    }

    @Test
    fun touchRouterBypassOnlyForModuleSyntheticClicks() {
        // 官方触摸路由在触摸探索开时吞合成点击；只放行模块自己注入的点击，
        // 真手指触摸一律走官方路由不动
        assertTrue(OfficialA11ySuppressorPolicy.shouldBypassTouchRouter(moduleOn = true, injecting = true))
        assertFalse(OfficialA11ySuppressorPolicy.shouldBypassTouchRouter(moduleOn = true, injecting = false))
        assertFalse(OfficialA11ySuppressorPolicy.shouldBypassTouchRouter(moduleOn = false, injecting = true))
        assertFalse(OfficialA11ySuppressorPolicy.shouldBypassTouchRouter(moduleOn = false, injecting = false))
        assertTrue(OfficialA11ySuppressorPolicy.plan(OfficialA11ySuppressorPolicy.ProcessKind.MAIN).touchRouterBypass)
        assertFalse(OfficialA11ySuppressorPolicy.plan(OfficialA11ySuppressorPolicy.ProcessKind.SETTING).touchRouterBypass)
    }
}
