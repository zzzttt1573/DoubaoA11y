package io.github.doubaoa11y

/**
 * 连续闪退自动熔断安全模式（纯状态机，脱离 Android/Xposed 依赖，便于 JVM 全分支测试）。
 *
 * 规则：
 * 1. 模块版本变化（升级/覆盖安装新版）时自动重置历史计数并退出安全模式；
 * 2. 60 秒内连续 3 次启动均未能活到健康确认（ImeService 存活 5 秒），第 4 次启动自动进入安全模式；
 * 3. 进入安全模式后保持开启，直到用户点击“退出安全模式重试”或升级到新模块版本；
 * 4. 正常启动存活 5 秒后将失败计数清零，超过 60 秒的偶发重启也会自动衰减清零，避免误触发。
 */
object BootGuardPolicy {
    const val WINDOW_MS = 60_000L
    const val FAIL_THRESHOLD = 3

    data class State(
        val moduleVersion: Int,
        val fails: Int,
        val lastStartMs: Long,
        val safeMode: Boolean,
        val reason: String = "",
    )

    data class Decision(
        val next: State,
        val enterSafeMode: Boolean,
    )

    @JvmStatic
    fun onMainProcessStart(prev: State?, moduleVersion: Int, nowMs: Long): Decision {
        if (prev == null || prev.moduleVersion != moduleVersion) {
            return Decision(
                next = State(moduleVersion, fails = 1, lastStartMs = nowMs, safeMode = false, reason = ""),
                enterSafeMode = false,
            )
        }
        if (prev.safeMode) {
            return Decision(
                next = prev.copy(lastStartMs = nowMs),
                enterSafeMode = true,
            )
        }
        val elapsed = nowMs - prev.lastStartMs
        val recentFails = if (elapsed in 0L..WINDOW_MS) prev.fails.coerceAtLeast(0) else 0
        if (recentFails >= FAIL_THRESHOLD) {
            val reason = "60秒内连续${recentFails}次启动未完成"
            return Decision(
                next = State(moduleVersion, fails = recentFails, lastStartMs = nowMs, safeMode = true, reason = reason),
                enterSafeMode = true,
            )
        }
        return Decision(
            next = State(moduleVersion, fails = recentFails + 1, lastStartMs = nowMs, safeMode = false, reason = ""),
            enterSafeMode = false,
        )
    }

    @JvmStatic
    fun isSubProcessSafeMode(prev: State?, moduleVersion: Int): Boolean =
        prev != null && prev.moduleVersion == moduleVersion && prev.safeMode

    @JvmStatic
    fun onHealthy(prev: State?, moduleVersion: Int, nowMs: Long): State {
        if (prev != null && prev.moduleVersion == moduleVersion && prev.safeMode) {
            return prev
        }
        return State(moduleVersion, fails = 0, lastStartMs = nowMs, safeMode = false, reason = "")
    }

    @JvmStatic
    fun onExitSafeMode(moduleVersion: Int, nowMs: Long): State =
        State(moduleVersion, fails = 0, lastStartMs = nowMs, safeMode = false, reason = "")

    @JvmStatic
    fun encode(state: State): String = buildString {
        append("moduleVersion=").append(state.moduleVersion).append('\n')
        append("fails=").append(state.fails).append('\n')
        append("lastStartMs=").append(state.lastStartMs).append('\n')
        append("safeMode=").append(state.safeMode).append('\n')
        append("reason=").append(state.reason.replace('\n', ' ').replace('\r', ' ')).append('\n')
    }

    @JvmStatic
    fun decode(text: String?): State? {
        if (text.isNullOrBlank()) return null
        var ver: Int? = null
        var fails = 0
        var lastMs = 0L
        var safe = false
        var reason = ""
        for (rawLine in text.lineSequence()) {
            val idx = rawLine.indexOf('=')
            if (idx <= 0) continue
            val k = rawLine.substring(0, idx).trim()
            val v = rawLine.substring(idx + 1).trim()
            when (k) {
                "moduleVersion" -> ver = v.toIntOrNull()
                "fails" -> fails = v.toIntOrNull()?.coerceAtLeast(0) ?: 0
                "lastStartMs" -> lastMs = v.toLongOrNull() ?: 0L
                "safeMode" -> safe = v.equals("true", ignoreCase = true)
                "reason" -> reason = v
            }
        }
        val moduleVersion = ver ?: return null
        return State(moduleVersion, fails, lastMs, safe, reason)
    }
}
