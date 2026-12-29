package io.github.doubaoa11y.hook

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.LinearLayout
import android.widget.TextView
import io.github.doubaoa11y.ConfigSpec

/**
 * 键盘上方整行工具栏视图装配（复合版段3，自我方 fork SwitchToolbar
 * 移植小改：去全屏双宿主与 VirtualKeys 悬停机，单宿主 decor 子 View
 * 见 SwitchButton；触发留芯片触摸＋读屏焦点双击＋悬停转发，三路共用
 * triggerGuard 去重）。
 *
 * 垂直容器（行自上而下、末行含切换芯片在最右），每行横向右对齐；
 * 芯片黑底白字圆角文字芯片（48dp 高、11sp、8dp 横内边距、4dp 间距，
 * 向豆包原生工具栏看齐）。工具芯片点按直接调动作（不经过手势）：
 * 功能池 76 项全集分发见 performTool。
 *
 * 同步只在变化时重建：工具表变了才重建行（读屏焦点在芯片上时重建
 * 会丢焦点）；切换标签/显隐就地改。容器 tag 存当前工具串判重建。
 */
object SwitchToolbar {

    /** 切换芯片的 tag 标记（容器内就地找它改标签用；亦是工具栏芯片身份之一） */
    internal const val TAG_SWITCH = "switchChip"

    /** 工具芯片的 tag 标记（工具栏芯片身份；切换芯片另用 TAG_SWITCH，两者都认） */
    const val TAG_TOOLBAR_CHIP = "toolbarChip"

    /** tag 是否工具栏芯片（纯逻辑） */
    fun isToolbarChipTag(tag: Any?): Boolean = tag == TAG_TOOLBAR_CHIP || tag == TAG_SWITCH

    /** 该 View 是否工具栏芯片（tag 认身份） */
    fun isToolbarChip(v: View): Boolean = isToolbarChipTag(v.tag)

    /**
     * 行容器登记（单宿主）：SwitchButton 挂行时登记、摘行时清。
     * 容器对象在 syncRow 重建行时不变（只换行内子 View），登记一次即够。
     * @Volatile：登记在主线程，hit-test 在触摸/悬停回调读。
     */
    @Volatile var rowContainer: LinearLayout? = null

    /**
     * 工具栏触发去重守卫（触摸路/悬停路共用）：同一颗芯片 300ms 内
     * 只触发一次。同一抬手可能触摸与悬停两条流都走到，守卫挡第二拍。
     * 有意连点须隔 300ms 以上。
     */
    val triggerGuard = ToolbarTriggerGuard()

    /** 行内一颗芯片（实测几何＋View，触发用 view.performClick） */
    data class RowChip(
        val name: String,
        val rect: ToolbarSlidePolicy.ChipRect,
        val view: View,
    ) {
        fun toEnterChip(): ToolbarEnterChip =
            ToolbarEnterChip(name, rect.left, rect.top, rect.right, rect.bottom)
    }

    /**
     * 行内各芯片实测几何（屏幕坐标，调用时现量）：走登记的行容器，
     * 逐颗 getLocationOnScreen；未登记/未挂/布局未完成回空。
     */
    fun rowChips(): List<RowChip> {
        val container = rowContainer ?: return emptyList()
        if (container.visibility != View.VISIBLE || !container.isShown) return emptyList()
        return try {
            val out = ArrayList<RowChip>()
            for (i in 0 until container.childCount) {
                val row = container.getChildAt(i) as? LinearLayout ?: continue
                for (j in 0 until row.childCount) {
                    val chip = row.getChildAt(j) as? TextView ?: continue
                    if (chip.visibility != View.VISIBLE) continue
                    if (!isToolbarChip(chip)) continue
                    if (chip.width <= 0 || chip.height <= 0) continue
                    val name = chip.text?.toString()?.takeIf { it.isNotBlank() } ?: continue
                    val loc = IntArray(2)
                    chip.getLocationOnScreen(loc)
                    out.add(
                        RowChip(
                            name,
                            ToolbarSlidePolicy.ChipRect(
                                loc[0].toFloat(), loc[1].toFloat(),
                                (loc[0] + chip.width).toFloat(), (loc[1] + chip.height).toFloat()
                            ),
                            chip
                        )
                    )
                }
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** 芯片工厂：文字芯片，读屏可读名，摸到报、抬手触发 */
    fun createChipView(ctx: Context, onClick: () -> Unit): TextView {
        val v = TextView(ctx)
        val dm = ctx.resources.displayMetrics
        val padX = (SwitchButtonPolicy.BUTTON_PADDING_X_DP * dm.density + 0.5f).toInt()
        v.setPadding(padX, 0, padX, 0)
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, SwitchButtonPolicy.BUTTON_TEXT_SP)
        v.setTextColor(0xFFFFFFFF.toInt())
        val bg = GradientDrawable()
        bg.setColor(0xE6000000.toInt())
        bg.cornerRadius = 8f * dm.density
        v.background = bg
        v.gravity = Gravity.CENTER
        v.isClickable = true
        v.isFocusable = true
        // 关芯片自带音效：performClick 的系统点击音盖不住、只会多一声
        v.isSoundEffectsEnabled = false
        v.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        v.tag = TAG_TOOLBAR_CHIP
        v.setOnClickListener { onClick() }
        installToolbarTouch(v)
        return v
    }

    /**
     * 工具栏芯片触摸（与豆包原生工具栏、打字键同一套：摸到报、抬手触发）：
     * DOWN 只播报标签不触发；行内左右滑换芯片报新名；滑出下沿回键盘
     * （复合版不按坐标打字——上游无坐标打字 API，抬手取消触发，行为差
     * 见段3报告）；滑出上沿静默不触发；UP 落芯片上抬手触发 performClick。
     * 触摸流归 DOWN 芯片所有（根路由 Owner.TOOLBAR 整串转发到它），
     * MOVE/UP 都走这一个监听；坐标相对 DOWN 芯片、内部转屏幕坐标。
     */
    fun installToolbarTouch(v: TextView) {
        val ctx: Context = v.context
        val slopPx = ViewConfiguration.get(ctx).scaledTouchSlop.toFloat()
        var slide: ToolbarSlidePolicy? = null
        var slideChips: List<TextView> = emptyList()
        var announcer = ToolbarSlideAnnouncer()
        var prevLeftDown = false
        var prevLeftUp = false
        var downLocX = 0f
        var downLocY = 0f
        v.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val loc = IntArray(2)
                    v.getLocationOnScreen(loc)
                    downLocX = loc[0].toFloat()
                    downLocY = loc[1].toFloat()
                    val (chips, rect) = collectToolbarGeometry(v)
                    slideChips = chips
                    slide = if (chips.isEmpty()) null else ToolbarSlidePolicy(
                        chips.map { it.toChipRect() },
                        rect,
                        slopPx
                    )
                    announcer.reset()
                    prevLeftDown = false
                    prevLeftUp = false
                    val idx = slide?.onDown(downLocX + ev.x, downLocY + ev.y) ?: -1
                    announcer.seed(idx)
                    L.i("[TOOLBAR] 触摸 DOWN 芯片=${v.text} x=${(downLocX + ev.x).toInt()} y=${(downLocY + ev.y).toInt()}")
                    // DOWN 报名不能被打字静默窗吞掉：先解静音再报
                    Speaker.unmute()
                    Speaker.speak(v.text.toString())
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val s = slide
                    if (s != null) {
                        val sx = downLocX + ev.x
                        val sy = downLocY + ev.y
                        val idx = s.onMove(sx, sy)
                        if (s.leftDown != prevLeftDown || s.leftUp != prevLeftUp) {
                            L.i("[TOOLBAR] 滑动 闩锁 leftDown=${s.leftDown} leftUp=${s.leftUp} x=${sx.toInt()} y=${sy.toInt()}")
                            prevLeftDown = s.leftDown
                            prevLeftUp = s.leftUp
                        }
                        // 行内换芯片报芯片名；行下/行上静默（复合版无行下查名路，
                        // announcer 的 underFingerName 恒传 null）
                        val chipName = slideChips.getOrNull(idx)?.text?.toString()
                        announcer.onMove(s.leftDown, s.leftUp, idx, chipName, null)?.let {
                            Speaker.speak(it)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val s = slide
                    slide = null
                    if (s != null) {
                        val sx = downLocX + ev.x
                        val sy = downLocY + ev.y
                        if (s.leftDown) {
                            // 滑出下沿抬手＝回键盘：取消触发（不打字，见文件头行为差）
                            L.i("[TOOLBAR] 触摸 UP 滑出下沿取消 x=${sx.toInt()} y=${sy.toInt()}")
                        } else {
                            val idx = s.onUp(sx, sy)
                            if (idx >= 0) {
                                val chip = slideChips.getOrNull(idx)
                                if (chip != null) {
                                    L.i("[TOOLBAR] 触摸 UP 芯片=${chip.text} x=${sx.toInt()} y=${sy.toInt()}")
                                    if (triggerGuard.tryTrigger(chip, SystemClock.uptimeMillis())) {
                                        try { chip.performClick() } catch (_: Throwable) { }
                                    } else {
                                        L.i("[TOOLBAR] 触摸 UP 触发跳过（去重）：「${chip.text}」")
                                    }
                                }
                            } else {
                                L.i("[TOOLBAR] 触摸 UP 未触发 x=${sx.toInt()} y=${sy.toInt()} leftUp=${s.leftUp}")
                            }
                        }
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    slide = null
                    true
                }
                else -> true
            }
        }
    }

    private fun TextView.toChipRect(): ToolbarSlidePolicy.ChipRect {
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        return ToolbarSlidePolicy.ChipRect(
            loc[0].toFloat(), loc[1].toFloat(),
            (loc[0] + width).toFloat(), (loc[1] + height).toFloat()
        )
    }

    /** 行内各芯片＋行总矩形（屏幕坐标）：从锚芯片往上找容器收芯片 */
    private fun collectToolbarGeometry(anchor: View): Pair<List<TextView>, ToolbarSlidePolicy.ChipRect> {
        val zero = ToolbarSlidePolicy.ChipRect(0f, 0f, 0f, 0f)
        return try {
            val row = anchor.parent as? android.view.ViewGroup ?: return emptyList<TextView>() to zero
            val container = row.parent as? android.view.ViewGroup ?: return emptyList<TextView>() to zero
            val chips = ArrayList<TextView>()
            for (i in 0 until container.childCount) {
                val r = container.getChildAt(i) as? android.view.ViewGroup ?: continue
                for (j in 0 until r.childCount) {
                    val c = r.getChildAt(j) as? TextView ?: continue
                    if (c.visibility != View.VISIBLE) continue
                    if (!isToolbarChip(c)) continue
                    chips.add(c)
                }
            }
            if (chips.isEmpty()) return emptyList<TextView>() to zero
            val rects = chips.map { it.toChipRect() }
            val union = ToolbarSlidePolicy.ChipRect(
                rects.minOf { it.left }, rects.minOf { it.top },
                rects.maxOf { it.right }, rects.maxOf { it.bottom }
            )
            chips to union
        } catch (_: Throwable) {
            emptyList<TextView>() to zero
        }
    }

    /**
     * 工具动作分发（功能池 76 项，芯片直接调、不经过手势）：
     * - ACT 派生 57 项走 GestureMap.run，失败补 failHint 播报
     *   （候选三项自带播报，不重复报，与 GestureLayer.fireSlot 同口径）；
     * - 收起/发送三项走工具栏专用路（静默收起、放宽 active 门发送）；
     * - 原生 Q 14 项走 ToolbarInject.triggerToolbarAction，逐项记账
     *   （返回 true 只证明分发调到了、不证明生效，真机逐项听）；
     *   剪贴板/常用语 Q 不通退 ACT 按名点按；其余 Q 失败播报没打开；
     * - 额外 5 项按 key 直调（设置/逐字朗读/Tab/上屏确认）。
     */
    fun performTool(ctx: Context, tool: SwitchToolbarPolicy.Tool): Boolean {
        L.i("[TOOLBAR] 执行 ${tool.key}「${tool.label}」路由=${SwitchToolbarPolicy.routeKind(tool)}")
        return try {
            when (SwitchToolbarPolicy.routeKind(tool)) {
                SwitchToolbarPolicy.Route.NATIVE -> performNative(tool)
                SwitchToolbarPolicy.Route.EXTRA -> performExtra(ctx, tool)
                SwitchToolbarPolicy.Route.ACT -> performAct(tool)
            }
        } catch (t: Throwable) {
            L.hookError("SwitchToolbar.performTool(${tool.key})", t)
            false
        }
    }

    private fun performAct(tool: SwitchToolbarPolicy.Tool): Boolean {
        if (SwitchToolbarPolicy.isSpecialAct(tool)) {
            return when (tool.key) {
                // 静默收起：不播「键盘已收起」（我方原语义）
                "HIDE_IME" -> KeyboardOps.hide(announce = false)
                "EXECUTE_SEND" -> KeyboardOps.sendFromToolbar(hideAfter = false)
                "SEND_AND_HIDE" -> KeyboardOps.sendFromToolbar(hideAfter = true)
                else -> false
            }
        }
        val ok = GestureMap.run(tool.act)
        if (!ok) {
            Sound.play("boundary")
            Speaker.unmute()
            // 失败时自带播报的动作不叠第二句 failHint：候选三项
            // （「现在没有候选」）、临时关闭上半屏（「当前不是全屏模式」）、
            // 按名点按类（「没找到…按键/按钮」）、编辑面板、智能整理
            if (tool.act !in SELF_SPEAKING_FAILURES) {
                Speaker.speak(GestureMap.failHint(tool.act))
            }
        }
        return ok
    }

    private val SELF_SPEAKING_FAILURES: Set<Int> = setOf(
        ConfigSpec.ACT_COMMIT,
        ConfigSpec.ACT_CLEAR_CANDIDATE,
        ConfigSpec.ACT_TOGGLE_SINGLE_CANDIDATE,
        ConfigSpec.ACT_TOGGLE_FULLSCREEN,
        ConfigSpec.ACT_MENU,
        ConfigSpec.ACT_SYMBOL,
        ConfigSpec.ACT_ENGLISH,
        ConfigSpec.ACT_CHINESE,
        ConfigSpec.ACT_NUMBER,
        ConfigSpec.ACT_EDIT_PANEL,
        ConfigSpec.ACT_SMART_ORGANIZE,
    )

    private fun performNative(tool: SwitchToolbarPolicy.Tool): Boolean {
        val nativeKey = tool.nativeKey ?: return false
        val dispatched = ToolbarInject.triggerToolbarAction(nativeKey)
        // Q 探针记账：分发是否调到逐项留账，真机验收对日志
        L.i("[TOOLBAR-Q] ${tool.key} key=$nativeKey dispatched=$dispatched")
        if (dispatched) return true
        if (tool.fallbackAct != ConfigSpec.ACT_NONE) {
            L.i("[TOOLBAR-Q] ${tool.key} Q 不通，退 ACT 按名点按 act=${tool.fallbackAct}")
            val ok = GestureMap.run(tool.fallbackAct)
            if (!ok) {
                Sound.play("boundary")
                Speaker.unmute()
                Speaker.speak("${tool.label}没打开")
            }
            return ok
        }
        Sound.play("boundary")
        Speaker.unmute()
        Speaker.speak("${tool.label}没打开")
        return false
    }

    private fun performExtra(ctx: Context, tool: SwitchToolbarPolicy.Tool): Boolean =
        when (tool.key) {
            "OPEN_SETTINGS" -> {
                ModuleEntries.openSettings(ctx)
                true
            }
            "READ_EDITOR_SPELLED" -> {
                EditActions.readAllSpelled()
                true
            }
            "TAB" -> {
                val ok = EditPanel.sendKey(KeyEvent.KEYCODE_TAB)
                if (!ok) {
                    Sound.play("boundary")
                    Speaker.unmute()
                    Speaker.speak("当前编辑框不支持")
                }
                ok
            }
            // 浏览只置 pending，上屏确认靠这两颗芯片；无 pending 时明确播报
            "CLIPBOARD_COMMIT" -> {
                val ok = ClipboardNav.pastePending()
                if (!ok) {
                    Sound.play("boundary")
                    Speaker.unmute()
                    Speaker.speak("先选一条剪贴板")
                }
                ok
            }
            "PHRASE_COMMIT" -> {
                val ok = PhraseNav.commitPending()
                if (!ok) {
                    Sound.play("boundary")
                    Speaker.unmute()
                    Speaker.speak("先选一条常用语")
                }
                ok
            }
            else -> false
        }

    /**
     * 建行容器：工具＋切换芯片，按 layoutRows 分行（末行含切换芯片在
     * 最右）。芯片先量宽（UNSPECIFIED 宽、48dp 高）再分行；行宽上限＝
     * 屏宽。容器吃触摸：整行缝隙触摸由容器吃掉、不落到下层手势层变
     * 手势（根路由只转发命中芯片的流，缝隙流落到容器即止）。
     */
    fun buildRow(
        ctx: Context,
        tools: List<SwitchToolbarPolicy.Tool>,
        switchLabel: String,
    ): LinearLayout {
        val dm = ctx.resources.displayMetrics
        val gapPx = (SwitchToolbarPolicy.GAP_DP * dm.density + 0.5f).toInt()
        val chipH = (SwitchButtonPolicy.BUTTON_HEIGHT_DP * dm.density + 0.5f).toInt()
        val chips = LinkedHashMap<String, TextView>()
        for (tool in tools) {
            val chip = createChipView(ctx) { performTool(ctx, tool) }
            chip.text = tool.label
            chip.contentDescription = tool.label
            chips[tool.label] = chip
        }
        val switchChip = SwitchButton.createButtonView(ctx)
        switchChip.text = switchLabel
        switchChip.contentDescription = switchLabel
        switchChip.tag = TAG_SWITCH
        installToolbarTouch(switchChip)
        chips[switchLabel] = switchChip
        val widths = HashMap<String, Int>()
        for ((label, chip) in chips) {
            chip.measure(
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(chipH, View.MeasureSpec.EXACTLY)
            )
            widths[label] = chip.measuredWidth + if (label == switchLabel) 0 else gapPx
        }
        val rows = SwitchToolbarPolicy.layoutRows(tools, switchLabel, dm.widthPixels) { label ->
            widths[label] ?: 0
        }
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            // 容器不吃触摸（ours.8）：只有芯片可点，缝隙触摸穿过去，
            // 不挡原生工具栏与手势层
            isClickable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        for (row in rows) {
            val rowView = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            for ((index, label) in row.withIndex()) {
                val chip = chips[label] ?: continue
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, chipH
                )
                if (index < row.size - 1) lp.rightMargin = gapPx
                rowView.addView(chip, lp)
            }
            container.addView(rowView, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
        }
        container.tag = SwitchToolbarPolicy.serialize(tools)
        return container
    }

    /**
     * 同步行容器：工具表变了重建行（换工具是设置里的操作，不在打字
     * 中途发生）；否则就地改切换标签；显隐只在翻转时记账。
     * 返回是否发生了重建/显隐变化（宿主据此决定要不要重算 insets）。
     */
    fun syncRow(
        container: LinearLayout,
        tools: List<SwitchToolbarPolicy.Tool>,
        switchLabel: String,
        visible: Boolean,
    ): Boolean {
        val ctx = container.context
        var changed = false
        if (container.tag != SwitchToolbarPolicy.serialize(tools)) {
            val fresh = buildRow(ctx, tools, switchLabel)
            container.removeAllViews()
            while (fresh.childCount > 0) {
                val row = fresh.getChildAt(0)
                fresh.removeViewAt(0)
                container.addView(row)
            }
            container.tag = SwitchToolbarPolicy.serialize(tools)
            changed = true
            L.i("[TOOLBAR] 工具行重建 工具=${SwitchToolbarPolicy.serialize(tools)}")
        } else {
            val chip = switchChip(container)
            if (chip != null && chip.text.toString() != switchLabel) {
                chip.text = switchLabel
                chip.contentDescription = switchLabel
            }
        }
        val wantVis = if (visible) View.VISIBLE else View.GONE
        if (container.visibility != wantVis) {
            container.visibility = wantVis
            changed = true
            val rect = rowRect(container)
            val rectStr = rect?.let {
                "矩形=(${it.left.toInt()},${it.top.toInt()})-(${it.right.toInt()},${it.bottom.toInt()})"
            } ?: "矩形=未量出"
            L.i("[TOOLBAR] 工具行显隐 visible=$visible 工具=${SwitchToolbarPolicy.serialize(tools)} $rectStr")
        }
        return changed
    }

    /** 行容器屏幕矩形（验收日志用）：未挂窗/未布局回 null */
    fun rowRect(container: LinearLayout): ToolbarSlidePolicy.ChipRect? {
        return try {
            if (container.width <= 0 || container.height <= 0) return null
            val loc = IntArray(2)
            container.getLocationOnScreen(loc)
            ToolbarSlidePolicy.ChipRect(
                loc[0].toFloat(), loc[1].toFloat(),
                (loc[0] + container.width).toFloat(), (loc[1] + container.height).toFloat()
            )
        } catch (_: Throwable) { null }
    }

    /** 量取行容器（UNSPECIFIED 双向）：宿主定位用 */
    fun measureRow(container: LinearLayout): Pair<Int, Int> {
        container.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        return container.measuredWidth to container.measuredHeight
    }

    private fun switchChip(container: LinearLayout): TextView? {
        for (i in 0 until container.childCount) {
            val row = container.getChildAt(i) as? LinearLayout ?: continue
            for (j in 0 until row.childCount) {
                val chip = row.getChildAt(j) as? TextView ?: continue
                if (chip.tag == TAG_SWITCH) return chip
            }
        }
        return null
    }
}
