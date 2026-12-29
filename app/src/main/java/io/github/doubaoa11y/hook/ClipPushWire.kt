package io.github.doubaoa11y.hook

import android.content.ClipboardManager
import android.content.Context
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * TX4 剪贴板同步接线：IME 进程内监听系统剪贴板变化，每次变化读文本、
 * 开关开且桥连着就经 TX4 推给天坦读屏剪贴板仓储（复制内容进天坦
 * 剪贴板列表）。
 *
 * 来源：我方 fork ClipPushWire 原样移植，两处适配——记账 FocusLog 换
 * 上游 L；fork 恒开无开关，复合版加开关 clipPushTiantan（默认关，
 * 每次回调现读 Config，拨开关即时生效不用重启；模块总开关关也停推）。
 * 监听器恒注册、关时只记账跳过：这样基线/去重状态不因拨开关错位，
 * 开关打开后下一次真实复制照常推。
 *
 * 语义：不管在哪复制的，只要剪贴板变了就推；推时不播报；桥没连
 * （含仅代理连接，见 TatansBridge.sendClipPush）跳过、不攒、不重试。
 *
 * 线程：监听回调只转后台单线程执行器（transact 是同步 binder 调用，
 * 绝不跑主线程）。单线程保序：注册时先投递 prime 任务（读当前内容
 * 作基线），变化回调后到，注册之前已有的内容第一次回调跳过、基线
 * 即消耗（一次性基线，见 prime）。ClipboardManager 在 install 的
 * 调用线程取好存下，后台只读 primaryClip，不在后台 getSystemService。
 * 读剪贴板失败只记账跳过，不崩进程。
 */
object ClipPushWire {

    @Volatile
    private var installed = false

    private val executor: ExecutorService =
        Executors.newSingleThreadExecutor { r -> Thread(r, "ClipPush").apply { isDaemon = true } }

    @Volatile
    private var lastPushed: String? = null

    /**
     * 注册时基线（一次性）：只挡注册时已有的内容一次。第一次监听回调
     * 无论裁决如何即消耗（置 null）；此后相同文本的真实重抄不再被
     * 基线挡（旧写法把基线记进 lastPushed，重启后重抄同一段会被
     * 永久判「与上次相同」跳过——它其实从未推过）。
     */
    @Volatile
    private var baseline: String? = null

    @Volatile
    private var clipboardManager: ClipboardManager? = null

    private val listener = ClipboardManager.OnPrimaryClipChangedListener {
        // 回调只转后台线程，不在这里读剪贴板、不发 TX4。
        executor.execute { onClipChanged() }
    }

    /**
     * IME 进程启动时调一次（ServiceHooks.init，桥与日志就绪后）。
     * 幂等：重复调直接返回。取不到 ClipboardManager 或注册抛异常只
     * 记账，不崩初始化。
     */
    fun install(ctx: Context) {
        if (installed) return
        installed = true
        val cm = try {
            ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        } catch (t: Throwable) {
            L.hookError("ClipPushWire.clipboardManager", t)
            null
        }
        if (cm == null) {
            L.w("剪贴板同步：取不到 ClipboardManager，不接线")
            return
        }
        clipboardManager = cm
        executor.execute { prime(cm) }
        try {
            cm.addPrimaryClipChangedListener(listener)
        } catch (t: Throwable) {
            L.hookError("ClipPushWire.addListener", t)
        }
    }

    /** 基线：注册时当前剪贴板内容只记不推（只推注册之后的变化）；基线不记进 lastPushed（一次性，见字段注释）。 */
    private fun prime(cm: ClipboardManager) {
        baseline = try {
            currentClipText(cm)?.toString()
        } catch (t: Throwable) {
            L.hookError("ClipPushWire.prime", t)
            null
        }
    }

    private fun onClipChanged() {
        val cm = clipboardManager ?: return
        val enabled = Config.b("moduleOn") && Config.b("clipPushTiantan")
        val bridgeBefore = TatansBridge.isConnected
        val text = try {
            currentClipText(cm)
        } catch (t: Throwable) {
            L.hookError("ClipPushWire.readClip", t)
            null
        }
        // 一次性基线：第一次回调即消耗（无论裁决如何），只挡注册时那一次
        val baselineNow = baseline
        baseline = null
        val decision = ClipPushPolicy.decide(enabled, bridgeBefore, text, lastPushed, baselineNow)
        if (decision != ClipPushPolicy.Decision.Push) {
            L.i(
                "[CLIP-PUSH] " + ClipPushPolicy.pushLine(
                    text?.length ?: 0,
                    ClipPushPolicy.skipLabel(decision),
                    bridgeBefore,
                    TatansBridge.isConnected
                ) + if (TatansBridge.viaProxyActive) " viaProxy=true" else ""
            )
            return
        }
        val s = text.toString()
        val outcome = TatansBridge.sendClipPush(s)
        if (outcome is ClipPushPolicy.Outcome.Sent) lastPushed = s
        // [CLIP-PUSH] 行由 sendClipPush 内写。
    }

    /** 只取文本：无 clip／无项／非文本项一律返回 null（跳过）。 */
    private fun currentClipText(cm: ClipboardManager): CharSequence? {
        val clip = try {
            cm.primaryClip
        } catch (t: Throwable) {
            L.hookError("ClipPushWire.primaryClip", t)
            null
        } ?: return null
        if (clip.itemCount == 0) return null
        return clip.getItemAt(0)?.text
    }
}
