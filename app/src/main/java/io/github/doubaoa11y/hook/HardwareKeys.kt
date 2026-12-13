package io.github.doubaoa11y.hook

import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.InputConnection
import io.github.doubaoa11y.ConfigSpec

/**
 * 硬件键盘：物理键按下时，去点屏幕键盘上同名的键；功能键、方向键走可编辑的快捷键。
 *
 * - 字母、数字、标点、删除、回车、空格：按显示字符找键，走和手指点击相同的 tap()，
 *   候选切换、双拼映射、空格上屏都沿用现有逻辑。
 * - 快捷键槽位见 ConfigSpec.HW_KEY_SLOTS，每个槽位绑一个动作（设置页可改）。
 *   槽位只开放功能键、方向键、Insert 和 Shift 组合，字母数字标点不开放，所以不会抢输入。
 * - 每个槽位有单击和长按两个动作；长按到 hwLongPressMs 毫秒触发，松手未到则跑单击。
 * - 长按动作为“语音输入”：按住 N 毫秒开始录音，松手上屏。
 * - 有拼音候选时：左右键切换候选，上下键吞掉（不走豆包原生，否则会移光标把候选清掉）。
 * 只在读屏开着、软键盘弹出、模块接管键盘时生效；其余情况放行给豆包。
 */
object HardwareKeys {
    private val main = Handler(Looper.getMainLooper())

    /** 生效条件：读屏开、模块开、开关开、接管键盘，且没有面板在编辑、没在录音 */
    private fun enabled(): Boolean = try {
        A11yState.recording && Config.b("moduleOn") && Config.b("hwKeys") && VirtualKeys.enabled &&
            !CustomToolbar.editing() && !EditPanel.isOpen && !StretchPanel.isOpen && !Voice.isRecording()
    } catch (_: Throwable) {
        false
    }

    fun install(cl: ClassLoader) {
        val c = Hooker.findClassQuiet(ServiceHooks.CLS, cl) ?: return
        val i = Int::class.javaPrimitiveType!!
        // getMethod 返回最派生的公开重写，豆包 ImeService 或其父类重写了就钩那个
        val down = c.getMethod("onKeyDown", i, KeyEvent::class.java)
        val up = c.getMethod("onKeyUp", i, KeyEvent::class.java)
        Hooker.hookMember(down, SafeHook("ImeService.onKeyDown", before = { p ->
            if (onKeyDown(p.args[0] as Int, p.args[1] as KeyEvent)) p.result = true
        }))
        Hooker.hookMember(up, SafeHook("ImeService.onKeyUp", before = { p ->
            if (onKeyUp(p.args[1] as KeyEvent)) p.result = true
        }))
        L.i("硬件键盘：已接管物理键（声明类 ${down.declaringClass.simpleName}）")
    }

    fun onKeyDown(code: Int, event: KeyEvent): Boolean {
        try {
            if (!enabled()) return false
            if (event.isAltPressed || event.isMetaPressed || event.isCtrlPressed) return false
            val shift = event.isShiftPressed
            // 先查快捷键槽位（Shift 组合优先于单键）
            ConfigSpec.hwKeySlot(code, shift)?.let { slot ->
                return runSlot(slot, event)
            }
            if (shift) return false
            // 没绑快捷键的单键：F2 以外不接管，字母数字标点按显示字符去点屏幕键
            if (code == KeyEvent.KEYCODE_DEL) {
                val ok = VirtualKeys.tapKeyNamed("删除")
                if (ok) Sound.play("key")
                return ok
            }
            if (code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                // 组字中：豆包原生回车就是上屏拼音字母，直接点屏幕回车
                if (Candidates.composing) {
                    val ok = VirtualKeys.tapKeyNamed("回车")
                    L.i(if (ok) "硬件键盘：组字态回车 → 上屏字母" else "硬件键盘：没找到屏幕回车键，放行")
                    return ok
                }
                return VirtualKeys.tapKeyNamed("回车") || VirtualKeys.tapKeyNamed("发送")
            }
            // ESC：先关面板（剪贴板/常用语/编辑面板），没有面板就收起键盘
            if (code == KeyEvent.KEYCODE_ESCAPE) {
                val ok = KeyboardOps.back()
                if (!ok) Speaker.speak("键盘收不起来")
                return ok
            }
            if (code == KeyEvent.KEYCODE_SPACE) return VirtualKeys.tapKeyNamed("空格")
            return tapPrintable(code, event)
        } catch (t: Throwable) {
            L.hookError("HardwareKeys.onKeyDown", t)
            return false
        }
    }

    /** 字母、数字、标点：用按键的显示字符去找键，找不到就放行 */
    private fun tapPrintable(code: Int, event: KeyEvent): Boolean {
        if (event.repeatCount > 0 && code !in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) return false
        val ch = event.displayLabel
        if (ch.code < 0x20 || ch == ' ') return false
        val lower = ch.lowercaseChar()
        val candidates = listOf(ch.toString(), lower.toString(), lower.uppercaseChar().toString(), Names.spoken(ch.toString()), Names.spoken(lower.toString())
        ).distinct()
        for (name in candidates) {
            if (VirtualKeys.tapKeyNamed(name)) return true
        }
        // 英文标点在中文键盘上是全角键，按读法再找一次
        val punct = mapOf(',' to "逗号", '.' to "句号", '?' to "问号", '!' to "感叹号", ':' to "冒号", ';' to "分号")
        val spoken = punct[ch] ?: punct[lower] ?: return false
        return VirtualKeys.tapKeyNamed(spoken)
    }

    /** 正在按着的槽位：松手时未到长按就跑单击，到了就跑长按 */
    private var heldSlot: ConfigSpec.HwKeySlot? = null
    private var heldFired = false
    private var heldVoice = false
    private var heldRunnable: Runnable? = null
    private fun longPressMs(): Long = Config.i("hwLongPressMs").toLong().coerceIn(200, 2000)

    /** 执行一个快捷键槽位。返回 true 表示已接管这个键 */
    private fun runSlot(slot: ConfigSpec.HwKeySlot, event: KeyEvent): Boolean {
        val click = Config.i(slot.key)
        val long = Config.i(ConfigSpec.longKey(slot.key))
        if (click == ConfigSpec.ACT_NONE && long == ConfigSpec.ACT_NONE) {
            // 两个都未指定：功能键吞掉（否则豆包会把 F 键当字母），方向键和 Insert 放行
            return slot.keyCode !in NAV_CODES && slot.keyCode != KeyEvent.KEYCODE_INSERT
        }
        if (event.repeatCount > 0) return true
        // 既然已经在跟一个键，先收尾
        heldRunnable?.let { main.removeCallbacks(it) }
        heldSlot = slot
        heldFired = false
        heldVoice = false
        if (long != ConfigSpec.ACT_NONE) {
            val r = Runnable {
                heldRunnable = null
                if (heldSlot !== slot) return@Runnable
                heldFired = true
                if (long == ConfigSpec.ACT_VOICE) {
                    heldVoice = true
                    if (!VirtualKeys.toggleVoice()) { heldVoice = false; Speaker.speak("语音输入不可用") }
                } else {
                    fireAction(long)
                }
            }
            heldRunnable = r
            main.postDelayed(r, longPressMs())
        }
        return true
    }
    /** 执行一个非语音动作，带组字态保护 */
    private fun fireAction(action: Int) {
        if (action in CURSOR_ACTIONS && Candidates.hasCandidates()) {
            if (action == ConfigSpec.ACT_NEXT_CHAR) { Candidates.next(); return }
            if (action == ConfigSpec.ACT_PREV_CHAR) { Candidates.prev(); return }
            L.i("硬件键盘：组字态吞掉光标动作 ${ConfigSpec.actionName(action)}")
            return
        }
        val ok = runAction(action)
        if (!ok) Speaker.speak("${ConfigSpec.actionName(action)}不可用")
    }
    fun onKeyUp(event: KeyEvent): Boolean {
        val slot = heldSlot ?: return false
        if (slot.keyCode != event.keyCode) return false
        heldSlot = null
        heldRunnable?.let { main.removeCallbacks(it) }
        heldRunnable = null
        if (heldVoice) {
            heldVoice = false
            VirtualKeys.releaseVoice()
            return true
        }
        if (heldFired) return true
        // 未到长按：跑单击
        val click = Config.i(slot.key)
        if (click != ConfigSpec.ACT_NONE) fireAction(click)
        return true
    }

    /** 统一执行动作：先认硬件键盘专用的序号动作，其余交给 GestureMap.run */
    private fun runAction(action: Int): Boolean {
        ConfigSpec.isClipAction(action).let { if (it) return pasteClipboard(ConfigSpec.clipIndexOf(action)) }
        ConfigSpec.isPhraseAction(action).let { if (it) return pastePhrase(ConfigSpec.phraseIndexOf(action)) }
        return GestureMap.run(action)
    }
    private val NAV_CODES = setOf(
        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
    )
    /** 移动光标类的动作：有候选时不去动编辑框 */
    private val CURSOR_ACTIONS = setOf(
        ConfigSpec.ACT_PREV_CHAR, ConfigSpec.ACT_NEXT_CHAR, ConfigSpec.ACT_PREV_SENTENCE, ConfigSpec.ACT_NEXT_SENTENCE,
        ConfigSpec.ACT_PREV_LINE, ConfigSpec.ACT_NEXT_LINE, ConfigSpec.ACT_PREV_PARA, ConfigSpec.ACT_NEXT_PARA,
        ConfigSpec.ACT_LINE_START, ConfigSpec.ACT_LINE_END, ConfigSpec.ACT_DOC_START, ConfigSpec.ACT_DOC_END,
        ConfigSpec.ACT_SELECT_TEXT, ConfigSpec.ACT_SELECT_ALL, ConfigSpec.ACT_DESELECT, ConfigSpec.ACT_DEFAULT,
    )

    /** 粘贴豆包剪贴板第 n 条（从 1 起） */
    private fun pasteClipboard(n: Int): Boolean {
        val text = ClipboardNav.itemAt(n - 1) ?: run {
            Speaker.speak("剪贴板没有第${n}条")
            return false
        }
        return pasteText(text, "剪贴板第${n}条")
    }

    /**
     * 常用语没有直连接口：打开面板，等布局后从列表里取第 n 项文字，再关面板写入。
     * 依赖豆包面板布局（common_phrases_recycler_view / common_phrase_item_text），属于降级定位。
     */
    private fun pastePhrase(n: Int): Boolean {
        if (!KeyboardOps.phrases()) {
            Speaker.speak("打不开常用语")
            return false
        }
        main.postDelayed({
            try {
                val root = ViewA11yHooks.service?.window?.window?.decorView ?: return@postDelayed
                val rv = findVisibleById(root, "common_phrases_recycler_view") as? android.view.ViewGroup ?: run {
                    Speaker.speak("常用语没有第${n}条")
                    return@postDelayed
                }
                val child = rv.getChildAt(n - 1) ?: run {
                    Speaker.speak("常用语没有第${n}条")
                    return@postDelayed
                }
                val tv = findVisibleById(child, "common_phrase_item_text") as? android.widget.TextView
                val text = tv?.text?.toString()
                if (text.isNullOrBlank()) {
                    Speaker.speak("常用语没有第${n}条")
                    return@postDelayed
                }
                // 关面板：点豆包自己的关闭按钮。不能用 KeyboardOps.back()——它兜底会收起整个键盘
                val close = findVisibleById(root, "btn_close_clipboard_common_phrase")
                if (close != null) {
                    if (close.isClickable) close.performClick() else VirtualKeys.tapViewOnScreen(root, close)
                } else {
                    L.w("硬件键盘：没找到常用语面板的关闭按钮，面板保持打开")
                }
                pasteText(text, "常用语第${n}条")
            } catch (t: Throwable) {
                L.hookError("HardwareKeys.pastePhrase", t)
            }
        }, 450L)
        return true
    }

    /** 把文字写进编辑框并朗读，做法与 ClipboardNav.pastePending 一致 */
    private fun pasteText(text: String, what: String): Boolean {
        val ic: InputConnection? = try {
            ViewA11yHooks.service?.currentInputConnection
        } catch (_: Throwable) {
            null
        }
        if (ic == null) {
            Speaker.unmute()
            Speaker.speak("当前编辑框不支持粘贴")
            return false
        }
        TypingEcho.suppressInputFor(300L)
        val ok = try {
            ic.commitText(text, 1)
        } catch (t: Throwable) {
            L.hookError("HardwareKeys.pasteText", t)
            false
        }
        if (!ok) {
            Speaker.unmute()
            Speaker.speak("当前编辑框不支持粘贴")
            return false
        }
        val label = text.replace("\r\n", "\n").trim().replace('\n', '，').ifEmpty { "空白" }
        Speaker.unmute()
        Speaker.echo(GestureSpeechFormat.pasted(label, text.length))
        EditOptions.markTyped()
        L.i("硬件键盘：已粘贴$what，长度=${text.length}")
        return true
    }

    /** 按资源 id 名找可见的视图（Panels.findVisibleById 是私有的，这里复刻一份） */
    private fun findVisibleById(root: View, idName: String): View? {
        if (root.visibility != View.VISIBLE || !root.isShown) return null
        val id = root.id
        if (id != View.NO_ID && id ushr 24 != 0) {
            val name = try {
                root.resources.getResourceEntryName(id)
            } catch (_: Throwable) {
                null
            }
            if (name == idName) return root
        }
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) {
                findVisibleById(root.getChildAt(i), idName)?.let { return it }
            }
        }
        return null
    }

    /** 键盘收起或语音被别处结束时清状态 */
    fun reset() {
        heldSlot = null
        heldRunnable?.let { main.removeCallbacks(it) }
        heldRunnable = null
        heldVoice = false
        heldFired = false
    }
}
