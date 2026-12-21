package io.github.doubaoa11y.hook

import android.content.Context
import de.robv.android.xposed.XposedBridge
import io.github.doubaoa11y.ConfigSpec
import io.github.doubaoa11y.LayoutPreset.toolbarKeys
import io.github.doubaoa11y.LayoutPreset.toolbarOrder
import org.json.JSONObject
import java.lang.reflect.Method

/** 1.5.7 的 ToolbarConfigManager.GetDefaultConfig 只点亮大语音条和收起键。
 * Java 层解析失败时生成的占位配置有更多可见按钮，不能拿它判断出厂状态。 */
internal class PresetToolbar(private val ctx: Context, private val jni: Any) {
    private val type = jni.javaClass
    private val read = type.getMethod("getToolbarConfig").also { require(it.returnType == String::class.java) }
    private val enter = command("enterCustomizeToolbar")
    private val toggle = command("customizeToolbarButton", Boolean::class.javaPrimitiveType!!, String::class.java)
    private val confirm = command("confirmCustomizeToolbar")
    private val exit = command("exitCustomizeToolbar")

    private fun command(name: String, vararg args: Class<*>) = type.getMethod(name, *args).also {
        require(it.returnType == Void.TYPE)
    }

    private fun original(method: Method, vararg args: Any): Any? =
        XposedBridge.invokeOriginalMethod(method, jni, args)

    private data class Bar(val names: Set<String>, val visible: List<String>, val hide: Boolean, val alignment: Int)

    private fun snapshot(merged: Boolean = false): Bar {
        val json = JSONObject((if (merged) read.invoke(jni) else original(read)) as String)
        val hide = json.get("hide_button_visible") as Boolean
        val alignment = json.get("alignment") as Int
        val buttons = json.getJSONArray("buttons")
        val names = mutableSetOf<String>()
        val visible = mutableListOf<Pair<String, Int>>()
        for (i in 0 until buttons.length()) {
            val obj = buttons.getJSONObject(i)
            val name = obj.get("name") as String
            require(name.isNotBlank() && names.add(name))
            val enabled = obj.get("visible") as Boolean
            val order = obj.get("order") as Int
            if (name == HIDE) require(enabled == hide)
            if (enabled && name != HIDE) visible.add(name to order)
        }
        require(visible.distinctBy { it.second }.size == visible.size)
        val ordered = visible.sortedBy { it.second }.map { it.first }
        return Bar(names, if (hide) ordered + HIDE else ordered, hide, alignment)
    }

    /**
     * 仅当豆包原生工具栏仍是出厂默认（大语音条 + 收起键）时返回 true；
     * 用户一旦自行调整过工具栏（或已应用过推荐工具栏），不再检测也不再提示修改。
     */
    fun isFactoryDefault(): Boolean {
        check(ToolbarInject.presetReady)
        val bar = snapshot()
        val merged = snapshot(merged = true)
        check(merged.names.containsAll(ToolbarInject.tools.map { it.key }))
        return bar.names.containsAll(setOf(CLIPBOARD, HIDE)) &&
            bar.visible == factoryVisible &&
            bar.hide && bar.alignment == 0
    }

    private fun replaceNative(target: List<String>) {
        val before = snapshot()
        // 独立原生事务绕开模块的手动编辑草稿。异常时走原生取消，保留已提交状态。
        original(enter)
        try {
            for (name in before.visible - target.toSet()) original(toggle, false, name)
            for (name in target - before.visible.toSet()) original(toggle, true, name)
            original(confirm)
        } catch (t: Throwable) {
            runCatching { original(exit) }.onFailure { L.hookError("取消原生工具栏编辑", it) }
            throw t
        }
        check(snapshot().visible == target)
    }

    fun apply() {
        val prevNative = snapshot().visible
        val prevOrder = Config.s("toolbarCustomOrder")
        val prevKeys = ConfigSpec.TOOLBAR_TOGGLE_KEYS.filter { Config.b(it) }.toSet()
        try {
            replaceNative(listOf(CLIPBOARD, HIDE))
            Config.savePresetToolbar(ctx, toolbarOrder.joinToString(","), toolbarKeys)
            ToolbarInject.refreshToolbar()
            check(Config.s("toolbarCustomOrder") == toolbarOrder.joinToString(","))
            check(snapshot(merged = true).visible == toolbarOrder)
        } catch (t: Throwable) {
            // 跨进程提交失败时尽量恢复操作前的原生与模块工具栏状态。
            runCatching { replaceNative(prevNative) }.onFailure { L.hookError("恢复原生工具栏", it) }
            runCatching { Config.savePresetToolbar(ctx, prevOrder, prevKeys) }.onFailure { L.hookError("恢复模块工具栏", it) }
            ToolbarInject.refreshToolbar()
            throw t
        }
    }

    companion object {
        private const val CLIPBOARD = "btn_toolbar_clipboard"
        private const val HIDE = "btn_hide"
        private val factoryVisible = listOf("btn_speech_bar_two", HIDE)
    }
}
