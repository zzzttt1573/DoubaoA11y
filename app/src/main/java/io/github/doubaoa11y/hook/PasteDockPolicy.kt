package io.github.doubaoa11y.hook

/**
 * 粘贴成功后编辑轮盘停靠项的纯判定（ours.6）。
 *
 * 病根见 work/composite6-paste-edit-dig.md：checkPaste 成功分支此前只
 * invalidate()，停靠项仍钉在「粘贴」，且粘贴项在空/非空列表里永远存在、
 * 永不自愈，双击会双粘。旧模块 0.7.39 双粘修的语义：粘上真内容且框内
 * 非空才重落位回「跳到开头结尾」（markTyped），框变空的极端情形只刷新
 * 空/非空状态（invalidate），下次浏览时按空框规则落回粘贴。
 */
object PasteDockPolicy {
    enum class Dock { MARK_TYPED, INVALIDATE }

    fun afterPasteSuccess(nowText: String): Dock =
        if (nowText.isNotEmpty()) Dock.MARK_TYPED else Dock.INVALIDATE
}
