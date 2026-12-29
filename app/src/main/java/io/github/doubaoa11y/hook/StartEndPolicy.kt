package io.github.doubaoa11y.hook

/**
 * 「开头结尾」合并项判定（ours.7，照我方旧模块 TextNavPolicy.jumpStartOrEnd）。
 * 光标已在全文结尾→跳开头，否则→跳结尾；播报「开头/结尾，共N个字」，
 * 快照不完整（totalLen 不可信）退裸词。执行走 setSelection 直改选区，
 * 不发 Ctrl+Home/End 按键（聊天编辑框不认，恒落结尾——ours.6 真机病根）。
 */
object StartEndPolicy {
    data class Result(val target: Int, val announce: String)

    fun decide(caret: Int, totalLen: Int, complete: Boolean = true): Result {
        val atEnd = caret >= totalLen
        val base = if (atEnd) "开头" else "结尾"
        return Result(
            target = if (atEnd) 0 else totalLen,
            announce = if (complete) "$base，共${totalLen}个字" else base,
        )
    }
}
