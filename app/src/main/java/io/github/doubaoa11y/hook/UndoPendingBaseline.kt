package io.github.doubaoa11y.hook

/**
 * reset 后首快照的基线裁决（0.7.40 语音首句修，纯逻辑）：
 * UndoRecorder 含 Handler 跑不了单测，决策抽到这里，
 * 记录侧只做薄接线（保存／取用）。
 *
 * 病根（zkcp 日志＋代码实证）：reset() 把基线置 null，首个快照
 * 只立基线、不发历史通知——语音那句话第一次进快照正好撞上基线
 * 重建，被当成“本来就有的字”吞了、没进栈。修法：reset 时保留
 * 旧基线，首快照到达时若还是同一编辑框，就拿保留的旧基线作 old
 * 走一次历史记账；换了编辑框则丢弃，仍只立基线。
 *
 * 同框判定（双信号，任一说“不同”即算换框，安全方向）：
 * ① onStartInputView 的 restarting——框架语义：同一输入目标
 * 重启输入时为真，换目标时为假；② EditorInfo 身份（包名＋
 * fieldId＋fieldName＋inputType）与上一次相同。两路同时错才
 * 会误判同框，残余风险见报告 C 类。
 * 键盘收起不换编辑框：乐观保留（下一次换输入框时再裁决；换框
 * 的 reset 会丢弃保留、清栈——无跨框幻影 diff）。
 */
class PendingBaseline {

    /** reset 前保留的旧基线快照（文本＋组词区＋截断旗） */
    data class Old(
        val text: String,
        val compStart: Int,
        val compEnd: Int,
        val truncated: Boolean,
    )

    private var pending: Old? = null
    private var sameEditor: Boolean = false

    /**
     * reset 到达：同框→保留当前基线（当前为空时沿用已保留的——
     * 连续两次 reset 不丢，键盘收起→换输入框正好是这个序列）；
     * 换框→丢弃保留。
     */
    fun onReset(same: Boolean, current: Old?) {
        if (same) {
            if (current != null) pending = current
            sameEditor = true
        } else {
            pending = null
            sameEditor = false
        }
    }

    /**
     * 首快照到达时取一次：同框且有保留才返回旧基线，否则 null；
     * 取后清空（一次性——只补 reset 后那一下，之后走正常基线）。
     */
    fun takeOld(): Old? {
        val old = if (sameEditor) pending else null
        pending = null
        sameEditor = false
        return old
    }

    /**
     * 是否有保留的旧基线（0.7.41 会话立基线守卫）：立基线不得在有
     * 保留时跑——立基线的提取会把保留消费掉（首快照只立基线不记
     * 账），0.7.40 的同框补记就断了。
     */
    fun hasPending(): Boolean = sameEditor && pending != null
}

/**
 * 会话开始主动立基线决策（0.7.41 首句捕获，纯逻辑）：只在总开关
 * 开着、当前无基线、无保留旧基线时立——立基线只是把编辑框当前文
 * 本立为基线（首快照该干的事提前干），本身不记账、不产幻影 diff；
 * 有预存文字时首个编辑仍对预存文本差值，只记新落的字。
 */
fun shouldPrimeBaseline(baselineExists: Boolean, hasPending: Boolean, masterOn: Boolean): Boolean =
    masterOn && !baselineExists && !hasPending

/** 同框裁决（0.7.41 诊断记账用）：same 之外，reason 须指明是哪一路说“不同”——下份日志凭它定罪，不用再猜 */
data class SameEditorVerdict(val same: Boolean, val reason: String)

/** 一次 onStartInputView 的编辑器身份（与上一次比对用） */
data class InputIdentity(
    val packageName: String?,
    val fieldId: Int,
    val fieldName: String?,
    val inputType: Int,
)

/**
 * 编辑器身份跟踪（0.7.40，纯逻辑）：每次 onStartInputView 记一次，
 * 返回是否同一编辑框——restarting 且身份与上一次相同才算同框；
 * 首次会话无上一次可比，一律算换框。0.7.41：reason 指明是哪一路说
 * “不同”（首会话／restarting／包名／fieldId／fieldName／inputType，
 * 第一路不同的胜出），供 日志记账——下份日志凭它定罪 sameEditor。
 */
class InputIdentityTracker {
    private var last: InputIdentity? = null

    fun noteStart(current: InputIdentity, restarting: Boolean): SameEditorVerdict {
        val prev = last
        last = current
        if (prev == null) return SameEditorVerdict(false, "首会话无上一次")
        if (!restarting) return SameEditorVerdict(false, "restarting=false")
        if (prev.packageName != current.packageName) {
            return SameEditorVerdict(false, "包名 ${prev.packageName}→${current.packageName}")
        }
        if (prev.fieldId != current.fieldId) {
            return SameEditorVerdict(false, "fieldId ${prev.fieldId}→${current.fieldId}")
        }
        if (prev.fieldName != current.fieldName) {
            return SameEditorVerdict(false, "fieldName ${prev.fieldName}→${current.fieldName}")
        }
        if (prev.inputType != current.inputType) {
            return SameEditorVerdict(false, "inputType ${prev.inputType}→${current.inputType}")
        }
        return SameEditorVerdict(true, "同框")
    }
}
