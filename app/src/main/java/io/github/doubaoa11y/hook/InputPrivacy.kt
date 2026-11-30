package io.github.doubaoa11y.hook

import android.text.InputType

object InputPrivacy {
    fun isPassword(type: Int): Boolean {
        val cls = type and InputType.TYPE_MASK_CLASS
        val variation = type and InputType.TYPE_MASK_VARIATION
        return (cls == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD) ||
            (cls == InputType.TYPE_CLASS_TEXT && variation in setOf(InputType.TYPE_TEXT_VARIATION_PASSWORD,
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD))
    }
    fun isCurrentPassword(): Boolean {
        val info = ViewA11yHooks.service?.currentInputEditorInfo ?: return false
        return isPassword(info.inputType)
    }
    /**
     * 对标天坦输入法：视障用户在密码框同样需要光标移动读字、字符统计、回声与编辑操作，
     * 因此不再按 password InputType 拦截 InputConnection 读取；
     * 宿主安全控件本身拒绝返回文本时由调用方兜底播报，日志通道仍须避免输出密码明文。
     */
    fun mayRead(): Boolean = ViewA11yHooks.service?.currentInputEditorInfo != null
}
