package io.github.doubaoa11y.ui

import io.github.doubaoa11y.ConfigSpec
import io.github.doubaoa11y.ModuleRuntime
import io.github.doubaoa11y.patch.ApkPatcher.DoubaoStatus
import io.github.doubaoa11y.patch.ApkPatcher.PatchKind

internal object HomeStatusPolicy {
    private const val HEADER = "当前版本 ${ConfigSpec.MODULE_VERSION_NAME}\n状态："
    const val QUERYING = "${HEADER}正在检测…"

    enum class ReceiptKind { SUCCESS, NO_REPLY, SEND_FAILED }

    data class Receipt @JvmOverloads constructor(
        val kind: ReceiptKind,
        val message: String,
        val version: Int?,
        val runtime: ModuleRuntime?,
        val active: Boolean?,
        val safeMode: Boolean = false
    )

    enum class Action(val label: String) {
        WIZARD("注入无障碍模块"),
        INJECT("一键注入新模块"),
        EXTERNAL_GUIDE("查看重新注入说明"),
        FORCE_STOP("去强行停止豆包输入法"),
        ACCESSIBILITY("打开无障碍设置"),
        COPY_QQ("复制QQ群号"),
        COPY_CRASH_LOG("复制崩溃日志"),
        RETRY("重新检测")
    }

    data class Decision(
        val text: String,
        val action: Action? = null,
        val warning: String? = null,
        val conclusive: Boolean = false,
        val staleRuntimeSource: String? = null,
        val officialA11yBlocked: Boolean = false,
        val safeMode: Boolean = false
    )

    fun decide(apk: DoubaoStatus, receipt: Receipt, moduleOn: Boolean): Decision {
        fun status(message: String, action: Action? = null, conclusive: Boolean = false) =
            Decision(HEADER + message, action, conclusive = conclusive)

        val kind = apk.kind
        if (kind == PatchKind.UNKNOWN) {
            return status("暂时无法检测豆包输入法状态（${apk.failure}），请点下方重新检测。", Action.RETRY)
        }
        if (kind == PatchKind.NOT_INSTALLED) {
            val failure = if (receipt.kind == ReceiptKind.SEND_FAILED) "联系豆包失败（${receipt.message}）。" else ""
            return status("${failure}未安装豆包输入法。请去应用商店安装豆包输入法。", conclusive = true)
        }
        if (ConfigSpec.isOfficialA11yDoubao(apk.versionCode, apk.versionName)) {
            return Decision(
                text = ConfigSpec.officialA11yBlockMessage(apk.versionCode, apk.versionName),
                action = Action.COPY_QQ,
                conclusive = true,
                officialA11yBlocked = true
            )
        }

        val integrated = kind == PatchKind.LOCAL_INTEGRATED || kind == PatchKind.EXTERNAL_INTEGRATED
        val replied = receipt.kind == ReceiptKind.SUCCESS
        val expectedRuntime = when (kind) {
            PatchKind.ORIGINAL -> ModuleRuntime.ROOT
            PatchKind.MANAGER -> ModuleRuntime.MANAGER
            else -> ModuleRuntime.INTEGRATED
        }
        // 老协议没有运行环境字段，此时由已读出的 APK 配置和成功回执共同判断。
        val embeddedMismatch = integrated && !apk.embeddedModuleMatchesCurrent
        if (!embeddedMismatch && replied && receipt.runtime != null && receipt.runtime != expectedRuntime) {
            return status("检测到豆包状态异常，请点下方重新检测。", Action.RETRY)
        }

        val running = receipt.version.takeIf { replied }
        val runningMismatch = running != null && running != ConfigSpec.MODULE_VERSION_CODE
        if (embeddedMismatch || runningMismatch) {
            val (action, guide) = when {
                kind == PatchKind.LOCAL_INTEGRATED -> Action.INJECT to "请点击下方“一键注入新模块”。"
                kind == PatchKind.EXTERNAL_INTEGRATED -> Action.EXTERNAL_GUIDE to
                    "无法直接覆盖更新。请用原来的修补工具重新打包，或者先在“备份与恢复”里备份设置，再卸载豆包、装回官方版后，用本软件重新注入。"
                running != null && running < ConfigSpec.MODULE_VERSION_CODE -> Action.FORCE_STOP to
                    "请点击下方“去强行停止豆包输入法”，再弹出一次豆包键盘即可生效。"
                else -> Action.RETRY to "豆包输入法里运行的模块版本比当前软件更新，请确认已安装最新版后再重新检测。"
            }
            val warning = "注意：豆包输入法里的无障碍模块与当前版本不一致。$guide"
            val detail = when {
                receipt.kind == ReceiptKind.SEND_FAILED -> "豆包安装包里的模块不是最新版，且本次联系豆包失败（${receipt.message}）。"
                !replied -> "需要更新豆包输入法里的无障碍模块。"
                running == null -> "豆包安装包里的模块不是最新版，需要重新注入。"
                embeddedMismatch && !runningMismatch -> "豆包安装包里的模块不是最新版，需要重新注入。"
                else -> "豆包里正在运行旧版模块（$running），当前软件版本为 ${ConfigSpec.MODULE_VERSION_CODE}。"
            }
            val source = apk.sourceIdentity.takeIf { kind == PatchKind.LOCAL_INTEGRATED && !embeddedMismatch && runningMismatch }
            return Decision("$warning\n$HEADER$detail", action, warning, true, source)
        }

        if (receipt.kind == ReceiptKind.SEND_FAILED) {
            return status("联系豆包输入法失败（${receipt.message}），请点下方重新检测。", Action.RETRY)
        }
        if (!replied) return when (kind) {
            PatchKind.ORIGINAL -> status(
                "已安装官方版豆包输入法，请点击下方“注入无障碍模块”。如果你用的是 Root（LSPosed），请先在 LSPosed 里勾选豆包并弹出一次键盘再刷新。",
                Action.WIZARD
            )
            PatchKind.MANAGER -> status("豆包输入法还没响应。请先在 LSPatch 里勾选本模块，再切换并弹出一次豆包键盘，然后回来点刷新。")
            else -> status("模块已经装进豆包输入法了，请先启用并切换到豆包输入法，随便找个输入框弹一次键盘，再回来点刷新。")
        }

        if (running == null) return status("豆包输入法已响应，但没查到模块版本，请点下方重新检测。", Action.RETRY)
        if (receipt.safeMode) {
            return Decision(
                text = "${HEADER}检测到豆包输入法连续闪退，已自动进入防闪退安全模式（当前仅保留日志采集，暂停无障碍接管）。\n\n" +
                    "请点击下方“复制崩溃日志”发送给作者排查；排查后可点击“退出安全模式重试”，再强行停止豆包输入法即可恢复。",
                action = Action.COPY_CRASH_LOG,
                conclusive = true,
                safeMode = true
            )
        }
        val action = Action.ACCESSIBILITY.takeIf { moduleOn && receipt.active == false }
        return status(receipt.message.ifBlank { "模块已生效，版本正常。" }, action, true)
    }
}
