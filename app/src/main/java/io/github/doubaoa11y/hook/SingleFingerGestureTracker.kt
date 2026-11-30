package io.github.doubaoa11y.hook

import android.view.MotionEvent
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * 单指轨迹纯几何识别器（预分配数组零 GC）：
 * - 折线/往返在 ACTION_UP 基于完整轨迹统一裁决，彻底消除顶部 U 型圆弧在 MOVE 中途被误判为侧向折线的问题；
 * - 往返手势从首段主轴极值真实点 P(x,y) 测量，直角折线从进入转弯区的锚点 K(x,y) 测量，并用末段趋势消解 35°–55° 灰区；
 * - 拖移手势首步与 fsDragMs 重复间隔解耦，校验直线度、无拐弯证据及最近 110ms 实时推进，停住绝不误触。
 */
internal class SingleFingerGestureTracker {
    sealed class UpResult {
        data class Compound(val firstDir: Int, val secondDir: Int) : UpResult()
        data class Straight(val dir: Int) : UpResult()
        object AmbiguousTurn : UpResult()
        object None : UpResult()
    }

    private val maxPts = 128
    private val xs = FloatArray(maxPts)
    private val ys = FloatArray(maxPts)
    private val ts = LongArray(maxPts)
    private var count = 0

    private var density = 1f
    private var slop = 16f
    private var turnSlop = 22f

    var firstDir: Int = GestureMap.DIR_NONE
        private set
    private var firstCrossX = 0f
    private var firstCrossY = 0f
    private var firstCrossAt = 0L
    private var crossArcLen = 0f
    private var arcLen = 0f

    private var peakIdx = 0
    private var peakProj = 0f
    private var turnIdx = -1
    var hasTurnEvidence = false
        private set
    var dragBlocked = false
        private set

    private var lastRawX = 0f
    private var lastRawY = 0f
    private var lastRawAt = 0L

    fun reset() {
        count = 0
        firstDir = GestureMap.DIR_NONE
        firstCrossAt = 0L
        crossArcLen = 0f
        arcLen = 0f
        peakIdx = 0
        peakProj = 0f
        turnIdx = -1
        hasTurnEvidence = false
        dragBlocked = false
    }

    fun onDown(x: Float, y: Float, time: Long, slopPx: Float, turnSlopPx: Float, densityVal: Float) {
        reset()
        density = densityVal.coerceAtLeast(1f)
        slop = slopPx
        turnSlop = turnSlopPx
        xs[0] = x
        ys[0] = y
        ts[0] = time
        count = 1
        lastRawX = x
        lastRawY = y
        lastRawAt = time
    }

    /** 按时间顺序吸收 MotionEvent 的历史样本与当前点 */
    fun onMove(ev: MotionEvent) {
        if (count <= 0) return
        val h = ev.historySize
        for (i in 0 until h) {
            addSample(ev.getHistoricalX(0, i), ev.getHistoricalY(0, i), ev.getHistoricalEventTime(i))
        }
        addSample(ev.x, ev.y, ev.eventTime)
    }

    private fun addSample(x: Float, y: Float, time: Long) {
        lastRawX = x
        lastRawY = y
        lastRawAt = time

        val prevX = xs[count - 1]
        val prevY = ys[count - 1]
        val step = hypot(x - prevX, y - prevY)
        val minStep = 3.5f * density
        if (step >= minStep) {
            if (count >= maxPts) compact()
            xs[count] = x
            ys[count] = y
            ts[count] = time
            count++
            arcLen += step
        }

        if (firstDir == GestureMap.DIR_NONE) {
            val dx = x - xs[0]
            val dy = y - ys[0]
            val dir = GestureMap.directionOf(dx, dy, slop)
            if (dir != GestureMap.DIR_NONE) {
                firstDir = dir
                firstCrossX = x
                firstCrossY = y
                firstCrossAt = time
                crossArcLen = arcLen
                peakIdx = count - 1
                peakProj = projAlong(dx, dy, dir)
            }
            return
        }

        val proj = projAlong(x - xs[0], y - ys[0], firstDir)
        if (proj > peakProj) {
            peakProj = proj
            peakIdx = count - 1
        }

        if (!hasTurnEvidence) {
            val pullback = peakProj - proj
            if (pullback >= 8f * density) {
                hasTurnEvidence = true
                dragBlocked = true
                turnIdx = peakIdx
            } else {
                val winStart = findBackIndex(10f * density)
                if (winStart < count - 1) {
                    val ldx = xs[count - 1] - xs[winStart]
                    val ldy = ys[count - 1] - ys[winStart]
                    val lDist = hypot(ldx, ldy)
                    if (lDist >= 10f * density) {
                        val lProj = projAlong(ldx, ldy, firstDir)
                        // 局部弦相对首向偏离 >= 40° (cos 40° ≈ 0.766)
                        if (lProj < lDist * 0.766f) {
                            hasTurnEvidence = true
                            dragBlocked = true
                            turnIdx = winStart
                        }
                    }
                }
            }
        }
    }

    /** 是否满足进入拖移首步的条件（首步等待与 fsDragMs 重复间隔解耦，且要求最近 110ms 内有实时推进） */
    fun canEnterDrag(nowTime: Long, hasCompound: Boolean): Boolean {
        if (firstDir == GestureMap.DIR_NONE || dragBlocked || hasTurnEvidence) return false
        val enterGap = if (hasCompound) 380L else 230L
        if (nowTime - firstCrossAt < enterGap) return false
        val fwd = projAlong(lastRawX - firstCrossX, lastRawY - firstCrossY, firstDir)
        val minFwd = maxOf(20f * density, 1.25f * slop)
        if (fwd < minFwd) return false
        val chord = hypot(lastRawX - firstCrossX, lastRawY - firstCrossY)
        val segArc = arcLen - crossArcLen
        if (segArc > 1f && chord / segArc < 0.88f) return false
        // 防停住误触：最近 110ms 内必须仍有 >= 3dp 的同向净推进
        var recentIdx = count - 1
        while (recentIdx > 0 && nowTime - ts[recentIdx - 1] <= 110L) {
            recentIdx--
        }
        val recentFwd = projAlong(lastRawX - xs[recentIdx], lastRawY - ys[recentIdx], firstDir)
        return recentFwd >= 3f * density
    }

    /** 抬手时基于完整轨迹裁决：折线/往返、普通直线滑动，或明确转弯但存在歧义 */
    fun classifyOnUp(upX: Float, upY: Float, upTime: Long): UpResult {
        if (count <= 0) return UpResult.None
        addSample(upX, upY, upTime)
        if (firstDir == GestureMap.DIR_NONE) return UpResult.None

        // 末段趋势弦（取末尾 ~14dp 弧长）
        val tailStart = findBackIndex(14f * density)
        val tailDx = upX - xs[tailStart]
        val tailDy = upY - ys[tailStart]
        val tailLen = hypot(tailDx, tailDy)

        val candidates = intArrayOf(
            GestureMap.DIR_LEFT, GestureMap.DIR_RIGHT, GestureMap.DIR_UP, GestureMap.DIR_DOWN,
        )
        var bestDir = GestureMap.DIR_NONE
        var bestTier = Int.MAX_VALUE // 0=清晰命中, 1=灰区靠末段趋势命中
        var bestScore = Float.MAX_VALUE
        var tiedAtTop = false

        for (cand in candidates) {
            if (cand == firstDir) continue
            val opposite = GestureMap.isOppositeDir(firstDir, cand)
            // 往返从首段真实峰点 P 量；直角从进入转弯区起点 K 量（兼容平顶和微上扬直角）
            val anchorIdx = if (opposite || turnIdx < 0) peakIdx else turnIdx
            val dx = upX - xs[anchorIdx]
            val dy = upY - ys[anchorIdx]
            val d = projAlong(dx, dy, cand)
            if (d < turnSlop) continue
            val c = abs(projPerp(dx, dy, cand))
            val deg = (atan2(c.toDouble(), d.toDouble()) * 180.0 / Math.PI).toFloat()

            val tailProj = projAlong(tailDx, tailDy, cand)
            val tailPerp = abs(projPerp(tailDx, tailDy, cand))
            val tailDeg = if (tailLen >= 4f * density) {
                (atan2(tailPerp.toDouble(), tailProj.toDouble()) * 180.0 / Math.PI).toFloat()
            } else 90f

            val tier = when {
                deg <= 35f && (tailLen < 8f * density || tailDeg <= 65f) -> 0
                deg <= 55f && tailProj >= 10f * density && tailDeg <= 28f -> 1
                else -> -1
            }
            if (tier < 0) continue

            val score = if (tier == 0) deg else tailDeg + 40f
            if (tier < bestTier || (tier == bestTier && score < bestScore - 3f)) {
                bestTier = tier
                bestScore = score
                bestDir = cand
                tiedAtTop = false
            } else if (tier == bestTier && abs(score - bestScore) <= 3f) {
                tiedAtTop = true
            }
        }

        if (bestDir != GestureMap.DIR_NONE && !tiedAtTop) {
            return UpResult.Compound(firstDir, bestDir)
        }
        if (tiedAtTop) return UpResult.AmbiguousTurn

        if (hasTurnEvidence) {
            val totalDx = upX - xs[0]
            val totalDy = upY - ys[0]
            val totalChord = hypot(totalDx, totalDy)
            val totalFwd = projAlong(totalDx, totalDy, firstDir)
            // 仅轻微漂移、整体仍直时回落普通滑动；明显拐弯但未达到有效折线则消费掉，不误发普通上滑
            return if (totalFwd >= slop && (arcLen <= 1f || totalChord / arcLen >= 0.88f)) {
                UpResult.Straight(firstDir)
            } else {
                UpResult.AmbiguousTurn
            }
        }
        return UpResult.Straight(firstDir)
    }

    private fun findBackIndex(targetDist: Float): Int {
        var acc = 0f
        var i = count - 1
        while (i > 0 && acc < targetDist) {
            acc += hypot(xs[i] - xs[i - 1], ys[i] - ys[i - 1])
            i--
        }
        return i
    }

    private fun compact() {
        val keepTail = 16
        val limit = count - keepTail
        if (limit <= 4) return
        var dst = 1
        var newPeak = peakIdx
        var newTurn = turnIdx
        for (src in 1 until limit) {
            val keep = (src % 2 == 0) || src == peakIdx || src == turnIdx
            if (keep) {
                xs[dst] = xs[src]
                ys[dst] = ys[src]
                ts[dst] = ts[src]
                if (src == peakIdx) newPeak = dst
                if (src == turnIdx) newTurn = dst
                dst++
            }
        }
        for (src in limit until count) {
            xs[dst] = xs[src]
            ys[dst] = ys[src]
            ts[dst] = ts[src]
            if (src == peakIdx) newPeak = dst
            if (src == turnIdx) newTurn = dst
            dst++
        }
        peakIdx = newPeak.coerceIn(0, dst - 1)
        turnIdx = if (turnIdx >= 0) newTurn.coerceIn(0, dst - 1) else -1
        count = dst
    }

    private fun projAlong(dx: Float, dy: Float, dir: Int): Float = when (dir) {
        GestureMap.DIR_RIGHT -> dx
        GestureMap.DIR_LEFT -> -dx
        GestureMap.DIR_DOWN -> dy
        GestureMap.DIR_UP -> -dy
        else -> 0f
    }

    private fun projPerp(dx: Float, dy: Float, dir: Int): Float = when (dir) {
        GestureMap.DIR_RIGHT, GestureMap.DIR_LEFT -> dy
        GestureMap.DIR_DOWN, GestureMap.DIR_UP -> dx
        else -> 0f
    }
}
