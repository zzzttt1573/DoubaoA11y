package io.github.doubaoa11y.hook
// 复合版段3：自我方 fork（foundation/fullscreen）整行工具栏移植，纯逻辑未改语义。

/**
 * 抬手触发去重纯逻辑（0.7.52，病根 B 补齐）。
 *
 * 悬停路（explore EXIT 的 performClick）与触摸路（UP 的 performClick）
 * 是两条流，同一动作只触发一次：同一芯片在窗口期内已触发过，第二次
 * 跳过；不同芯片、或窗口期外，正常放行。窗口默认 300ms（一次双击的
 * 两拍约 100–300ms 内，挡双击误触两次；有意连点两次抬手触发须隔
 * 300ms 以上，听播报的节奏足够）。只算放行与否，不碰 View、不触发。
 * 调用方传当前时间（生产用 SystemClock.uptimeMillis，测试传假时间）。
 */
class ToolbarTriggerGuard(private val windowMs: Long = 300L) {

    private var lastKey: Any? = null
    private var lastTimeMs: Long = Long.MIN_VALUE

    /**
     * 同一芯片在窗口期内已触发过→false（跳过）；否则记账并放行（true）。
     * key 用芯片 View 本体（同一对象才算同一颗；标签相同不算）。
     */
    fun tryTrigger(key: Any, nowMs: Long): Boolean {
        if (isDuplicate(key, nowMs)) return false
        lastKey = key
        lastTimeMs = nowMs
        return true
    }

    /**
     * 去重预检（0.7.53）：只查不记——同一芯片在窗口期内已触发过→true，
     * 否则 false。挂起前预检用：查过不算触发过，执行时仍须 tryTrigger
     * 再查一次（触摸路可能在挂起期间先触发同一颗）。
     */
    fun isDuplicate(key: Any, nowMs: Long): Boolean {
        return key == lastKey && nowMs - lastTimeMs < windowMs
    }

    /** 清记忆（新开一局用；生产一般不用调）。 */
    fun reset() {
        lastKey = null
        lastTimeMs = Long.MIN_VALUE
    }
}
