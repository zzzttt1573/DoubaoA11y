package io.github.doubaoa11y.hook

/**
 * 语音撤销补提时点（ours.11 定罪）：ours.8 把补提挂在 AudioRecord.stop
 * 后 500ms，终稿/智能整理此时多半还没落字，快照拍到旧文本；落字又
 * 未必触发 onUpdateSelection，于是语音句永远不进撤销账。旧模块挂在
 * AsrFinalSpeak.onVoiceFinal（定稿落定）后 500ms。复合版等价点：
 * speakFinal 定稿落定、缓冲 flush 写回、停录后 commit 确认写入。
 */
object VoiceUndoCapturePolicy {
    enum class Event { FINAL_SETTLED, BUFFER_FLUSHED, COMMIT_WRITTEN }

    fun shouldCapture(event: Event, recording: Boolean): Boolean = when (event) {
        Event.FINAL_SETTLED, Event.BUFFER_FLUSHED -> true
        Event.COMMIT_WRITTEN -> !recording
    }
}
