package io.github.doubaoa11y.hook

import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import io.github.doubaoa11y.ConfigSpec

/**
 * 全屏输入时屏幕上半部分的手势层。
 *
 * 全屏手势支持：
 * 单指单击、单指双击、单指上下左右滑、双指双击、双指上下左右滑，外加八个拖动手势。
 * 每个槽位做什么由用户自己设，见设置里的“全屏与手势”。
 *
 * 两种收事件的方式：
 * - 直接触摸：读屏的触摸浏览在这块被暂停（或本来就是触摸穿透），手指事件直接到这里，
 *   按下不动抬手算单击、连着两次算双击、滑动按主轴方向算，双指同理。
 * - 悬停：读屏（比如 TalkBack）的触摸浏览还开着，手指在屏幕上移动发的是悬停事件，
 *   按悬停的位移判断方向，抬手算单击，读屏双击本控件时会收到 ACTION_CLICK，按双击处理。
 *
 * 触摸事件由 FullscreenMode 在键盘窗口根视图上统一路由进来，不靠本控件自己抢焦点。
 */
class GestureLayer(ctx: Context) : View(ctx) {

    /** 尺寸变了要通知外面重新算穿透区域 */
    var onHeightChanged: (() -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private var twoTapPending = false
    private var twoTapUpAt = 0L
    private var twoTapX = 0f
    private var twoTapY = 0f

    init {
        isClickable = true
        // 不要抢焦点：焦点必须留在下面的编辑框上，否则全屏时打字会丢焦点。
        // 读屏要摸到这块靠 importantForAccessibility + clickable，不靠焦点。
        isFocusable = false
        isFocusableInTouchMode = false
        // 触摸浏览开着时要能摸到这块（TalkBack 按无障碍节点来做悬停），所以不能隐藏
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        contentDescription = "全屏手势区"
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // 全屏手势区不再画提示文字和分界线（用户要求去掉，免得盖住应用内容）
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        onHeightChanged?.invoke()
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.view.View"
        info.contentDescription = "全屏手势区"
        info.isClickable = true
        info.isLongClickable = true
        // 让读屏把“上下滑”当成滚动动作发过来，见 performAccessibilityAction
        info.isScrollable = true
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_LONG_CLICK)
    }

    /**
     * 读屏在本控件上的动作。
     *
     * TalkBack 这一类读屏没有“让输入法暂停触摸浏览”的接口（[TouchGuard] 里说明了原因），
     * 手指的滑动会被读屏自己吃掉、转成“滚动”动作发过来。所以这里把无障碍动作接上：
     * - 双击（ACTION_CLICK）→ 单指双击；
     * - 向下滚（SCROLL_FORWARD）→ 单指向下滑，向上滚 → 单指向上滑；
     * - 长按（ACTION_LONG_CLICK）→ 单指单击（保留一个“点一下”的入口）。
     * 这样即使触摸浏览停不下来，全屏手势区在 TalkBack、解说、天坦这些读屏下也都能用。
     */
    override fun performAccessibilityAction(action: Int, args: android.os.Bundle?): Boolean {
        val cand = isCandidateGestureActive()
        when (action) {
            AccessibilityNodeInfo.ACTION_CLICK -> {
                cancelTap()
                fire(if (cand) ConfigSpec.G_CAND_DOUBLE_TAP else ConfigSpec.G_SINGLE_DOUBLE_TAP, "读屏双击", double = true)
                return true
            }
            AccessibilityNodeInfo.ACTION_LONG_CLICK -> {
                fire(if (cand) ConfigSpec.G_CAND_TAP else ConfigSpec.G_SINGLE_TAP, "读屏长按")
                return true
            }
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> {
                fire(if (cand) ConfigSpec.G_CAND_DOWN else ConfigSpec.G_SINGLE_DOWN, "读屏下滑")
                return true
            }
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> {
                fire(if (cand) ConfigSpec.G_CAND_UP else ConfigSpec.G_SINGLE_UP, "读屏上滑")
                return true
            }
        }
        return super.performAccessibilityAction(action, args)
    }

    // ---------------- 尺寸与阈值 ----------------

    private val density get() = resources.displayMetrics.density

    /** 判“有没有滑动”的距离：沿用原半屏选候选字的固定 16dp 起点位移判定 */
    private val slop: Float get() = 16f * density

    /** 判“单指单击是否仍停在原地”的容差 */
    private val tapSlop: Float get() = slop

    /** 按下不动、抬手就算单击：手指按住的时长放得很宽，慢慢点也算，只要没划走 */
    private val tapMaxMs = 1000L

    /** 单击与双击之间的等待时间 */
    private val doubleGapMs = 260L

    /** 双指滑动阈值下限 18dp，避免双指点按时轻微抖动误判成双指滑动 */
    private val twoSlideSlop: Float get() = maxOf(slop, 18f * density)
    /** 双指双击中心点容差（至少 80dp），防止两拍落点略有偏移被拒 */
    private val twoTapRadius: Float get() = maxOf(slop * 4f, 80f * density)
    /** 双指双击允许的空中间隔（第 1 拍抬手到第 2 拍按下） */
    private val twoDoubleGapMs: Long get() = TwoFingerTapPolicy.doubleGapMs(1)

    // ---------------- 直接触摸 ----------------

    private var downX = 0f
    private var downY = 0f
    private var downAt = 0L
    private var twoDownAt = 0L
    private var twoUpX = 0f
    private var twoUpY = 0f
    private var tracking = false
    private var fingers = 1
    private var maxFingers = 1
    private var fired = false

    private val tracker = SingleFingerGestureTracker()
    private val turnSlop: Float get() = maxOf(22f * density, 1.35f * slop)
    /** 拖移步长：横向按屏宽 1/16（至少 28dp），纵向按屏高 1/24（至少 36dp），避免短距离微移误触发连续拖移 */
    private val dragWidthPx: Float get() = maxOf(28f * density, resources.displayMetrics.widthPixels / 16f)
    private val dragHeightPx: Float get() = maxOf(36f * density, resources.displayMetrics.heightPixels / 24f)

    /** 拖动状态：进入后按位移 + fsDragMs 间隔平稳重复，停住绝不触发 */
    private var dragging = false
    private var dragLockedSlot = -1
    private var gestureLocked = false
    private var candGestureMode = false
    private var dragX = 0f
    private var dragY = 0f
    private var dragAt = 0L
    private var pendingSlideSlot: Int? = null
    private var pendingSlideHow = ""
    private var pendingCompound = false

    private fun stopDragTimers() {
        pendingSlideSlot = null
        pendingSlideHow = ""
        pendingCompound = false
        dragLockedSlot = -1
        dragAt = 0L
    }

    private fun isHorizontalDragSlot(slot: Int): Boolean = when (slot) {
        ConfigSpec.G_DRAG_LEFT, ConfigSpec.G_DRAG_RIGHT,
        ConfigSpec.G_DRAG2_LEFT, ConfigSpec.G_DRAG2_RIGHT,
        ConfigSpec.G_CAND_DRAG_LEFT, ConfigSpec.G_CAND_DRAG_RIGHT -> true
        else -> false
    }

    private fun dragThresholdCrossed(dx: Float, dy: Float, lockedSlot: Int = -1): Boolean {
        if (lockedSlot >= 0) {
            return if (isHorizontalDragSlot(lockedSlot)) {
                kotlin.math.abs(dx) >= dragWidthPx
            } else {
                kotlin.math.abs(dy) >= dragHeightPx
            }
        }
        return if (kotlin.math.abs(dx) >= kotlin.math.abs(dy)) {
            kotlin.math.abs(dx) >= dragWidthPx
        } else {
            kotlin.math.abs(dy) >= dragHeightPx
        }
    }

    /** 拖动中锁轴不锁正反：同轴反方向拖动时立即切到反向槽位，避免继续执行旧方向 */
    private fun resolveLockedDragSlot(lockedSlot: Int, fingers: Int, cand: Boolean, mx: Float, my: Float): Int {
        if (lockedSlot < 0) return if (cand) GestureMap.candDragSlot(mx, my) else GestureMap.dragSlot(fingers, mx, my)
        val horiz = isHorizontalDragSlot(lockedSlot)
        return when {
            cand && horiz -> if (mx > 0f) ConfigSpec.G_CAND_DRAG_RIGHT else ConfigSpec.G_CAND_DRAG_LEFT
            cand -> if (my > 0f) ConfigSpec.G_CAND_DRAG_DOWN else ConfigSpec.G_CAND_DRAG_UP
            fingers >= 2 && horiz -> if (mx > 0f) ConfigSpec.G_DRAG2_RIGHT else ConfigSpec.G_DRAG2_LEFT
            fingers >= 2 -> if (my > 0f) ConfigSpec.G_DRAG2_DOWN else ConfigSpec.G_DRAG2_UP
            horiz -> if (mx > 0f) ConfigSpec.G_DRAG_RIGHT else ConfigSpec.G_DRAG_LEFT
            else -> if (my > 0f) ConfigSpec.G_DRAG_DOWN else ConfigSpec.G_DRAG_UP
        }
    }

    /** 等待判定的单指单击（等看有没有第二次点击） */
    private var tapPending = false

    /** 单击已经执行过了（“抬手立即执行”的那条路），后面再来一次点击就是双击 */
    private var tapFired = false
    private var lastTapAt = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f

    /** 等待收尾：只是把“还能双击”的窗口关掉，不再用它来执行单击 */
    private val tapRunner = Runnable {
        tapPending = false
        tapFired = false
    }

    /** 等双击窗口过完、确认不是双击之后才执行的那一下单指单击 */
    private val singleRunner = Runnable {
        if (tapPending && !tapFired) {
            tapPending = false
            fire(ConfigSpec.G_SINGLE_TAP, "单指单击")
        }
    }

    /** 候选模式下等双击窗口过完后执行的单指单击 */
    private val candSingleRunner = Runnable {
        if (tapPending && !tapFired) {
            tapPending = false
            fire(ConfigSpec.G_CAND_TAP, "候选单指单击")
        }
    }

    /** 等双指双击窗口过完、确认不是双指双击之后才执行的那一下双指单击 */
    private val twoSingleRunner: Runnable = object : Runnable {
        override fun run() {
            if (!twoTapPending) return
            // 若第二拍的第一根手指刚落屏（<120ms），稍等第二根手指落地，避免双指双击被抢跑
            if (tracking && maxFingers == 1 && !fired && SystemClock.uptimeMillis() - downAt in 0L..120L) {
                main.postDelayed(this, 80L)
                return
            }
            twoTapPending = false
            twoTapUpAt = 0L
            fire(ConfigSpec.G_DOUBLE_SINGLE_TAP, "双指单击")
        }
    }

    /** 仅绑了双指双击时，窗口到期后清掉挂起状态 */
    private val twoTapExpireRunner: Runnable = object : Runnable {
        override fun run() {
            if (!twoTapPending) return
            if (tracking && maxFingers == 1 && !fired && SystemClock.uptimeMillis() - downAt in 0L..120L) {
                main.postDelayed(this, 80L)
                return
            }
            twoTapPending = false
            twoTapUpAt = 0L
        }
    }

    private fun cancelTwoTap() {
        twoTapPending = false
        twoTapUpAt = 0L
        main.removeCallbacks(twoSingleRunner)
        main.removeCallbacks(twoTapExpireRunner)
    }

    override fun onDetachedFromWindow() {
        try {
            cancelTouch()
        } catch (t: Throwable) {
            L.hookError("GestureLayer.detach", t)
        } finally {
            super.onDetachedFromWindow()
        }
    }

    /** 一次手势作废（手指划出了手势区、或者被别的层接管）：不执行、不留状态 */
    fun cancelTouch() {
        tracking = false
        fired = false
        dragging = false
        gestureLocked = false
        candGestureMode = false
        tracker.reset()
        stopDragTimers()
        cancelHover()
        cancelTap()
        cancelTwoTap()
    }

    private fun midX(ev: MotionEvent): Float =
        if (ev.pointerCount >= 2) (ev.getX(0) + ev.getX(1)) / 2f else ev.x

    private fun midY(ev: MotionEvent): Float =
        if (ev.pointerCount >= 2) (ev.getY(0) + ev.getY(1)) / 2f else ev.y

    fun handleTouch(ev: MotionEvent): Boolean {
        if (!isShown || height <= 0) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                stopDragTimers()
                candGestureMode = isCandidateGestureActive()
                if (!candGestureMode) {
                    tracker.onDown(ev.x, ev.y, ev.eventTime, slop, turnSlop, density)
                } else {
                    tracker.reset()
                }
                downX = ev.x
                downY = ev.y
                downAt = ev.eventTime
                twoDownAt = ev.eventTime
                twoUpX = ev.x
                twoUpY = ev.y
                fingers = 1
                maxFingers = 1
                fired = false
                dragging = false
                gestureLocked = false
                tracking = ev.y <= height
                if (!tracking) return false
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (!tracking) return false
                if (candGestureMode) {
                    // 候选模式下仅允许触发候选手势，忽略双指输入
                    cancelTap()
                    cancelTwoTap()
                    stopDragTimers()
                    dragging = false
                    fired = true
                    gestureLocked = true
                    return true
                }
                val prevMax = maxFingers
                fingers = ev.pointerCount
                if (fingers > maxFingers) maxFingers = fingers
                if (prevMax < 2 && ev.pointerCount >= 2) {
                    if (dragging) {
                        stopDragTimers()
                        dragging = false
                        fired = true
                        gestureLocked = true
                        return true
                    }
                    cancelTap()
                    main.removeCallbacks(twoSingleRunner)
                    main.removeCallbacks(twoTapExpireRunner)
                    if (!fired && pendingSlideSlot != null) stopDragTimers()
                    val cx = midX(ev)
                    val cy = midY(ev)
                    downX = cx
                    downY = cy
                    twoUpX = cx
                    twoUpY = cy
                    twoDownAt = if (ev.eventTime - downAt in 0L..120L) downAt else ev.eventTime
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (!tracking) return false
                if (gestureLocked) return true
                if (candGestureMode) {
                    val curX = ev.x
                    val curY = ev.y
                    val dx = curX - downX
                    val dy = curY - downY
                    if (!fired && !dragging && pendingSlideSlot == null) {
                        val slideSlot = GestureMap.candSlide(dx, dy, slop)
                        if (slideSlot != null) {
                            cancelTap()
                            cancelTwoTap()
                            val slideAction = GestureMap.actionOf(slideSlot)
                            val dragSlot = GestureMap.candDragSlot(dx, dy)
                            val dragAction = GestureMap.actionOf(dragSlot)
                            val dragOn = Config.b("fsDrag") && dragAction != ConfigSpec.ACT_NONE
                            if (slideAction != ConfigSpec.ACT_NONE && (!dragOn || dragAction == slideAction)) {
                                // 零延迟：未绑拖动或拖动与滑动同动作时，越阈立即触发；同动作还直接衔接连续拖移
                                fired = true
                                fire(slideSlot, "候选单指滑动")
                                if (dragOn && dragAction == slideAction) {
                                    dragging = true
                                    dragLockedSlot = dragSlot
                                    dragX = curX
                                    dragY = curY
                                    dragAt = ev.eventTime
                                }
                            } else if (dragOn) {
                                // 拖动绑了不同动作：挂起滑动，短划抬手走滑动、长拖走拖动
                                pendingSlideSlot = slideSlot
                                pendingSlideHow = "候选单指滑动"
                                pendingCompound = false
                                dragX = curX
                                dragY = curY
                                dragAt = ev.eventTime
                            } else {
                                fired = true
                            }
                        }
                        return true
                    }
                    if (pendingSlideSlot != null && !dragging) {
                        if (Config.b("fsDrag")) {
                            val mx = curX - dragX
                            val my = curY - dragY
                            if (dragThresholdCrossed(mx, my) && ev.eventTime - dragAt >= 230L) {
                                val slot = GestureMap.candDragSlot(mx, my)
                                if (GestureMap.actionOf(slot) != ConfigSpec.ACT_NONE) {
                                    pendingSlideSlot = null
                                    pendingCompound = false
                                    fired = true
                                    dragging = true
                                    dragLockedSlot = slot
                                    dragX = curX
                                    dragY = curY
                                    dragAt = ev.eventTime
                                    fire(slot, "候选单指拖动")
                                }
                            }
                        }
                        return true
                    }
                    if (!dragging || !Config.b("fsDrag")) return true
                    val mx = curX - dragX
                    val my = curY - dragY
                    if (!dragThresholdCrossed(mx, my, dragLockedSlot)) return true
                    val gap = Config.i("fsDragMs").coerceIn(100, 2000).toLong()
                    if (ev.eventTime - dragAt < gap) return true
                    val slot = resolveLockedDragSlot(dragLockedSlot, 1, cand = true, mx = mx, my = my)
                    dragLockedSlot = slot
                    dragX = curX
                    dragY = curY
                    dragAt = ev.eventTime
                    if (GestureMap.actionOf(slot) != ConfigSpec.ACT_NONE) {
                        fire(slot, "候选单指拖动")
                    }
                    return true
                }
                if (maxFingers >= 2 && ev.pointerCount < 2) {
                    return true
                }
                if (maxFingers == 1) tracker.onMove(ev)
                val curX = if (maxFingers >= 2) midX(ev) else ev.x
                val curY = if (maxFingers >= 2) midY(ev) else ev.y
                if (maxFingers >= 2) {
                    twoUpX = curX
                    twoUpY = curY
                }
                val moveSlop = if (maxFingers >= 2) twoSlideSlop else slop
                val dx = curX - downX
                val dy = curY - downY
                if (!fired && !dragging && pendingSlideSlot == null) {
                    val slideSlot = if (maxFingers >= 2) GestureMap.doubleSlide(dx, dy, moveSlop)
                    else GestureMap.singleSlide(dx, dy, moveSlop)
                    if (slideSlot != null) {
                        cancelTap()
                        cancelTwoTap()
                        val dragSlot = GestureMap.dragSlot(maxFingers, dx, dy)
                        val dragAction = GestureMap.actionOf(dragSlot)
                        val how = if (maxFingers >= 2) "双指滑动" else "单指滑动"
                        val deferForDrag = TwoFingerTapPolicy.shouldDeferSlideForDrag(Config.b("fsDrag"), dragAction)
                        val firstDir = if (maxFingers == 1) GestureMap.slideDirection(slideSlot) else GestureMap.DIR_NONE
                        val needCompound = maxFingers == 1 && GestureMap.hasCompoundFrom(firstDir)
                        if (deferForDrag || needCompound) {
                            // 启用拖动或该方向绑了往返/拐角手势：挂起普通滑动，短划抬手走滑动或复合手势，持续拖移走拖动
                            pendingSlideSlot = slideSlot
                            pendingSlideHow = how
                            pendingCompound = needCompound
                            dragX = curX
                            dragY = curY
                            dragAt = ev.eventTime
                        } else {
                            fired = true
                            fire(slideSlot, how)
                            dragX = curX
                            dragY = curY
                            dragAt = ev.eventTime
                        }
                    }
                    return true
                }
                if (pendingSlideSlot != null && !dragging) {
                    if (Config.b("fsDrag") && (maxFingers >= 2 || !tracker.hasTurnEvidence)) {
                        val mx = curX - dragX
                        val my = curY - dragY
                        if (dragThresholdCrossed(mx, my) && ev.eventTime - dragAt >= 230L) {
                            val slot = GestureMap.dragSlot(maxFingers, mx, my)
                            if (GestureMap.actionOf(slot) != ConfigSpec.ACT_NONE) {
                                pendingSlideSlot = null
                                pendingCompound = false
                                fired = true
                                dragging = true
                                dragLockedSlot = slot
                                dragX = curX
                                dragY = curY
                                dragAt = ev.eventTime
                                fire(slot, if (maxFingers >= 2) "双指拖动" else "单指拖动")
                            }
                        }
                    }
                    return true
                }
                // 已经进入拖动状态且手指继续移动：位移达到拖移步长且间隔达到 fsDragMs 才触发下一步（停住绝不触发）
                if (!dragging || !Config.b("fsDrag")) return true
                val mx = curX - dragX
                val my = curY - dragY
                if (!dragThresholdCrossed(mx, my, dragLockedSlot)) return true
                val gap = Config.i("fsDragMs").coerceIn(100, 2000).toLong()
                if (ev.eventTime - dragAt < gap) return true
                val slot = resolveLockedDragSlot(dragLockedSlot, maxFingers, cand = false, mx = mx, my = my)
                dragLockedSlot = slot
                dragX = curX
                dragY = curY
                dragAt = ev.eventTime
                if (GestureMap.actionOf(slot) != ConfigSpec.ACT_NONE) {
                    fire(slot, if (maxFingers >= 2) "双指拖动" else "单指拖动")
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (!tracking) return false
                if (maxFingers >= 2 && ev.pointerCount >= 2) {
                    twoUpX = midX(ev)
                    twoUpY = midY(ev)
                }
                fingers = (ev.pointerCount - 1).coerceAtLeast(1)
                if (maxFingers >= 2 && fingers < 2) {
                    if (dragging) {
                        stopDragTimers()
                        dragging = false
                        fired = true
                    } else {
                        val pending = pendingSlideSlot
                        if (pending != null && !fired) {
                            val how = pendingSlideHow
                            stopDragTimers()
                            fired = true
                            fire(pending, how)
                        } else if (!fired) {
                            // 末点补判：极快双指滑动在抬指瞬间才越阈时仍按双指滑动处理，避免误判为双指点按
                            val fastSlide = GestureMap.doubleSlide(twoUpX - downX, twoUpY - downY, twoSlideSlop)
                            if (fastSlide != null) {
                                cancelTap()
                                cancelTwoTap()
                                fired = true
                                fire(fastSlide, "双指滑动")
                            }
                        }
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                if (!tracking) return false
                tracking = false
                val wasCand = candGestureMode
                candGestureMode = false
                val pending = pendingSlideSlot
                val pendingHow = pendingSlideHow
                val wasCompound = pendingCompound
                val wasDragging = dragging
                if (pending != null && !fired && !wasDragging) {
                    val resolved = if (!wasCand && wasCompound && maxFingers == 1) {
                        tracker.onMove(ev)
                        when (val r = tracker.classifyOnUp(ev.x, ev.y, ev.eventTime)) {
                            is SingleFingerGestureTracker.UpResult.Compound -> {
                                val cs = GestureMap.compoundSlot(r.firstDir, r.secondDir)
                                if (cs != null && GestureMap.actionOf(cs) != ConfigSpec.ACT_NONE) {
                                    cs to (if (GestureMap.isOppositeDir(r.firstDir, r.secondDir)) "单指往返" else "单指拐角")
                                } else {
                                    pending to pendingHow
                                }
                            }
                            else -> pending to pendingHow
                        }
                    } else pending to pendingHow
                    stopDragTimers()
                    dragging = false
                    fired = true
                    if (!wasCand || GestureMap.actionOf(resolved.first) != ConfigSpec.ACT_NONE) {
                        fire(resolved.first, resolved.second)
                    }
                } else {
                    stopDragTimers()
                    dragging = false
                    if (!fired && !wasDragging) {
                        if (wasCand) {
                            cancelTwoTap()
                            val dx = ev.x - downX
                            val dy = ev.y - downY
                            val quick = ev.eventTime - downAt <= tapMaxMs
                            val still = kotlin.math.abs(dx) <= tapSlop && kotlin.math.abs(dy) <= tapSlop
                            if (quick && still) {
                                onCandSingleTap(ev.x, ev.y, ev.eventTime)
                            } else if (!still) {
                                val fastSlide = GestureMap.candSlide(dx, dy, slop)
                                if (fastSlide != null && GestureMap.actionOf(fastSlide) != ConfigSpec.ACT_NONE) {
                                    cancelTap()
                                    fire(fastSlide, "候选单指滑动")
                                }
                            }
                        } else if (maxFingers >= 2) {
                            cancelTap()
                            val quick = ev.eventTime - twoDownAt <= tapMaxMs
                            if (quick) {
                                onTwoFingerTap(twoUpX, twoUpY, twoDownAt, ev.eventTime)
                            } else {
                                cancelTwoTap()
                            }
                        } else {
                            cancelTwoTap()
                            val dx = ev.x - downX
                            val dy = ev.y - downY
                            val quick = ev.eventTime - downAt <= tapMaxMs
                            val still = kotlin.math.abs(dx) <= tapSlop && kotlin.math.abs(dy) <= tapSlop
                            if (quick && still) {
                                onSingleTap(ev.x, ev.y, ev.eventTime)
                            } else if (!still) {
                                // 极快短划在 UP 帧才越阈时补判普通单指滑动
                                val fastSlide = GestureMap.singleSlide(dx, dy, slop)
                                if (fastSlide != null) {
                                    cancelTap()
                                    fire(fastSlide, "单指滑动")
                                }
                            }
                        }
                    }
                }
                fired = false
                gestureLocked = false
            }
            MotionEvent.ACTION_CANCEL -> {
                tracking = false
                fired = false
                dragging = false
                gestureLocked = false
                candGestureMode = false
                stopDragTimers()
                cancelTwoTap()
            }
            else -> return tracking
        }
        return true
    }

    private fun onTwoFingerTap(x: Float, y: Float, tapDownAt: Long, tapUpAt: Long) {
        val gap = twoDoubleGapMs
        if (TwoFingerTapPolicy.isDoubleTap(
                pending = twoTapPending,
                firstUpAt = twoTapUpAt,
                secondDownAt = tapDownAt,
                dx = x - twoTapX,
                dy = y - twoTapY,
                radius = twoTapRadius,
                gapMs = gap,
            )
        ) {
            cancelTwoTap()
            fire(ConfigSpec.G_DOUBLE_TAP, "双指双击", double = true)
            return
        }
        val hasSingle = GestureMap.actionOf(ConfigSpec.G_DOUBLE_SINGLE_TAP) != ConfigSpec.ACT_NONE
        val hasDouble = GestureMap.actionOf(ConfigSpec.G_DOUBLE_TAP) != ConfigSpec.ACT_NONE
        if (hasSingle && !hasDouble) {
            cancelTwoTap()
            fire(ConfigSpec.G_DOUBLE_SINGLE_TAP, "双指单击")
            return
        }
        twoTapPending = true
        twoTapUpAt = tapUpAt
        twoTapX = x
        twoTapY = y
        main.removeCallbacks(twoSingleRunner)
        main.removeCallbacks(twoTapExpireRunner)
        if (hasSingle) {
            main.postDelayed(twoSingleRunner, gap)
        } else if (hasDouble) {
            main.postDelayed(twoTapExpireRunner, gap)
        } else {
            twoTapPending = false
            twoTapUpAt = 0L
        }
    }

    private fun hasDoubleTapAction(): Boolean {
        if (ClipboardNav.hasPending() || PhraseNav.hasPending()) return true
        return GestureMap.actionOf(ConfigSpec.G_SINGLE_DOUBLE_TAP) != ConfigSpec.ACT_NONE
    }

    /** 候选模式单击/双击：无双击绑定时单击零延迟，无单击绑定时静默等待双击不误报 */
    private fun onCandSingleTap(x: Float, y: Float, at: Long) {
        val hasSingle = GestureMap.actionOf(ConfigSpec.G_CAND_TAP) != ConfigSpec.ACT_NONE
        val hasDouble = ClipboardNav.hasPending() || PhraseNav.hasPending() ||
            GestureMap.actionOf(ConfigSpec.G_CAND_DOUBLE_TAP) != ConfigSpec.ACT_NONE
        if (hasDouble && tapPending && at - lastTapAt <= doubleGapMs &&
            kotlin.math.abs(x - lastTapX) <= slop * 3 && kotlin.math.abs(y - lastTapY) <= slop * 3
        ) {
            val already = tapFired
            cancelTap()
            lastTapAt = 0L
            if (already) Speaker.stop()
            fire(ConfigSpec.G_CAND_DOUBLE_TAP, "候选单指双击", double = true)
            return
        }
        if (!hasDouble) {
            cancelTap()
            lastTapAt = 0L
            if (hasSingle) fire(ConfigSpec.G_CAND_TAP, "候选单指单击")
            return
        }
        tapPending = true
        tapFired = false
        lastTapAt = at
        lastTapX = x
        lastTapY = y
        main.removeCallbacks(tapRunner)
        main.removeCallbacks(singleRunner)
        main.removeCallbacks(candSingleRunner)
        if (!hasSingle) {
            main.postDelayed(tapRunner, doubleGapMs)
        } else {
            main.postDelayed(candSingleRunner, doubleGapMs)
        }
    }

    private fun onSingleTap(x: Float, y: Float, at: Long) {
        val canDouble = hasDoubleTapAction()
        // 仅存在有效双击动作时才配对双击，避免双击留空时快速连点两下被转去空槽
        if (canDouble && tapPending && at - lastTapAt <= doubleGapMs &&
            kotlin.math.abs(x - lastTapX) <= slop * 3 && kotlin.math.abs(y - lastTapY) <= slop * 3
        ) {
            val already = tapFired
            cancelTap()
            lastTapAt = 0L
            // 刚才单击已经读过一遍了，双击的播报要把它打断，不然两句话叠在一起
            if (already) Speaker.stop()
            // 双击有自己的音效（double_tap）：做成了才响，做不成还是“做不了”的音（见 fireSlot）
            fire(ConfigSpec.G_SINGLE_DOUBLE_TAP, "单指双击", double = true)
            return
        }
        if (!canDouble) {
            cancelTap()
            lastTapAt = 0L
            fire(ConfigSpec.G_SINGLE_TAP, "单指单击")
            return
        }
        tapPending = true
        tapFired = false
        lastTapAt = at
        lastTapX = x
        lastTapY = y
        main.removeCallbacks(tapRunner)
        main.removeCallbacks(singleRunner)
        main.removeCallbacks(candSingleRunner)
        if (tapDelayNeeded()) {
            // 这一单击可能是“删字、粘贴、发送”这类做了就退不回来的事，或者可能是双击的前半：
            // 等一个双击窗口，确认不是双击再执行
            main.postDelayed(singleRunner, doubleGapMs)
        } else {
            // 朗读、移动光标、切编辑菜单：抬手就执行，不等
            tapFired = true
            fire(ConfigSpec.G_SINGLE_TAP, "单指单击")
            main.postDelayed(tapRunner, doubleGapMs)
        }
    }

    /**
     * 这一下单击要不要等双击窗口。
     *
     * 有候选时单击可能是双击上屏的第一拍，删字、粘贴、发送、清空这些也是一下就改不回来的，
     * 必须先确认用户不是双击；其余（朗读、移动、切换选项）抬手就做。
     */
    private fun tapDelayNeeded(): Boolean {
        if (ClipboardNav.hasPending() || PhraseNav.hasPending()) return true
        // 双击槽位绑着动作：这一下可能是双击的前半，不能马上把单击的事做掉，
        // 否则双击会“单击动作 + 双击动作”各来一遍（用户反馈的误触发）。
        // 槽位留空就等于没有歧义，单击可以零延迟。
        if (GestureMap.actionOf(ConfigSpec.G_SINGLE_DOUBLE_TAP) != 0) return true
        return GestureMap.destructive(GestureMap.actionOf(ConfigSpec.G_SINGLE_TAP))
    }

    private fun cancelTap() {
        tapPending = false
        tapFired = false
        main.removeCallbacks(tapRunner)
        main.removeCallbacks(singleRunner)
        main.removeCallbacks(candSingleRunner)
    }

    // ---------------- 悬停（触摸浏览还开着） ----------------

    private var hoverX = 0f
    private var hoverY = 0f
    private var hoverAt = 0L
    private var hoverFired = false
    private var hoverMoved = false
    private var hoverInside = false

    /** 当前是否正在跟踪上半屏手势区的悬停（只有跟踪中的悬停离开才归手势层收尾，绝不吞掉键盘区的抬手） */
    val isHoverTracking: Boolean get() = hoverInside

    fun cancelHover() {
        hoverInside = false
        hoverFired = false
        hoverMoved = false
    }

    fun handleHover(ev: MotionEvent): Boolean {
        if (!isShown || height <= 0) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER -> {
                hoverX = ev.x
                hoverY = ev.y
                hoverAt = ev.eventTime
                hoverFired = false
                hoverMoved = false
                hoverInside = true
                // 悬停进入也只在真正执行手势时震一次，这里不再震（否则同样会震两次）
            }
            MotionEvent.ACTION_HOVER_MOVE -> {
                if (!hoverInside) {
                    hoverX = ev.x
                    hoverY = ev.y
                    hoverAt = ev.eventTime
                    hoverMoved = false
                    hoverInside = true
                } else if (!hoverMoved &&
                    (kotlin.math.abs(ev.x - hoverX) > slop || kotlin.math.abs(ev.y - hoverY) > slop)
                ) {
                    hoverMoved = true
                }
                // 触摸浏览还开着（读屏没被暂停）时，左右滑会被读屏当成字符/词导航自己处理，
                // 这里再按滑动触发手势就会“滑一下动两个光标、播两遍”。所以悬停模式下不识别滑动，
                // 只识别点按（单击/双击）；滑动交给读屏导航。触摸浏览被暂停后走 handleTouch，手势照常。
                return true
            }
            MotionEvent.ACTION_HOVER_EXIT -> {
                if (!hoverInside) return false
                val wasFired = hoverFired
                val moved = hoverMoved ||
                    kotlin.math.abs(ev.x - hoverX) > tapSlop ||
                    kotlin.math.abs(ev.y - hoverY) > tapSlop
                val insideAtExit = ev.y <= height
                val at = ev.eventTime
                hoverInside = false
                hoverFired = false
                hoverMoved = false
                if (!wasFired && !moved && insideAtExit && at - hoverAt <= 500L) {
                    if (isCandidateGestureActive()) onCandSingleTap(hoverX, hoverY, at)
                    else onSingleTap(hoverX, hoverY, at)
                }
            }
            else -> return false
        }
        return true
    }

    // ---------------- 执行 ----------------

    /** 执行一个手势：先震一下表示认到了，动作没做成再震两下并说明 */
    fun fire(slot: Int, how: String, double: Boolean = false) = fireSlot(slot, how, double)

    /** 手势区现在的矩形（屏幕坐标），给穿透区域用 */
    fun screenRect(): Rect? = try {
        if (!isShown || width <= 0 || height <= 0) null
        else {
            val loc = IntArray(2)
            getLocationOnScreen(loc)
            Rect(loc[0], loc[1], loc[0] + width, loc[1] + height)
        }
    } catch (_: Throwable) {
        null
    }

    companion object {
        /** 最近一次执行手势的时间 */
        @Volatile
        var lastAt = 0L
            private set

        /** 当前是否应进入候选专用手势模式（有候选、非选择态、非英文键盘非联想态） */
        fun isCandidateGestureActive(): Boolean {
            if (!Config.b("fsCandidateFirst")) return false
            if (!Candidates.hasCandidates()) return false
            if (!Candidates.isAssociative && Candidates.isEnglishBoard()) return false
            if (EditActions.stillSelectingNow()) return false
            return true
        }

        /**
         * 执行一个手势槽位。上半屏由手势层调用，键盘区的双指手势（全屏触摸层）也调这里，
         * 两条路执行的动作、播报、震动完全一致。
         *
         * [double] 是双击（单指双击、双指双击）：做成了放 double_tap 那个音，
         * 其余手势做成放 gesture 那个音，做不成都放“做不了”的 complete 音。
         */
        fun fireSlot(slot: Int, how: String, double: Boolean = false) {
            if (!FullscreenMode.wanted || !FullscreenMode.active) return
            // 刚执行过“上一个/下一个剪贴板”：
            // - 紧接着单指双击 → 直接把刚获取的那条剪贴板粘贴到编辑框；
            // - 紧接着再次切换剪贴板 → 保留待粘贴状态继续切换；
            // - 其他任意手势 → 自动退出待粘贴状态，走正常手势流程。
            if (ClipboardNav.hasPending()) {
                val slotAction = GestureMap.actionOf(slot)
                if (slot == ConfigSpec.G_SINGLE_DOUBLE_TAP || slot == ConfigSpec.G_CAND_DOUBLE_TAP) {
                    if (Config.b("fsHaptic")) Haptic.tick()
                    val ok = ClipboardNav.pastePending()
                    if (ok) Sound.play("double") else Sound.play("boundary")
                    lastAt = SystemClock.uptimeMillis()
                    return
                }
                if (slotAction != ConfigSpec.ACT_PREV_CLIPBOARD && slotAction != ConfigSpec.ACT_NEXT_CLIPBOARD) {
                    ClipboardNav.clearPending()
                }
            }
            // 刚执行过“上一个/下一个常用语”：
            // - 紧接着单指双击 → 直接把刚获取的那条常用语上屏到编辑框；
            // - 紧接着再次切换常用语 → 保留待上屏状态继续切换；
            // - 其他任意手势 → 自动退出待上屏状态，走正常手势流程。
            if (PhraseNav.hasPending()) {
                val slotAction = GestureMap.actionOf(slot)
                if (slot == ConfigSpec.G_SINGLE_DOUBLE_TAP || slot == ConfigSpec.G_CAND_DOUBLE_TAP) {
                    if (Config.b("fsHaptic")) Haptic.tick()
                    val ok = PhraseNav.commitPending()
                    if (ok) Sound.play("double") else Sound.play("boundary")
                    lastAt = SystemClock.uptimeMillis()
                    return
                }
                if (slotAction != ConfigSpec.ACT_PREV_PHRASE && slotAction != ConfigSpec.ACT_NEXT_PHRASE) {
                    PhraseNav.clearPending()
                }
            }
            val action = GestureMap.actionOf(slot)
            if (action == ConfigSpec.ACT_NONE) {
                if (slot in ConfigSpec.CANDIDATE_SLOTS) return
                if (Config.b("fsHaptic")) Haptic.tick()
                Sound.play("boundary")
                Speaker.speak("${GestureMap.slotName(slot)}没有设置动作")
                return
            }
            if (Config.b("fsHaptic")) Haptic.tick()
            L.i("全屏手势（$how）：${GestureMap.slotName(slot)} → ${GestureMap.actionName(action)}")
            // 关掉“执行手势后朗读结果”：动作自己的播报（“已删除”“行尾”）临时吞掉，
            // 但做不成时下面会取消静音，照样把原因读出来。
            // 切换编辑菜单本身就是“读出来”的动作，关掉也不能把它吞掉，
            // 否则上下滑切选项完全没声，用户不知道切到哪一项了
            val navOption = action == ConfigSpec.ACT_PREV_OPTION ||
                action == ConfigSpec.ACT_NEXT_OPTION || action == ConfigSpec.ACT_RUN_OPTION
            val effectiveAction = if (action == ConfigSpec.ACT_RUN_OPTION) EditOptions.currentAction else action
            val readOnlyAction = effectiveAction == ConfigSpec.ACT_READ_EDITOR ||
                effectiveAction == ConfigSpec.ACT_READ_LINE ||
                effectiveAction == ConfigSpec.ACT_READ_ALL ||
                effectiveAction == ConfigSpec.ACT_READ_SELECTION ||
                effectiveAction == ConfigSpec.ACT_CHAR_COUNT ||
                effectiveAction == ConfigSpec.ACT_HINT ||
                effectiveAction == ConfigSpec.ACT_PREV_CLIPBOARD ||
                effectiveAction == ConfigSpec.ACT_NEXT_CLIPBOARD ||
                effectiveAction == ConfigSpec.ACT_PREV_PHRASE ||
                effectiveAction == ConfigSpec.ACT_NEXT_PHRASE
            if (effectiveAction == ConfigSpec.ACT_COMMIT ||
                effectiveAction == ConfigSpec.ACT_CLEAR_CANDIDATE ||
                effectiveAction == ConfigSpec.ACT_TOGGLE_SINGLE_CANDIDATE
            ) {
                GestureMap.run(action)
                lastAt = SystemClock.uptimeMillis()
                return
            }
            if (!Config.b("fsSpeakAction") && !navOption && !readOnlyAction) Speaker.mute(500)
            val ok = try {
                GestureMap.run(action)
            } catch (t: Throwable) {
                L.hookError("GestureLayer.fire", t)
                false
            }
            val ownFeedback = EditActions.consumeOwnFeedback() || PhraseNav.consumeOwnFeedback()
            if (!ok) {
                Sound.play("boundary")
                Speaker.unmute()
                if (Config.b("fsHaptic")) Haptic.tick(2)
                Speaker.speak(if (navOption && EditOptions.size == 0) "没有可用的编辑菜单项" else GestureMap.failHint(effectiveAction ?: action))
            } else if (effectiveAction == ConfigSpec.ACT_SEND || effectiveAction == ConfigSpec.ACT_SEND_AND_HIDE) {
                // 发送请求已排队，核对结果后由 KeyboardOps 播报并播放反馈音。
            } else if (ownFeedback) {
                // 动作已自行播放失败/延后核验反馈，外层不再补响成功音
            } else if (effectiveAction == ConfigSpec.ACT_VOICE && KeyboardOps.isVoiceActive()) {
                // 启动语音由 Voice.onStart() 播放用户设置的“语音开始”提示声，不发双击/手势声以免覆盖
            } else if (double) {
                Sound.play("double")
            } else {
                Sound.play("gesture")
            }
            lastAt = SystemClock.uptimeMillis()
        }

        /** 当前手势映射，写日志和设置页状态用 */
        fun describeMap(): String = ConfigSpec.GESTURE_SLOTS.joinToString("，") { (slot, name) ->
            "$name=${GestureMap.actionName(GestureMap.actionOf(slot))}"
        }
    }
}
