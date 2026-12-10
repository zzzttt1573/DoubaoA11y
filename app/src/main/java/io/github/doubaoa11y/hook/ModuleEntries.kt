package io.github.doubaoa11y.hook

import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout

/** 模块在豆包内的入口：顶部工具栏已由 ToolbarInject 接入原生管线，此处仅保留刷新桥接与设置页入口。 */
object ModuleEntries {
    private const val LEGACY_TAG = "doubaoa11y_screen_switch"
    private const val TOOLBOX_SETTINGS_TAG = "doubaoa11y_toolbox_settings"

    fun findToolboxSettings(panel: View): View? =
        try { panel.findViewWithTag(TOOLBOX_SETTINGS_TAG) } catch (_: Throwable) { null }

    /** 从任意上下文（含 IME 服务）直接打开模块设置页 */
    fun openSettings(context: android.content.Context) {
        try {
            val intent = Intent().setClassName("io.github.doubaoa11y", "io.github.doubaoa11y.ui.SettingsActivity")
            if (context !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (t: Throwable) {
            L.hookError("ModuleEntries.openSettings", t)
            android.widget.Toast.makeText(context, "无法打开模块设置，请从模块管理器打开", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    /**
     * 方案 A：在豆包左上角菜单面板（ToolboxKeyboardView）页头区域挂载固定“无障碍设置”按钮。
     * - 遵守总开关与读屏门控；
     * - 用唯一 tag 去重，避免重复挂载；
     * - 挂在页头容器（toolbox_header_container）内，不干扰 ViewPager2 网格复用与分页。
     */
    fun attachToolboxSettings(panel: View) {
        try {
            if (!Config.b("moduleOn") || !A11yState.recording) return
            if (panel.javaClass.simpleName != "ToolboxKeyboardView") return
            if (panel.findViewWithTag<View>(TOOLBOX_SETTINGS_TAG) != null) return
            val headerId = panel.resources.getIdentifier("toolbox_header_container", "id", panel.context.packageName)
            val header = if (headerId != 0) panel.findViewById<View>(headerId) as? ViewGroup else null
            if (header == null) return
            val dm = panel.resources.displayMetrics
            val dp = dm.density
            val btn = android.widget.TextView(panel.context).apply {
                tag = TOOLBOX_SETTINGS_TAG
                text = "无障碍设置"
                contentDescription = "无障碍设置"
                textSize = 13f
                setTextColor(0xFFFFFFFF.toInt())
                gravity = android.view.Gravity.CENTER
                isClickable = true
                isFocusable = true
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                val padH = (10 * dp).toInt()
                val padV = (5 * dp).toInt()
                setPadding(padH, padV, padH, padV)
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(0x33FFFFFF)
                    cornerRadius = 14 * dp
                }
                setOnClickListener {
                    Sound.play("gesture")
                    openSettings(it.context)
                }
            }
            val lp = when (header) {
                is LinearLayout -> LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    marginStart = (6 * dp).toInt()
                    marginEnd = (6 * dp).toInt()
                }
                is android.widget.FrameLayout -> android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL,
                ).apply {
                    marginEnd = (56 * dp).toInt()
                }
                is android.widget.RelativeLayout -> android.widget.RelativeLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    addRule(android.widget.RelativeLayout.CENTER_VERTICAL)
                    addRule(android.widget.RelativeLayout.ALIGN_PARENT_END)
                    marginEnd = (56 * dp).toInt()
                }
                else -> ViewGroup.MarginLayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginStart = (6 * dp).toInt()
                    marginEnd = (6 * dp).toInt()
                }
            }
            header.addView(btn, lp)
            L.i("工具箱页头已挂载「无障碍设置」入口")
        } catch (t: Throwable) {
            L.hookError("ModuleEntries.attachToolboxSettings", t)
        }
    }

    fun toggleToolbar(context: android.content.Context): Boolean = try {
        val enabled = !Config.b("screenToolbar")
        ToolbarInject.setToolEnabled(context, ToolbarInject.KEY_UPPER_GESTURE, enabled)
        Speaker.speak(if (enabled) "已添加上半屏手势" else "已移除上半屏手势")
        true
    } catch (t: Throwable) {
        L.hookError("ModuleEntries.toggleToolbar", t)
        Speaker.speak("保存工具栏设置失败")
        false
    }

    fun toolbar() {
        try {
            // 清理旧版残留的外挂按钮（如有）
            val root = ViewA11yHooks.service?.window?.window?.decorView
            if (root != null) {
                val id = root.resources.getIdentifier("middle_container", "id", root.context.packageName)
                val box = if (id != 0) root.findViewById<View>(id) as? ViewGroup else null
                box?.findViewWithTag<View>(LEGACY_TAG)?.let { box.removeView(it) }
            }
        } catch (t: Throwable) {
            L.hookError("ModuleEntries.toolbar", t)
        }
    }

    fun settings(root: View) {
        try {
            val parent = root.parent as? ViewGroup ?: return
            if (parent.tag == "doubaoa11y_settings_entry") return
            // 只包装普通容器；不接管适配器管理的父布局。
            if (parent !is android.widget.FrameLayout && parent !is LinearLayout) return
            val index = parent.indexOfChild(root); val params = root.layoutParams
            val wrapper = LinearLayout(root.context).apply { orientation = LinearLayout.VERTICAL; tag = "doubaoa11y_settings_entry" }
            val entry = android.widget.Button(root.context).apply {
                text = "豆包无障碍模块设置"
                setOnClickListener { openSettings(context) }
            }
            parent.removeView(root)
            try {
                wrapper.addView(entry, LinearLayout.LayoutParams(-1, -2))
                wrapper.addView(root, LinearLayout.LayoutParams(-1, 0, 1f))
                parent.addView(wrapper, index, params)
                root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) = Unit
                    override fun onViewDetachedFromWindow(v: View) {
                        parent.post {
                            try { if (v.parent !== wrapper) parent.removeView(wrapper) }
                            catch (t: Throwable) { L.hookError("ModuleEntries.cleanup", t) }
                        }
                    }
                })
            } catch (t: Throwable) {
                wrapper.removeView(root); parent.removeView(wrapper); parent.addView(root, index.coerceAtMost(parent.childCount), params); throw t
            }
        } catch (t: Throwable) { L.hookError("ModuleEntries.settingsAttach", t) }
    }
}
