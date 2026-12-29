package io.github.doubaoa11y.hook

/**
 * 切换上半屏模式门控纯逻辑（复合版段3，自我方 fork SwitchFlipPolicy
 * 移植小改）：整行切换芯片点按走 FullscreenMode.toggleScreenMode
 * （上半屏始终↔仅候选），录音中/模块面板开时拒绝并播报一句短话。
 * 我方原有「超级联想开拒绝」一档在上游无对应信号（候选联想态在
 * 仅候选模式下常开，照搬会把切换常拒），复合版丢弃该档。
 * 拒绝优先级：录音 > 模块面板。
 */
object SwitchFlipPolicy {

    sealed class Decision {
        object Allow : Decision()
        data class Refuse(val reason: String, val refusalText: String) : Decision()
    }

    fun decide(recording: Boolean, modulePanelOpen: Boolean): Decision = when {
        recording -> Decision.Refuse("recording", "录音结束后再切换")
        modulePanelOpen -> Decision.Refuse("modulePanel", "先关闭面板")
        else -> Decision.Allow
    }
}
