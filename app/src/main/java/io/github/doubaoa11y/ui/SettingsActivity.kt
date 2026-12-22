package io.github.doubaoa11y.ui

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import io.github.doubaoa11y.patch.ApkPatcher
import io.github.doubaoa11y.SettingsProvider
import io.github.doubaoa11y.ModuleRuntime
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import io.github.doubaoa11y.ConfigSpec
import io.github.doubaoa11y.ConfigSpec.Group
import io.github.doubaoa11y.LayoutPreset
import io.github.doubaoa11y.LayoutPresetSession
import io.github.doubaoa11y.ModuleOpenSession
import io.github.doubaoa11y.SponsorPromptPolicy

/**
 * 模块设置页。首页放状态、更新和几个入口，每个入口是单独一页（同一个 Activity，用 page 区分）。
 * 改动后立即通过广播发给豆包输入法进程；输入法进程要运行着（弹出过一次键盘）才能收到。
 */
class SettingsActivity : Activity() {
    companion object {
        private val layoutSession = LayoutPresetSession()
        private val openSession = ModuleOpenSession()
        const val EXTRA_PAGE = "page"
        const val HOME = "home"
        const val INPUT = "input"
        const val HWKEYS = "hwkeys"
        const val CANDIDATE = "candidate"
        const val STATE = "state"
        const val SOUND = "sound"
        const val SOUND_IMPORT = "sound_import"
        const val GESTURE = "gesture"
        const val GESTURE_SINGLE = "gesture_single"
        const val GESTURE_DOUBLE = "gesture_double"
        const val GESTURE_CANDIDATE = "gesture_candidate"
        const val GESTURE_COMPOUND = "gesture_compound"
        const val GESTURE_DRAG = "gesture_drag"
        const val EDITOPTS = "editopts"
        const val SENTENCE_SYMBOLS = "sentence_symbols"
        const val WORDS = "words"
        const val WORDS_IMPORT = "words_import"
        const val BACKUP = "backup"
        const val BACKUP_RESTORE = "backup_restore"
        const val SPONSOR = "sponsor"
        const val ADVANCED = "advanced"
        const val CHANGELOG = "changelog"
        const val PATCH_WIZARD = "patch"
        internal const val STALE_RUNTIME_SOURCE = "staleRuntimeSource"

        const val AUTHOR = "乐天知命故不忧"
        const val QQ_GROUP = "1135031490"
        const val GITHUB = "https://github.com/zzzttt1573/DoubaoA11y"

        /** 设置页自己保存的自定义解释词（和广播里的格式一样） */
        const val PREF_WORDS = ConfigSpec.EXTRA_CUSTOM_WORDS
        const val LOG_SINCE = "runLogSince"
    }

    lateinit var prefs: SharedPreferences
        private set
    private var status: TextView? = null
    private var fixButton: Button? = null
    var pad = 0
        private set
    private var page = HOME
    val currentPage: String get() = page
    private var pausedOnce = false
    private var resumed = false
    private val layoutPreset: LayoutPresetDialog = LayoutPresetDialog(this, layoutSession) {
        if (resumed && page == HOME) sponsorPrompt.tryShow()
    }
    private val sponsorPrompt: SponsorPromptDialog = SponsorPromptDialog(this, openSession) {
        statusDialog?.isShowing == true || layoutPreset.isBusyOrShown()
    }
    private var statusDialog: Dialog? = null
    private var dismissedAbnormalText: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        ConfigSpec.migrateInput(prefs)
        ConfigSpec.migrateGestureDefaults(prefs)
        ConfigSpec.migrateEditOptions(prefs)
        autoOffLog()
        AppStorage.ensureDirsIfPermitted(this)
        pad = (16 * resources.displayMetrics.density).toInt()
        page = intent.getStringExtra(EXTRA_PAGE)?.takeUnless { it == "voice" } ?: HOME
        if (page == HOME) {
            runCatching { if (!Shortcut.shown(this)) Shortcut.setShown(this, true) }
        }
        build()
        if (page == HOME) {
            Disclaimer.showIfNeeded(this) { send(ConfigSpec.CMD_STATUS) }
        }
    }

    override fun onPause() {
        resumed = false
        layoutPreset.invalidate()
        sponsorPrompt.invalidate()
        pausedOnce = true
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && resumed && page == HOME) {
            layoutPreset.onFocus()
            sponsorPrompt.tryShow()
        }
    }

    override fun onStart() {
        super.onStart()
        layoutSession.startPage()
        if (openSession.startPage()) {
            val next = prefs.getInt(SponsorPromptPolicy.PREF_OPEN_COUNT, 0) + 1
            prefs.edit().putInt(SponsorPromptPolicy.PREF_OPEN_COUNT, next).apply()
            if (prefs.getBoolean("runLog", false)) {
                android.util.Log.i("DoubaoA11y", "打开模块统计：打开次数=$next，活跃天数=${prefs.getInt(SponsorPromptPolicy.PREF_ACTIVE_DAYS, 0)}")
            }
        }
    }

    override fun onStop() {
        layoutSession.stopPage(isChangingConfigurations)
        openSession.stopPage(isChangingConfigurations)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        AppStorage.onResume(this)
        PatchWizardPage.onResume(this)
        if (pausedOnce && page in setOf(CANDIDATE, WORDS, STATE, SOUND, BACKUP)) {
            build()
        }
        // 使用须知还没同意时先不查状态，免得读屏读状态盖过须知
        if (page == HOME && Disclaimer.agreed(this)) {
            dismissedAbnormalText = null
            send(ConfigSpec.CMD_STATUS)
        }
    }

    override fun onDestroy() {
        dismissStatusDialog()
        layoutPreset.detach()
        sponsorPrompt.detach()
        statusProbes.begin()
        Updater.detach(this)
        AppStorage.detach(this)
        PatchWizardPage.detach(this)
        WordTransfer.detach(this)
        SettingsBackup.detach(this)
        super.onDestroy()
    }

    /** “记录日志”开了 1 小时就关掉（豆包那边也会自己关，这里同步，免得打开设置页又把它打开） */
    private fun autoOffLog() {
        if (!prefs.getBoolean("runLog", false)) return
        val since = prefs.getLong(LOG_SINCE, 0L)
        if (since == 0L) prefs.edit().putLong(LOG_SINCE, System.currentTimeMillis()).apply()
        else if (System.currentTimeMillis() - since > 60 * 60 * 1000L) prefs.edit().putBoolean("runLog", false).apply()
    }

    fun titleOf(p: String) = when (p) {
        INPUT -> "输入方式"
        HWKEYS -> "硬件键盘快捷键"
        CANDIDATE -> "候选与朗读"
        STATE -> "提示与震动"
        SOUND -> "自定义音效"
        SOUND_IMPORT -> "导入音频"
        GESTURE -> "上半屏手势"
        GESTURE_SINGLE -> "单指手势"
        GESTURE_DOUBLE -> "双指手势"
        GESTURE_CANDIDATE -> "候选手势"
        GESTURE_COMPOUND -> "折线手势"
        GESTURE_DRAG -> "拖动手势"
        EDITOPTS -> "自定义编辑菜单"
        SENTENCE_SYMBOLS -> "自定义分隔符号"
        WORDS -> "自定义解释词"
        WORDS_IMPORT -> "导入解释词"
        BACKUP -> "备份与恢复"
        BACKUP_RESTORE -> "恢复备份"
        SPONSOR -> "赞赏与贡献"
        ADVANCED -> "高级"
        CHANGELOG -> "更新日志"
        PATCH_WIZARD -> "注入无障碍模块"
        else -> "豆包输入法无障碍模块"
    }

    private fun build() {
        title = titleOf(page)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        root.addView(heading(titleOf(page), 22f))
        when (page) {
            HOME -> home(root)
            INPUT -> {
                addGroup(root, Group.INPUT)
                root.addView(note("可切换抬手输入与标准输入"))
                root.addView(heading("延迟调整"))
                addKeys(root, "deleteHoldMs")
                root.addView(note("删除键停留可连续删除"))
                addKeys(root, "spaceHoldMs")
                root.addView(note("空格键停留可开始语音输入"))
                addKeys(root, "enterHoldMs")
                root.addView(note("回车键短按发送，长按换行（需打开回车发送）"))
                addKeys(root, "symbolScroll", "symbolScrollMs")
                root.addView(note("开启符号区域停留翻页后，在数字、九键左侧符号区首尾停留可上下翻页，在符号键盘底部首尾停留可左右翻页"))
                root.addView(heading("快速输入"))
                addGroup(root, Group.FAST)
                root.addView(heading("按键更改"))
                val scheme = choice(ConfigSpec.intItems.first { it.key == "shuangpinScheme" })
                val remap = switch(ConfigSpec.items.first { it.key == "shuangpinRemap" }) { scheme.isEnabled = it }
                scheme.isEnabled = remap.isChecked
                root.addView(remap, matchWidth())
                root.addView(scheme, matchWidth())
                root.addView(note(ConfigSpec.SHUANGPIN_HINT))
                root.addView(heading("硬件键盘"))
                root.addView(entry(HWKEYS))
            }
            HWKEYS -> {
                root.addView(note("读屏开启且软键盘弹出时，实体键盘的字母、数字、空格、删除、回车去点屏幕键盘上的同名键。" +
                    "功能键、方向键、Insert 和 Shift 组合可以设单击和长按两个动作；字母数字标点是正常输入，不开放。" +
                    "长按动作为“语音输入”时，按住开始说话、松手上屏。"))
                val configured = ConfigSpec.HW_KEY_SLOTS.filter { s ->
                    prefs.getInt(s.key, s.default) != ConfigSpec.ACT_NONE ||
                    prefs.getInt(ConfigSpec.longKey(s.key), ConfigSpec.ACT_NONE) != ConfigSpec.ACT_NONE
                }
                root.addView(heading("已设置的键（${configured.size}）"))
                if (configured.isEmpty()) root.addView(note("还没有快捷键。点下面的“添加快捷键”开始。"))
                for (s in configured) root.addView(hwSlotRow(s), matchWidth())
                root.addView(button("添加快捷键") { hwLearnDialog() })
                root.addView(choice(ConfigSpec.intItems.first { it.key == "hwLongPressMs" }))
                root.addView(button("全部恢复默认") {
                    AlertDialog.Builder(this)
                        .setTitle("恢复默认")
                        .setMessage("确定要把所有硬件键盘快捷键恢复为默认动作吗？")
                        .setPositiveButton("恢复") { _, _ ->
                            val e = prefs.edit()
                            for (s in ConfigSpec.HW_KEY_SLOTS) {
                                e.putInt(s.key, s.default)
                                e.putInt(ConfigSpec.longKey(s.key), ConfigSpec.ACT_NONE)
                            }
                            e.apply()
                            send(null)
                            rebuild()
                            toast("快捷键已恢复默认")
                        }
                        .setNegativeButton("取消", null)
                        .show()
                })
            }
            CANDIDATE -> {
                addKeys(root, "charExplain", "explainMaxLen", "candidateNavMode")
                addKeys(root, "quietQuickDigits", "digitSpeakDelayMs", "suppressRepeatKeySpeak", "speakVoiceCommit")
                root.addView(heading(titleOf(WORDS)))
                root.addView(entry(WORDS))
            }
            WORDS -> {
                WordsPage(this).fill(root)
                setContentView(root)
                return
            }
            STATE -> {
                root.addView(heading("键盘状态提示"))
                addKeys(root, "announceMode", "announceOnShow", "announceHide", "voiceZoneHint")
                root.addView(heading("音效"))
                SoundPage.fill(this, root)
                root.addView(heading("震动"))
                addGroup(root, Group.VIBRATE)
                root.addView(note("提示：豆包原生震动与声音请在豆包输入法app内调整"))
            }
            SOUND -> SoundPage.manage(this, root)
            SOUND_IMPORT -> SoundPage.fillImportList(this, root)
            GESTURE -> GesturePage.fill(this, root)
            GESTURE_SINGLE -> GesturePage.fillSingle(this, root)
            GESTURE_DOUBLE -> GesturePage.fillDouble(this, root)
            GESTURE_CANDIDATE -> GesturePage.fillCandidate(this, root)
            GESTURE_COMPOUND -> GesturePage.fillCompound(this, root)
            GESTURE_DRAG -> GesturePage.fillDrag(this, root)
            EDITOPTS -> EditOptsPage.fill(this, root)
            SENTENCE_SYMBOLS -> GesturePage.fillSentenceSymbols(this, root)
            WORDS_IMPORT -> WordTransfer.fillImportList(this, root)
            BACKUP -> SettingsBackup.fill(this, root)
            BACKUP_RESTORE -> SettingsBackup.fillRestoreList(this, root)
            SPONSOR -> SponsorPage.fill(this, root)
            ADVANCED -> advanced(root)
            CHANGELOG -> ChangelogPage.fill(this, root)
            PATCH_WIZARD -> PatchWizardPage.fill(this, root)
        }
        setContentView(ScrollView(this).apply { addView(root) })
    }

    // ---------------- 首页 ----------------

    private fun home(root: LinearLayout) {
        val st = TextView(this).apply {
            text = HomeStatusPolicy.QUERYING
            isFocusable = true
            setPadding(0, pad / 2, 0, pad / 2)
        }
        status = st
        root.addView(st)
        val fix = button("") {}
        fix.visibility = View.GONE
        fixButton = fix
        root.addView(fix)
        root.addView(button("刷新模块状态") {
            dismissedAbnormalText = null
            send(ConfigSpec.CMD_STATUS)
        })

        val progress = info("").apply { visibility = View.GONE }
        root.addView(progress)
        root.addView(button("检查更新") { Updater.check(this, progress) })
        root.addView(heading("设置"))
        for (p in listOf(INPUT, GESTURE, CANDIDATE, STATE, BACKUP, SPONSOR, ADVANCED)) root.addView(entry(p))

        root.addView(heading("关于"))
        root.addView(info("作者：$AUTHOR"))
        root.addView(info("QQ群：$QQ_GROUP"))
        root.addView(button("访问我的github仓库地址") { open(GITHUB) })
    }

    /** 首页状态下面的解决按钮：仅检测到模块异常、版本不匹配或读屏未开时出现 */
    private fun showFix(label: String, onClick: () -> Unit) {
        val b = fixButton ?: return
        b.text = label
        b.setOnClickListener { onClick() }
        b.visibility = View.VISIBLE
    }

    private fun hideFix() {
        fixButton?.apply {
            visibility = View.GONE
            text = ""
            setOnClickListener(null)
        }
    }

    internal data class StatusReceipt(val kind: HomeStatusPolicy.ReceiptKind, val message: String = "",
                                      val extras: Bundle? = null, val freshForLayout: Boolean = false) {
        fun forPolicy() = HomeStatusPolicy.Receipt(
            kind, message, (extras?.get("moduleVersion") as? Int)?.takeIf { it >= 0 },
            ModuleRuntime.fromWire(extras?.getString(ModuleRuntime.EXTRA)), extras?.get("active") as? Boolean
        )
    }

    private val statusProbes = StatusProbeQueue<StatusReceipt>()

    private fun refreshStatus(request: StatusProbeQueue.Request<StatusReceipt>) {
        val app = applicationContext
        Thread {
            val probe = runCatching { ApkPatcher.inspect(app) }.getOrElse(ApkPatcher::unknown)
            runOnUiThread {
                val next = statusProbes.finish()
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (next != null) refreshStatus(next)
                else if (resumed && statusProbes.isCurrent(request.id)) renderStatus(request.receipt, probe)
            }
        }.start()
    }

    private fun renderStatus(receipt: StatusReceipt, installed: ApkPatcher.DoubaoStatus) {
        val incomingDates = receipt.extras?.getString(SponsorPromptPolicy.EXTRA_ACTIVE_DATES)
        if (!incomingDates.isNullOrBlank()) {
            val existingCsv = prefs.getString(SponsorPromptPolicy.PREF_USAGE_DATES, "").orEmpty()
            val existingTotal = prefs.getInt(SponsorPromptPolicy.PREF_ACTIVE_DAYS, 0)
            val merged = SponsorPromptPolicy.mergeDates(existingCsv, existingTotal, incomingDates)
            if (merged.csv != existingCsv || merged.totalDays != existingTotal) {
                prefs.edit()
                    .putString(SponsorPromptPolicy.PREF_USAGE_DATES, merged.csv)
                    .putInt(SponsorPromptPolicy.PREF_ACTIVE_DAYS, merged.totalDays)
                    .apply()
            }
        }
        if (prefs.getBoolean("runLog", false)) {
            android.util.Log.i(
                "DoubaoA11y",
                "首页使用统计：活跃天数=${prefs.getInt(SponsorPromptPolicy.PREF_ACTIVE_DAYS, 0)}（日期=${prefs.getString(SponsorPromptPolicy.PREF_USAGE_DATES, "")}），" +
                    "打开次数=${prefs.getInt(SponsorPromptPolicy.PREF_OPEN_COUNT, 0)}，" +
                    "已提示天数=${prefs.getInt(SponsorPromptPolicy.PREF_LAST_DAY_MILESTONE, 0)}，" +
                    "已提示次数=${prefs.getInt(SponsorPromptPolicy.PREF_LAST_OPEN_MILESTONE, 0)}，" +
                    "不再提示=${prefs.getBoolean(SponsorPromptPolicy.PREF_NEVER, false)}"
            )
        }
        val decision = HomeStatusPolicy.decide(installed, receipt.forPolicy(), prefs.getBoolean("moduleOn", true))
        status?.text = decision.text
        status?.announceForAccessibility(decision.text)
        val action = decision.action
        if (action == null || action == HomeStatusPolicy.Action.RETRY) hideFix()
        else showFix(action.label) { performStatusAction(decision) }
        val runtime = receipt.forPolicy()
        val normalRunning = runtime.kind == HomeStatusPolicy.ReceiptKind.SUCCESS &&
            decision.warning == null && decision.action == null &&
            runtime.version == ConfigSpec.MODULE_VERSION_CODE &&
            (runtime.active == true || !prefs.getBoolean("moduleOn", true))
        if (normalRunning) {
            dismissedAbnormalText = null
            dismissStatusDialog()
            Updater.afterUpdate(this, decision) { performStatusAction(decision) }
            if (decision.conclusive && runtime.active == true && receipt.freshForLayout) {
                layoutPreset.connected(installed.versionCode)
            }
            sponsorPrompt.onNormalHome()
        } else {
            sponsorPrompt.invalidate()
            if (decision.conclusive) prefs.edit().putInt("lastVersionCode", ConfigSpec.MODULE_VERSION_CODE).apply()
            if (dismissedAbnormalText != decision.text && !Updater.showing(this) && Disclaimer.agreed(this)) {
                showAbnormalStatusDialog(decision)
            }
        }
    }

    private fun dismissStatusDialog() {
        runCatching { statusDialog?.dismiss() }
        statusDialog = null
    }

    private fun showAbnormalStatusDialog(decision: HomeStatusPolicy.Decision) {
        if (isFinishing || isDestroyed || !resumed || page != HOME) return
        dismissStatusDialog()
        val d = Dialog(this, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad * 2, pad * 3, pad * 2, pad * 2)
        }
        val titleText = if (decision.warning != null) "模块版本不一致" else "模块尚未正常运行"
        box.addView(TextView(this).apply {
            text = titleText
            textSize = 22f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            isFocusable = true
            setPadding(0, 0, 0, pad)
            if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        })
        box.addView(TextView(this).apply {
            text = decision.text
            textSize = 17f
            isFocusable = true
            setPadding(0, 0, 0, pad * 2)
        })
        val action = decision.action
        if (action != null) {
            box.addView(button(action.label) {
                dismissedAbnormalText = decision.text
                dismissStatusDialog()
                performStatusAction(decision)
            })
        }
        if (action == null || action != HomeStatusPolicy.Action.RETRY) {
            box.addView(button("重新检测") {
                dismissedAbnormalText = null
                dismissStatusDialog()
                send(ConfigSpec.CMD_STATUS)
            })
        }
        box.addView(button("返回首页") {
            dismissedAbnormalText = decision.text
            dismissStatusDialog()
        })
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(box)
        }
        d.setContentView(scroll)
        d.setCancelable(true)
        d.setOnCancelListener {
            dismissedAbnormalText = decision.text
            if (statusDialog === d) statusDialog = null
        }
        d.setOnDismissListener {
            if (statusDialog === d) statusDialog = null
        }
        statusDialog = d
        d.show()
    }

    private fun performStatusAction(decision: HomeStatusPolicy.Decision) {
        when (decision.action) {
            HomeStatusPolicy.Action.WIZARD, HomeStatusPolicy.Action.INJECT, HomeStatusPolicy.Action.EXTERNAL_GUIDE ->
                startActivity(Intent(this, SettingsActivity::class.java).putExtra(EXTRA_PAGE, PATCH_WIZARD)
                    .putExtra(STALE_RUNTIME_SOURCE, decision.staleRuntimeSource))
            HomeStatusPolicy.Action.FORCE_STOP -> Updater.openDoubaoInfo(this)
            HomeStatusPolicy.Action.ACCESSIBILITY -> runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            HomeStatusPolicy.Action.RETRY -> send(ConfigSpec.CMD_STATUS)
            null -> Unit
        }
    }

    // ---------------- 高级 ----------------

    private fun advanced(root: LinearLayout) {
        root.addView(entry(CHANGELOG))
        addGroup(root, Group.MAIN)
        root.addView(entry(PATCH_WIZARD))

        root.addView(heading("问题反馈"))
        root.addView(note("日志保存目录：${AppStorage.displayDir(AppStorage.DIR_LOGS)}\n遇到问题时：1. 打开“记录日志”；2. 回去重现一次问题；3. 回到这里点“复制日志”粘贴发给作者，日志很长就点“保存日志文件”，把保存好的文件发给作者。"))
        addGroup(root, Group.LOG)
        root.addView(button("复制日志") { send(ConfigSpec.CMD_LOG_COPY) })
        root.addView(button("保存日志文件") { AppStorage.ensurePermission(this) { saveLogToStorage() } })
        root.addView(button("清空日志") { send(ConfigSpec.CMD_LOG_CLEAR) })

        root.addView(heading("调试选项"))
        val debug = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val toggle = button("显示调试选项") {}
        toggle.setOnClickListener {
            val show = debug.visibility != View.VISIBLE
            debug.visibility = if (show) View.VISIBLE else View.GONE
            toggle.text = if (show) "隐藏调试选项" else "显示调试选项"
        }
        root.addView(toggle)
        debug.addView(note("提示：平时用不到，这些开关只在排查问题时打开"))
        addGroup(debug, Group.DEBUG)
        debug.addView(button("立即输出键位表和控件树到日志") { send(ConfigSpec.CMD_DUMP) })
        root.addView(debug)

        root.addView(heading("恢复默认"))
        root.addView(button("全部恢复默认") {
            AlertDialog.Builder(this)
                .setTitle("恢复默认")
                .setMessage("确定要把全部设置恢复默认吗？自定义解释词和已导入音频文件保留。")
                .setPositiveButton("确定") { _, _ ->
                    runCatching { Shortcut.setShown(this, true) }
                    val e = prefs.edit()
                    for (item in ConfigSpec.items) e.remove(item.key)
                    for (item in ConfigSpec.intItems) e.remove(item.key)
                    for (item in ConfigSpec.strItems) if (item.key != "soundNames") e.remove(item.key)
                    e.apply()
                    build()
                    send(ConfigSpec.CMD_RESET)
                    Toast.makeText(this, "已恢复默认", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("取消", null)
                .show()
        })
    }

    private fun saveLogToStorage() {
        val token = NativeBackupUi.randomToken()
        val progress = AlertDialog.Builder(this)
            .setTitle("正在保存日志")
            .setMessage("正在从豆包输入法导出日志文件…")
            .setCancelable(false)
            .create()
        progress.show()
        NativeBackupUi.sendNativeBroadcast(
            a = this,
            cmd = ConfigSpec.CMD_LOG_SAVE,
            token = token,
            includeClipboard = false,
        ) { ok, msg ->
            if (!ok) {
                io.github.doubaoa11y.SettingsProvider.cleanupXfer(this, token)
                runCatching { progress.dismiss() }
                if (!isFinishing && !isDestroyed) {
                    AlertDialog.Builder(this)
                        .setTitle("保存日志失败")
                        .setMessage(msg)
                        .setPositiveButton("知道了", null)
                        .show()
                }
                return@sendNativeBroadcast
            }
            Thread({
                val outcome = runCatching {
                    val src = io.github.doubaoa11y.SettingsProvider.xferFile(this, token)
                    check(src != null && src.isFile) { "未收到日志文件" }
                    val dest = AppStorage.uniqueFile(AppStorage.logsDir(), "豆包无障碍日志_${AppStorage.timestamp()}", "txt")
                    java.io.FileInputStream(src).use { input ->
                        java.io.FileOutputStream(dest).use { out ->
                            input.copyTo(out, 32 * 1024)
                            out.flush()
                        }
                    }
                    dest
                }
                io.github.doubaoa11y.SettingsProvider.cleanupXfer(this, token)
                runOnUiThread {
                    runCatching { progress.dismiss() }
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    outcome.fold(
                        onSuccess = { dest ->
                            val extra = if (msg.isNotBlank() && msg != "操作已完成") "\n$msg" else ""
                            AlertDialog.Builder(this)
                                .setTitle("日志已保存")
                                .setMessage("已保存到：${AppStorage.displayPath(dest)}$extra")
                                .setPositiveButton("知道了", null)
                                .show()
                        },
                        onFailure = { t ->
                            AlertDialog.Builder(this)
                                .setTitle("保存日志失败")
                                .setMessage(t.message ?: "无法写入日志文件")
                                .setPositiveButton("知道了", null)
                                .show()
                        },
                    )
                }
            }, "SaveLogFile").start()
        }
    }

    // ---------------- 控件 ----------------

    /** 把一组的开关和选择项按定义顺序加进去：开关在前（下面一行是提示），选择项在后 */
    private fun addGroup(parent: LinearLayout, g: Group) {
        for (item in ConfigSpec.items) if (item.group == g) {
            parent.addView(switch(item), matchWidth())
            if (item.hint.isNotEmpty()) parent.addView(note(item.hint))
        }
        for (item in ConfigSpec.intItems) if (item.group == g) parent.addView(choice(item), matchWidth())
    }

    /** 按给定顺序加开关或选择项（开关的提示跟在下面） */
    fun addKeys(parent: LinearLayout, vararg keys: String) {
        for (k in keys) {
            val b = ConfigSpec.items.firstOrNull { it.key == k }
            if (b != null) {
                parent.addView(switch(b), matchWidth())
                if (b.hint.isNotEmpty()) parent.addView(note(b.hint))
            } else {
                ConfigSpec.intItems.firstOrNull { it.key == k }?.let { parent.addView(choice(it), matchWidth()) }
            }
        }
    }

    private fun switch(item: ConfigSpec.Item, onChange: ((Boolean) -> Unit)? = null) = Switch(this).apply {
        text = item.label
        isChecked = prefs.getBoolean(item.key, item.default)
        setPadding(0, pad / 2, 0, pad / 2)
        setOnCheckedChangeListener { _, checked ->
            val e = prefs.edit().putBoolean(item.key, checked)
            if (item.key == "runLog" && checked) e.putLong(LOG_SINCE, System.currentTimeMillis())
            e.apply()
            onChange?.invoke(checked)
            send(null)
        }
    }

    /** 列表里的一行：“F2 单击：语音输入，长按：未指定” */
    private fun hwSlotRow(s: ConfigSpec.HwKeySlot): View {
        val b = Button(this)
        fun name(v: Int) = ConfigSpec.actionName(v)
        fun label(): String {
            val c = prefs.getInt(s.key, s.default)
            val l = prefs.getInt(ConfigSpec.longKey(s.key), ConfigSpec.ACT_NONE)
            val parts = ArrayList<String>()
            if (c != ConfigSpec.ACT_NONE) parts.add("单击：${name(c)}")
            if (l != ConfigSpec.ACT_NONE) parts.add("长按：${name(l)}")
            return "${s.label}，${parts.joinToString("，")}"
        }
        b.text = label()
        b.isAllCaps = false
        b.setOnClickListener {
            val items = arrayOf("替换单击功能", "替换长按功能", "删除这个键")
            AlertDialog.Builder(this)
                .setTitle("${s.label}：${label().substringAfter("，")}")
                .setItems(items) { _, which ->
                    when (which) {
                        0 -> hwPickAction(s, false)
                        1 -> hwPickAction(s, true)
                        2 -> AlertDialog.Builder(this)
                            .setMessage("删除 ${s.label} 的单击和长按？")
                            .setPositiveButton("删除") { _, _ ->
                                prefs.edit().putInt(s.key, ConfigSpec.ACT_NONE).putInt(ConfigSpec.longKey(s.key), ConfigSpec.ACT_NONE).apply()
                                send(null)
                                rebuild()
                            }
                            .setNegativeButton("取消", null)
                            .show()
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }
        return b
    }
    /** 弹出动作单选；长按位不含语音以外的全部动作，单击位不含语音 */
    private fun hwPickAction(s: ConfigSpec.HwKeySlot, long: Boolean) {
        val opts = if (long) ConfigSpec.HW_LONG_ACTIONS else ConfigSpec.HW_CLICK_ACTIONS
        val key = if (long) ConfigSpec.longKey(s.key) else s.key
        val cur = prefs.getInt(key, ConfigSpec.ACT_NONE).let { v -> if (opts.none { it.first == v }) ConfigSpec.ACT_NONE else v }
        val idx = opts.indexOfFirst { it.first == cur }.let { if (it < 0) 0 else it }
        AlertDialog.Builder(this)
            .setTitle("${s.label} ${if (long) "长按" else "单击"}：选择功能")
            .setSingleChoiceItems(opts.map { it.second }.toTypedArray(), idx) { d, which ->
                prefs.edit().putInt(key, opts[which].first).apply()
                d.dismiss()
                send(null)
                rebuild()
            }
            .setNegativeButton("取消", null)
            .show()
    }
    /** 按键学习：弹窗等用户按一个键，合法就问单击\/长按，不合法就说原因继续等 */
    private fun hwLearnDialog() {
        val tv = android.widget.TextView(this).apply {
            text = "请按下要设为快捷键的键。可以按住 Shift 再按。\n字母、数字、标点不能当快捷键。"
            textSize = 18f
            setPadding(48, 32, 48, 32)
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("添加快捷键")
            .setView(tv)
            .setNegativeButton("取消", null)
            .create()
        dlg.setOnKeyListener { _, code, event ->
            if (event.action != android.view.KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            if (code == android.view.KeyEvent.KEYCODE_ESCAPE || code == android.view.KeyEvent.KEYCODE_BACK) return@setOnKeyListener false
            val shift = event.isShiftPressed
            val slot = ConfigSpec.hwKeySlot(code, shift)
            if (slot == null) {
                val why = when {
                    code in android.view.KeyEvent.KEYCODE_A..android.view.KeyEvent.KEYCODE_Z && !shift -> "字母是正常输入，不能当快捷键。按住 Shift 再按可以。"
                    code in android.view.KeyEvent.KEYCODE_0..android.view.KeyEvent.KEYCODE_9 && !shift -> "数字是正常输入，不能当快捷键。"
                    shift -> "Shift+这个键不在可绑定范围内。可用：F1-F12、Q 到 P。"
                    else -> "这个键不能当快捷键。可用：F1-F12、方向键、Insert、Esc。"
                }
                tv.text = "${why}\n请重新按。"
                toast(why)
                true
            } else {
                dlg.dismiss()
                hwAskClickOrLong(slot)
                true
            }
        }
        dlg.show()
    }
    /** 键合法：问单击还是长按 */
    private fun hwAskClickOrLong(slot: ConfigSpec.HwKeySlot) {
        AlertDialog.Builder(this)
            .setTitle("${slot.label}：设为哪种效果")
            .setItems(arrayOf("单击", "长按")) { _, which ->
                hwPickAction(slot, which == 1)
            }
            .setNegativeButton("取消", null)
            .show()
    }
    /** 选择项：按钮显示当前值，点一下弹出单选框 */
    private fun choice(item: ConfigSpec.IntItem): View {
        val b = Button(this)
        fun label(): String {
            val cur = prefs.getInt(item.key, item.default)
            val name = item.options.firstOrNull { it.first == cur }?.second
                ?: item.options.first { it.first == item.default }.second
            return "${item.label}：$name"
        }
        b.text = label()
        b.isAllCaps = false
        b.setOnClickListener {
            val cur = prefs.getInt(item.key, item.default)
            val idx = item.options.indexOfFirst { it.first == cur }.let { if (it < 0) item.options.indexOfFirst { o -> o.first == item.default } else it }
            AlertDialog.Builder(this)
                .setTitle(item.label)
                .setSingleChoiceItems(item.options.map { it.second }.toTypedArray(), idx) { d, which ->
                    prefs.edit().putInt(item.key, item.options[which].first).apply()
                    b.text = label()
                    d.dismiss()
                    send(null)
                }
                .setNegativeButton("取消", null)
                .show()
        }
        return b
    }

    /** 与候选解释词相同的列表格式（ListView + TextView 列表项），支持点击与长按 */
    fun addList(
        parent: LinearLayout,
        items: List<String>,
        descriptions: List<String>? = null,
        onClick: (Int) -> Unit,
        onLongClick: ((Int) -> Boolean)? = null,
    ): android.widget.ListView {
        val list = object : android.widget.ListView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val expandSpec = MeasureSpec.makeMeasureSpec(Int.MAX_VALUE shr 2, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, expandSpec)
            }
        }
        list.isFocusable = false
        list.adapter = object : android.widget.BaseAdapter() {
            override fun getCount() = items.size
            override fun getItem(position: Int) = items[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val tv = (convertView as? TextView) ?: TextView(this@SettingsActivity).apply {
                    textSize = 18f
                    setPadding(pad / 2, pad / 2, pad / 2, pad / 2)
                }
                tv.text = items[position]
                tv.contentDescription = descriptions?.getOrNull(position)
                return tv
            }
        }
        list.setOnItemClickListener { _, _, pos, _ -> onClick(pos) }
        if (onLongClick != null) {
            list.setOnItemLongClickListener { _, _, pos, _ -> onLongClick(pos) }
        }
        parent.addView(list, matchWidth())
        return list
    }

    /** 进入另一页的按钮 */
    private fun entry(p: String) = button(titleOf(p)) {
        startActivity(Intent(this, SettingsActivity::class.java).putExtra(EXTRA_PAGE, p))
    }

    fun open(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Throwable) {
        }
    }

    private fun matchWidth() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    fun heading(t: String, size: Float = 18f) = TextView(this).apply {
        text = t
        textSize = size
        isFocusable = true
        setPadding(0, pad, 0, pad / 4)
        if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
    }

    fun note(t: String) = TextView(this).apply {
        text = t
        setPadding(0, 0, 0, pad / 2)
    }

    private fun info(t: String) = TextView(this).apply {
        text = t
        isFocusable = true
        setPadding(0, pad / 4, 0, pad / 4)
    }

    fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    fun rebuild() = build()
    fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    fun addKeysNoHint(root: LinearLayout, vararg keys: String) = addKeys(root, *keys)
    fun editOptions(): List<Int> = ConfigSpec.parseEditOptions(prefs.getString(ConfigSpec.EDIT_OPTIONS_KEY, ""))
    fun saveEditOptions(ids: List<Int>) {
        prefs.edit().putString(ConfigSpec.EDIT_OPTIONS_KEY, ConfigSpec.encodeEditOptions(ids)).apply()
        send(null)
    }
    fun restoreGestureDefaults() {
        val e = prefs.edit()
        for ((slot, _) in ConfigSpec.GESTURE_SLOTS) e.putInt(ConfigSpec.gestureKey(slot), ConfigSpec.gestureDefault(slot))
        for (key in listOf("upperGestureOn", "upperGestureMode", "fsDrag", "fsAssociateCandidate", "fsHaptic", "fsSpeakAction", "fsSpeakChar", "fsCandidateFirst")) e.remove(key)
        e.remove("fsDragMs").remove("sentenceSymbols").remove(ConfigSpec.EDIT_OPTIONS_KEY).apply()
        send(null); build()
    }
    fun textField(root: LinearLayout, label: String, key: String, hint: String) {
        root.addView(button(label) {
            val input = android.widget.EditText(this).apply { setText(prefs.getString(key, "")); this.hint = hint }
            AlertDialog.Builder(this).setTitle(label).setView(input).setPositiveButton("保存") { _, _ ->
                prefs.edit().putString(key, input.text.toString().take(16000)).apply(); send(null); build()
            }.setNegativeButton("取消", null).show()
        })
    }

    @Deprecated("系统文件选择器结果")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (AppStorage.onActivityResult(this, requestCode)) return
        if (WordTransfer.onResult(this, requestCode, resultCode, data?.data)) return
        if (SoundPage.onResult(this, requestCode, resultCode, data?.data)) return
        SettingsBackup.onResult(this, requestCode, resultCode, data?.data)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        AppStorage.onPermissionResult(this, requestCode)
    }

    /** 把全部设置值（和可选命令）发给豆包进程；用有序广播拿回执 */
    fun send(cmd: String?) = sendCommand(cmd, null)

    internal fun queryStatus(callback: (StatusReceipt) -> Unit) = sendCommand(ConfigSpec.CMD_STATUS, callback)

    private fun sendCommand(cmd: String?, callback: ((StatusReceipt) -> Unit)?) {
        val homeQuery = status != null && cmd == ConfigSpec.CMD_STATUS
        val sequence = if (homeQuery) statusProbes.begin() else 0L
        val layoutDeadline = android.os.SystemClock.elapsedRealtime() + LayoutPreset.TIMEOUT
        if (homeQuery) {
            layoutPreset.invalidate()
            sponsorPrompt.invalidate()
            hideFix()
            status?.text = HomeStatusPolicy.QUERYING
        }
        fun deliver(receipt: StatusReceipt) {
            if (isFinishing || isDestroyed) return
            when {
                callback != null -> callback(receipt)
                homeQuery -> statusProbes.receive(sequence, receipt)?.let(::refreshStatus)
                receipt.kind == HomeStatusPolicy.ReceiptKind.SEND_FAILED -> toast("发送失败：${receipt.message}")
                receipt.kind == HomeStatusPolicy.ReceiptKind.NO_REPLY -> toast("豆包尚未响应。请在模块首页刷新状态，查看安装和启用指引。")
                cmd != null -> AlertDialog.Builder(this).setMessage(receipt.message).setPositiveButton("知道了", null).show()
            }
        }

        try {
            if (!prefs.getBoolean("moduleOn", true) || !prefs.getBoolean("soundOn", false)) io.github.doubaoa11y.SoundEngine.stop()
            val intent = Intent(ConfigSpec.ACTION_CONFIG).setPackage(ConfigSpec.TARGET_PACKAGE)
            intent.clipData = android.content.ClipData.newRawUri("config", io.github.doubaoa11y.SettingsProvider.URI)
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            for (item in ConfigSpec.items) intent.putExtra(item.key, prefs.getBoolean(item.key, item.default))
            for (item in ConfigSpec.intItems) intent.putExtra(item.key, prefs.getInt(item.key, item.default))
            for (item in ConfigSpec.strItems) intent.putExtra(item.key, prefs.getString(item.key, item.default) ?: item.default)
            val words = prefs.getString(PREF_WORDS, "").orEmpty()
            if (words.length > WordTransferFormat.MAX_CHARS) {
                deliver(StatusReceipt(HomeStatusPolicy.ReceiptKind.SEND_FAILED, "自定义解释词超过容量，请调整后同步"))
                return
            }
            intent.putExtra(ConfigSpec.EXTRA_CUSTOM_WORDS, words)
            if (cmd != null) intent.putExtra(ConfigSpec.EXTRA_CMD, cmd)
            val requestId = SettingsProvider.recordRequest(intent, prefs)
            applicationContext.sendOrderedBroadcast(intent, null, object : BroadcastReceiver() {
                override fun onReceive(context: Context, i: Intent) {
                    val extras = getResultExtras(false)
                    if (resultCode != RESULT_OK) {
                        deliver(StatusReceipt(HomeStatusPolicy.ReceiptKind.NO_REPLY, extras = extras))
                        return
                    }
                    if (extras != null) {
                        if (extras.getLong(SettingsProvider.REQUEST_ID, requestId) != requestId) {
                            deliver(StatusReceipt(HomeStatusPolicy.ReceiptKind.SEND_FAILED, "豆包回执序号不匹配，请刷新重试", extras))
                            return
                        }
                        SettingsProvider.applyReceipt(prefs, requestId, extras)
                    }
                    val message = when (cmd) {
                        ConfigSpec.CMD_DUMP -> "已输出键位表。${resultData.orEmpty()}"
                        ConfigSpec.CMD_RESET -> "已恢复默认。${resultData.orEmpty()}"
                        else -> resultData.orEmpty()
                    }
                    val fresh = homeQuery && extras?.getLong(SettingsProvider.REQUEST_ID, -1) == requestId &&
                        android.os.SystemClock.elapsedRealtime() < layoutDeadline
                    deliver(StatusReceipt(HomeStatusPolicy.ReceiptKind.SUCCESS, message, extras, fresh))
                }
            }, null, RESULT_CANCELED, null, null)
        } catch (t: Throwable) {
            deliver(StatusReceipt(HomeStatusPolicy.ReceiptKind.SEND_FAILED, t.message ?: t.javaClass.simpleName))
        }
    }
}
