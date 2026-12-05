package io.github.doubaoa11y.hook

import android.os.SystemClock
import io.github.doubaoa11y.ConfigSpec

/**
 * 全屏手势里的“编辑菜单”。
 *
 * 单指上滑 = 上一个选项，单指下滑 = 下一个选项，单指双击 = 执行当前这一项。
 *
 * 选项是一个完整列表（用户可在设置里自由增删排序，出厂默认是“默认/全选文本/选择文本/粘贴/清空文本/收起键盘”）：
 * 1. 基础列表：用户配的那串（Config 里的 editOptions）；
 * 2. 选择态：执行“全选文本”或“选择文本”之后，上下滑只浏览“取消选择”这一项，
 *    剪切、复制、跳行首行尾、收起键盘这些都不出现；执行剪切/复制/删除/取消选择后退出选择态。
 *
 * 切换时只读当前项名字，不报“第几项共几项”。
 */
object EditOptions {

    private var selectedId: Int? = null

    /** 最近一次切换选项的时间：刚切完（2 秒内）双击就是在执行它，不去抢候选 */
    private var navAt = 0L

    /** 动态项（剪切/复制/取消选择）现在有没有展开在列表里 */
    private var dynamicOpen = false

    private var state = EditorMenuState()

    private var needsEmptyCheck = true

    @Volatile
    private var cachedEditOptionsRaw: String? = null
    @Volatile
    private var cachedEditOptionsParsed: List<Int> = emptyList()

    private fun parsedEditOptions(): List<Int> {
        val raw = Config.s(ConfigSpec.EDIT_OPTIONS_KEY)
        if (raw == cachedEditOptionsRaw) return cachedEditOptionsParsed
        val parsed = ConfigSpec.parseEditOptions(raw)
        cachedEditOptionsRaw = raw
        cachedEditOptionsParsed = parsed
        return parsed
    }

    private val ids: List<Int>
        get() = if (dynamicOpen) {
            ConfigSpec.EDIT_OPTIONS_DYNAMIC.map { it.second }.filter {
                state.selected != false || it == ConfigSpec.ACT_DESELECT
            }
        } else state.available(parsedEditOptions())

    val size: Int get() = ids.size

    /** 编辑操作可能改变内容，实际浏览菜单时再查。 */
    fun invalidate() {
        needsEmptyCheck = true
        state = EditorMenuState()
    }

    fun onSelection(start: Int, end: Int) {
        // 光标在开头也可能是非空文本；只有正偏移能证明框内有字。
        val valid = start >= 0 && end >= 0
        val hasText = valid && (start > 0 || end > 0)
        needsEmptyCheck = !hasText
        state = EditorMenuState(empty = if (hasText) false else null,
            selected = if (valid) start != end else null)
    }

    /** 刷新编辑框状态：尽量保持当前停靠的轮盘项（如语音输入开始后空框变有字，不回跳到第一项） */
    private fun apply(now: EditorMenuState, why: String) {
        val changed = now.empty != state.empty
        state = now
        if (changed) {
            if (now.empty == true) dynamicOpen = false
            L.i("编辑菜单刷新（$why），空框=${now.empty}")
        }
        selectedId = state.current(ids, selectedId)
    }

    fun markTyped() {
        needsEmptyCheck = false
        state = EditorMenuState(empty = false, selected = false)
        backToDefault()
    }

    /** 换输入框、键盘收起时回到第一项，并把动态项收起来 */
    fun reset() {
        needsEmptyCheck = true
        state = EditorMenuState()
        selectedId = null
        navAt = 0L
        dynamicOpen = false
    }

    /** 是不是在选择态（全选/选择文本之后） */
    val isSelecting: Boolean get() = dynamicOpen

    /** 进入选择态：动态项变成“剪切/复制/删除文本/取消选择”，光标停在第一项（剪切）上 */
    fun enterSelection() {
        needsEmptyCheck = false
        state = EditActions.editorEmpty()
        dynamicOpen = true
        selectedId = ids.firstOrNull()
    }

    /** 退出选择态：收起动态项，回到基础列表第一项 */
    fun selectionEnded() {
        dynamicOpen = false
        selectedId = ids.firstOrNull()
    }

    /**
     * 键盘区打了字：轮盘回到“双击跳转行首行尾”（编辑菜单里的“默认”项）。
     *
     * 用户打完字再双击，要的是跳行首/行尾，不是上一次上下滑浏览到的“粘贴”“清空文本”；
     * 全屏下打字时手指一直在键盘区，根本看不到轮盘停在哪，所以打完一按就该回到默认那一项。
     * 如果刚才在选择态里，打字会把选区替换掉，选择态跟着静默退出。
     */
    fun keyTyped() {
        val wasDynamic = dynamicOpen
        dynamicOpen = false
        // 摸到按键也可能只修改拼音，等成功写入再确认有字。
        invalidate()
        backToDefault()
        // 刚打过字，不算“刚切过编辑菜单”，候选优先重新生效
        navAt = 0L
        if (wasDynamic) EditActions.leaveSelectionQuiet()
    }

    val currentName: String
        get() {
            val id = currentAction ?: return "没有可用的编辑菜单项"
            // 选择态下只有“取消选择”这一项，用动态项名字；普通状态用动作名
            if (dynamicOpen) {
                return ConfigSpec.dynamicName(id) ?: ConfigSpec.actionName(id)
            }
            return ConfigSpec.actionName(id)
        }

    val currentAction: Int?
        get() = state.current(ids, selectedId)

    /** 刚切换过选项（2 秒内） */
    fun isFresh(): Boolean = navAt > 0 && SystemClock.uptimeMillis() - navAt < 2000

    fun next() = navigate(1)
    fun prev() = navigate(-1)

    private fun checkIfUnknown() {
        if (!needsEmptyCheck) return
        needsEmptyCheck = false
        apply(EditActions.editorEmpty(), "操作编辑菜单")
    }

    private fun navigate(direction: Int): Boolean {
        checkIfUnknown()
        val list = ids
        if (list.isEmpty()) return false
        Sound.play("double")
        val index = list.indexOf(state.current(list, selectedId))
        selectedId = list[(index + direction + list.size) % list.size]
        navAt = SystemClock.uptimeMillis()
        announce()
        return true
    }

    fun run(): Boolean {
        checkIfUnknown()
        val action = currentAction ?: return false
        navAt = SystemClock.uptimeMillis()
        L.i("执行编辑菜单：${ConfigSpec.dynamicName(action) ?: ConfigSpec.actionName(action)}")
        val ok = GestureMap.run(action)
        if (!ok) return false
        // 全选文本 / 选择文本：执行成功后进入选择态，动态项变成剪切/复制/删除文本/取消选择
        if (action == ConfigSpec.ACT_SELECT_ALL || action == ConfigSpec.ACT_SELECT_TEXT) {
            enterSelection()
            return true
        }
        // 剪切 / 复制 / 删除文本 / 取消选择：执行完退出选择态，回到基础列表第一项
        if (dynamicOpen && action in setOf(
                ConfigSpec.ACT_CUT, ConfigSpec.ACT_COPY,
                ConfigSpec.ACT_DELETE_LEFT, ConfigSpec.ACT_DESELECT,
            )) {
            selectionEnded()
            return true
        }
        // 其余动作执行完成后固定停留在当前轮盘项上（例如开始语音输入后再次双击直接结束语音，不回跳到粘贴/默认）
        selectedId = action
        return true
    }

    /** 回到“默认”项（双击跳行首行尾）；列表里没有默认项就回到第一项 */
    private fun backToDefault() {
        dynamicOpen = false
        selectedId = state.current(ids, null)
        navAt = 0L
    }

    private fun announce() {
        Speaker.speak(currentName)
    }

    /** 给“查询模块状态”用 */
    fun describe(): String = "当前编辑菜单：$currentName"
}
