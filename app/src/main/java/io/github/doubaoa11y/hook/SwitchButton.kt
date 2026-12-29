package io.github.doubaoa11y.hook

import android.content.Context
import android.graphics.Rect
import android.graphics.Region
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import io.github.doubaoa11y.ConfigSpec

/**
 * 键盘上方整行工具栏宿主（复合版段3，自我方 fork SwitchButton 移植
 * 小改：双宿主改单宿主）。
 *
 * 整行是 IME decor 的子 View，与上半屏手势层同级、添加在其后
 * （z 序在上），行底贴键盘顶边（含工具栏/候选栏）、右缘对齐。
 * 半屏形态下整行落在键盘触摸区之外：onComputeInsets 把行矩形并入
 * 窗口触摸区域（内容顶边不动，应用让位不变），触摸/悬停才进得来；
 * 上半屏生效时触摸区域本就是整窗，不重复改。
 *
 * 触摸/悬停在根视图被 before-hook 截走，芯片自己的监听收不到：
 * KeyboardViewHooks 路由层 DOWN 先 hit-test 整行芯片，命中走
 * Owner.TOOLBAR 整串转发给命中芯片（坐标变换到芯片局部）；
 * 悬停 hit-test 优先于上半屏手势层与键盘探索，ENTER/MOVE 报芯片名、
 * EXIT 经 ToolbarLiftConfirm 150ms 确认后抬手触发。
 *
 * 显隐信号：键盘显示 && 整行开关开 && 读屏在 && 模块面板没开。
 * 录音中整行不隐藏（定死：语音芯片要能停录）。同步驱动点：
 * 键盘显示/收起、换输入框、设置变化、面板开合、decor 布局变化
 * （键盘顶边跟位）；sync 幂等、只在变化时动布局，避免布局自激。
 */
object SwitchButton {
    private val main = Handler(Looper.getMainLooper())
    private var rowView: LinearLayout? = null
    private var decor: ViewGroup? = null
    private var layoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null
    private var lastMargin = Int.MIN_VALUE
    private var inSync = false
    private var retries = 0
    private var rectLostLogged = false

    /** 行矩形（decor 窗口坐标），onComputeInsets 并入触摸区域用 */
    @Volatile private var rowRectInWindow: Rect? = null

    /** 切换芯片工厂：文字芯片，读屏可读名。点按翻转上半屏模式（始终↔仅候选）。 */
    fun createButtonView(ctx: Context): TextView {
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
        v.isSoundEffectsEnabled = false
        v.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        v.tag = SwitchToolbar.TAG_TOOLBAR_CHIP
        v.setOnClickListener { flip() }
        return v
    }

    /** 切换芯片点按：门控拒绝播报，放行翻转上半屏模式并同步标签 */
    private fun flip() {
        if (!Config.upperOn) {
            Speaker.unmute()
            Speaker.speak("先打开上半屏手势")
            return
        }
        when (val d = SwitchFlipPolicy.decide(
            recording = Voice.isRecording(),
            modulePanelOpen = modulePanelOpen(),
        )) {
            is SwitchFlipPolicy.Decision.Refuse -> {
                L.i("[TOOLBAR] 切换上半屏拒绝 reason=${d.reason}")
                Speaker.unmute()
                Speaker.speak(d.refusalText)
            }
            SwitchFlipPolicy.Decision.Allow -> {
                FullscreenMode.toggleScreenMode()
                sync("切换上半屏模式")
            }
        }
    }

    private fun modulePanelOpen(): Boolean = try {
        EditPanel.isOpen || CustomToolbar.editing() || Panels.active() != null
    } catch (_: Throwable) {
        false
    }

    /** 显隐＋挂摘＋跟位同步（各驱动点调用，幂等） */
    fun sync(why: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { sync(why) }
            return
        }
        if (inSync) return
        inSync = true
        try {
            syncLocked(why)
        } catch (t: Throwable) {
            L.hookError("SwitchButton.sync($why)", t)
        } finally {
            inSync = false
        }
    }

    private fun syncLocked(why: String) {
        val rowOn = Config.b("toolbarRowOn") && A11yState.recording
        val keyboardVisible = ServiceHooks.windowShown && FullscreenMode.keyboardShown()
        val visible = SwitchButtonPolicy.shouldShow(
            keyboardVisible = keyboardVisible,
            rowOn = rowOn,
            modulePanelOpen = modulePanelOpen(),
        )
        if (!visible) {
            retries = 0
            detachLocked(why)
            return
        }
        val svc = ViewA11yHooks.service ?: return
        val dv = try {
            svc.window?.window?.decorView as? ViewGroup
        } catch (_: Throwable) {
            null
        } ?: return
        // 两行共存（ours.8）：锚点取 InputView 顶与原生候选/工具栏
        // 带顶更靠上者，整行永远在原生工具栏之上，不压不吃原生行
        val kbTopScreen = SwitchButtonPolicy.anchorTop(
            FullscreenMode.measuredKeyboardTop(),
            VirtualKeys.toolbarTop(dv),
        )
        if (kbTopScreen == null) {
            // 键盘刚显示时 InputView 还没布局：稍后重试几次，别把行丢了
            if (rowView?.parent == null && retries < 5) {
                retries++
                main.postDelayed({ sync("等键盘顶边$retries") }, 150L)
            } else if (!rectLostLogged) {
                rectLostLogged = true
                L.i("[TOOLBAR] 键盘顶边暂失，整行保持现位 why=$why")
            }
            return
        }
        retries = 0
        rectLostLogged = false
        val tools = try {
            SwitchToolbarPolicy.parse(Config.s("toolbarTools"))
        } catch (_: Throwable) {
            SwitchToolbarPolicy.DEFAULT
        }
        val label = SwitchButtonPolicy.label(Config.upperMode == ConfigSpec.UPPER_ON)
        var row = rowView
        if (row == null) {
            row = SwitchToolbar.buildRow(svc, tools, label)
            rowView = row
        }
        val rowChanged = SwitchToolbar.syncRow(row, tools, label, visible = true)
        val (rowW, rowH) = SwitchToolbar.measureRow(row)
        val decorLoc = IntArray(2)
        dv.getLocationOnScreen(decorLoc)
        val kbTopInWindow = kbTopScreen - decorLoc[1]
        val margin = SwitchButtonPolicy.rowTopMargin(kbTopInWindow, rowH)
        if (margin == null) {
            L.i("[TOOLBAR] 键盘顶边之上放不下整行 kbTop=$kbTopInWindow rowH=$rowH why=$why")
            detachLocked(why)
            return
        }
        var layoutChanged = rowChanged
        if (row.parent !== dv) {
            (row.parent as? ViewGroup)?.removeView(row)
            val lp = if (dv is FrameLayout) {
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.END,
                ).apply { topMargin = margin }
            } else {
                ViewGroup.MarginLayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = margin
                    leftMargin = (dv.width - rowW).coerceAtLeast(0)
                }
            }
            dv.addView(row, lp)
            decor = dv
            lastMargin = margin
            layoutChanged = true
            watchLayout(dv)
            L.i("[TOOLBAR] 整行挂上 decor 工具=${SwitchToolbarPolicy.serialize(tools)} 标签=$label kbTop=$kbTopInWindow margin=$margin why=$why")
        } else {
            // z 序保持在手势层之上（手势层后挂时会被盖住，只影响视觉）；
            // 已在最上就不动，防布局回调里 requestLayout 自激
            if (dv.indexOfChild(row) != dv.childCount - 1) row.bringToFront()
            val lp = row.layoutParams as? ViewGroup.MarginLayoutParams
            if (lp != null && lp.topMargin != margin) {
                lp.topMargin = margin
                if (dv !is FrameLayout) lp.leftMargin = (dv.width - rowW).coerceAtLeast(0)
                row.layoutParams = lp
                layoutChanged = true
                L.i("[TOOLBAR] 整行跟位 margin=$margin kbTop=$kbTopInWindow why=$why")
            }
            lastMargin = margin
        }
        SwitchToolbar.rowContainer = row
        val left = (dv.width - rowW).coerceAtLeast(0)
        val newRect = Rect(left, margin, left + rowW, margin + rowH)
        if (newRect != rowRectInWindow) {
            rowRectInWindow = newRect
            layoutChanged = true
        }
        // 行矩形/显隐变了要重算触摸区域（半屏靠它把行并进触摸区）
        if (layoutChanged) dv.requestLayout()
    }

    private fun watchLayout(dv: ViewGroup) {
        if (layoutListener != null && decor === dv) return
        unwatchLayout()
        val li = ViewTreeObserver.OnGlobalLayoutListener {
            // 键盘顶边变化（候选栏/键盘类型/面板）时跟位；sync 变化才动布局，不自激
            if (rowView?.parent != null) sync("布局变化")
        }
        try {
            dv.viewTreeObserver.addOnGlobalLayoutListener(li)
            layoutListener = li
        } catch (t: Throwable) {
            L.hookError("SwitchButton.watchLayout", t)
        }
    }

    private fun unwatchLayout() {
        val li = layoutListener ?: return
        layoutListener = null
        try {
            decor?.viewTreeObserver?.removeOnGlobalLayoutListener(li)
        } catch (_: Throwable) {
        }
    }

    /** 摘行（键盘收起/开关关/面板开）：幂等 */
    fun detach(why: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { detach(why) }
            return
        }
        detachLocked(why)
    }

    private fun detachLocked(why: String) {
        val row = rowView
        clearHover()
        if (SwitchToolbar.rowContainer === row) SwitchToolbar.rowContainer = null
        rowRectInWindow = null
        lastMargin = Int.MIN_VALUE
        val parent = row?.parent as? ViewGroup
        if (parent != null && row != null) {
            try {
                parent.removeView(row)
            } catch (t: Throwable) {
                L.hookError("SwitchButton.detach", t)
            }
            L.i("[TOOLBAR] 整行摘下 why=$why")
            parent.requestLayout()
        }
        unwatchLayout()
        decor = null
    }

    /**
     * ImeService.onComputeInsets 之后调用（ServiceHooks 接线，在
     * FullscreenMode.onComputeInsets 之后）：半屏形态下把整行矩形并入
     * 窗口触摸区域，行才摸得到；内容/可见顶边不动。上半屏生效时
     * 触摸区域已是整窗，不重复改；行没挂时不改（不扰原行为）。
     */
    fun onComputeInsets(insets: Any) {
        val rect = rowRectInWindow ?: return
        if (rowView?.parent == null) return
        if (FullscreenMode.active) return
        val value = insets as? android.inputmethodservice.InputMethodService.Insets ?: return
        val dv = decor ?: return
        if (dv.width <= 0 || dv.height <= 0) return
        try {
            val region = Region()
            val contentTop = value.contentTopInsets.takeIf { it in 1 until dv.height }
                ?: rect.bottom
            region.set(0, contentTop, dv.width, dv.height)
            if (value.touchableInsets == 3 && !value.touchableRegion.isEmpty) {
                region.op(value.touchableRegion, Region.Op.UNION)
            }
            region.op(rect, Region.Op.UNION)
            value.touchableInsets = 3 // TOUCHABLE_INSETS_REGION
            value.touchableRegion.set(region)
        } catch (t: Throwable) {
            L.hookError("SwitchButton.onComputeInsets", t)
        }
    }

    // ---------------- 触摸/悬停 hit-test 转发（KeyboardViewHooks 路由层调用） ----------------

    /** DOWN 落点命中的芯片 View；没命中整行回 null（流归手势/键盘/原生） */
    fun hitChip(root: View, ev: MotionEvent): View? {
        val chips = SwitchToolbar.rowChips()
        if (chips.isEmpty()) return null
        val loc = IntArray(2)
        root.getLocationOnScreen(loc)
        val sx = loc[0] + ev.x
        val sy = loc[1] + ev.y
        val idx = ToolbarCatchPolicy.catchIndex(sx, sy, chips.map { it.toEnterChip() })
        return chips.getOrNull(idx)?.view
    }

    /** 把根视图的触摸事件变换坐标后转发给芯片（整串流都走这里） */
    fun forwardTouch(root: View, chip: View, ev: MotionEvent): Boolean {
        val rootLoc = IntArray(2)
        root.getLocationOnScreen(rootLoc)
        val chipLoc = IntArray(2)
        chip.getLocationOnScreen(chipLoc)
        val local = MotionEvent.obtain(ev)
        return try {
            local.setLocation(ev.x + rootLoc[0] - chipLoc[0], ev.y + rootLoc[1] - chipLoc[1])
            chip.dispatchTouchEvent(local)
            true
        } catch (t: Throwable) {
            L.hookError("SwitchButton.forwardTouch", t)
            false
        } finally {
            local.recycle()
        }
    }

    private var hoverChip: View? = null
    private val liftConfirm = ToolbarLiftConfirm()
    private var liftRunnable: Runnable? = null

    private fun clearHover() {
        hoverChip = null
        liftConfirm.clear()
        liftRunnable?.let { main.removeCallbacks(it) }
        liftRunnable = null
    }

    /**
     * 根悬停 hit-test（优先于上半屏手势层与键盘探索）：
     * ENTER/MOVE 落芯片上报芯片名（换芯片才报）并吃掉；落行外不吃、
     * 交回手势/键盘；EXIT 时若正悬在芯片上，挂起 150ms 确认后
     * 抬手触发（期间有新悬停续流＝手指还在滑，取消）。
     */
    fun onRootHover(root: View, ev: MotionEvent): Boolean {
        val chips = SwitchToolbar.rowChips()
        if (chips.isEmpty()) return false
        val now = SystemClock.uptimeMillis()
        return when (ev.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                liftConfirm.onContinuation(now)?.let {
                    liftRunnable?.let { r -> main.removeCallbacks(r) }
                    liftRunnable = null
                    L.i("[TOOLBAR] 悬停续流取消抬手确认 芯片=${it.name}")
                }
                val loc = IntArray(2)
                root.getLocationOnScreen(loc)
                val idx = ToolbarCatchPolicy.catchIndex(
                    loc[0] + ev.x, loc[1] + ev.y, chips.map { it.toEnterChip() }
                )
                val chip = chips.getOrNull(idx)
                if (chip == null) {
                    hoverChip = null
                    false
                } else {
                    if (hoverChip !== chip.view) {
                        hoverChip = chip.view
                        L.i("[TOOLBAR] 悬停芯片=${chip.name}")
                        Speaker.unmute()
                        Speaker.speak(chip.name)
                    }
                    true
                }
            }
            MotionEvent.ACTION_HOVER_EXIT -> {
                val chip = hoverChip ?: return false
                hoverChip = null
                val name = (chip as? TextView)?.text?.toString().orEmpty()
                if (SwitchToolbar.triggerGuard.isDuplicate(chip, now)) {
                    L.i("[TOOLBAR] 悬停抬手跳过（去重）：「$name」")
                    return true
                }
                liftConfirm.arm(chip, name, ToolbarLiftConfirm.Kind.CHIP, ev.x, ev.y, now)
                val r = Runnable {
                    liftRunnable = null
                    val pending = liftConfirm.confirmDue(SystemClock.uptimeMillis()) ?: return@Runnable
                    val target = pending.key as? View ?: return@Runnable
                    if (SwitchToolbar.triggerGuard.tryTrigger(target, SystemClock.uptimeMillis())) {
                        L.i("[TOOLBAR] 悬停抬手触发 芯片=${pending.name}")
                        try { target.performClick() } catch (_: Throwable) { }
                    }
                }
                liftRunnable = r
                main.postDelayed(r, ToolbarLiftConfirm.WINDOW_MS)
                true
            }
            else -> false
        }
    }
}
