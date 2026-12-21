package io.github.doubaoa11y.hook

import android.content.Context
import android.content.Intent
import android.os.Bundle
import io.github.doubaoa11y.ConfigSpec
import io.github.doubaoa11y.LayoutItem
import io.github.doubaoa11y.LayoutPreset
import io.github.doubaoa11y.SettingsProvider
import java.lang.reflect.Modifier

/** 仅在首页发来的有序命令中执行，和输入法的设置监听器、原生工具栏编辑共用主线程。 */
internal object NativeLayoutPreset {
    private const val PINYIN = "pinyin_location_style"
    private const val SYMBOLS = "key26_number_symbol_key_style"
    private const val ENTER = "enable_key_enter_send_msg"
    private const val SPELL = "key_double_spell_select"
    private const val MODE = "input_mode"
    private const val SETTINGS_CLASS = "com.bytedance.android.input.common.SettingsConfigNext"
    private val string = String::class.java
    private val int = Int::class.javaPrimitiveType!!
    private val bool = Boolean::class.javaPrimitiveType!!

    private data class Setting(val matches: () -> Boolean, val apply: () -> Unit)

    fun handle(ctx: Context, intent: Intent): Bundle {
        val token = requireNotNull(intent.getStringExtra(LayoutPreset.TOKEN))
        val apply = intent.getStringExtra(ConfigSpec.EXTRA_CMD) == ConfigSpec.CMD_LAYOUT_PRESET_APPLY
        val grant = ctx.contentResolver.call(SettingsProvider.URI, "consumeLayoutRequest", token, null)
        val mask = grant?.getInt(LayoutPreset.MASK, -1) ?: -1
        require(if (apply) mask in 1..LayoutPreset.ALL else mask == 0)
        val result = Bundle().apply {
            putString(LayoutPreset.TOKEN, token)
            putInt("moduleVersion", ConfigSpec.MODULE_VERSION_CODE)
        }
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        @Suppress("DEPRECATION") val version = info.versionCode.toLong()
        if (!VirtualKeys.enabled || !Config.b("moduleOn") ||
            version != intent.getLongExtra("doubaoVersion", -1) ||
            ConfigSpec.MODULE_VERSION_CODE != intent.getIntExtra("moduleVersion", -1)) return result

        val jni = checkNotNull(JniHooks.jni())
        val cls = checkNotNull(JniHooks.jniClass)
        val loader = cls.classLoader!!
        val config = loader.loadClass(SETTINGS_CLASS)
        val reader = staticMethod(config, "d", Any::class.java, string)

        fun read(key: String, expectedType: Class<*>): Any {
            val value = checkNotNull(reader.invoke(null, key))
            check(value.javaClass == expectedType)
            return value
        }

        fun setting(key: String, desired: Any, write: () -> Unit): Setting = Setting(
            {
                read(key, desired.javaClass) == desired
            },
            {
                if (read(key, desired.javaClass) != desired) write()
                check(read(key, desired.javaClass) == desired)
            }
        )
        fun resolve(item: LayoutItem): Setting = when (item) {
            LayoutItem.TOOLBAR -> PresetToolbar(ctx, jni).let { bar -> Setting({ !bar.isFactoryDefault() }, bar::apply) }
            LayoutItem.PINYIN -> {
                val update = staticMethod(cls, "updateSettingsValue", Void.TYPE, string, int)
                setting(PINYIN, 0) { update.invoke(null, PINYIN, 0) }
            }
            LayoutItem.SYMBOLS -> {
                val update = staticMethod(cls, "updateSettingsValue", Void.TYPE, string, int)
                setting(SYMBOLS, 2) { update.invoke(null, SYMBOLS, 2) }
            }
            LayoutItem.ENTER -> {
                val update = staticMethod(cls, "updateSettingsBooleanValue", Void.TYPE, string, bool)
                setting(ENTER, true) { update.invoke(null, ENTER, true) }
            }
            LayoutItem.SPELL -> {
                val update = staticMethod(cls, "updateSettingsStringValue", Void.TYPE, string, string)
                val spell = setting(SPELL, "ZRM") { update.invoke(null, SPELL, "ZRM") }
                Setting({ read(MODE, Int::class.javaObjectType) is Int && spell.matches() }, {
                    val before = read(MODE, Int::class.javaObjectType)
                    spell.apply()
                    check(read(MODE, Int::class.javaObjectType) == before)
                })
            }
        }

        val settings = mutableMapOf<LayoutItem, Setting>()
        var mismatch = 0
        var known = 0
        for (item in LayoutItem.entries) {
            try {
                val value = resolve(item)
                if (!value.matches()) mismatch = mismatch or item.bit
                known = known or item.bit
                settings[item] = value
            } catch (t: Throwable) {
                L.hookError("推荐布局：无法确认${item.shortName}", t)
            }
        }
        L.i("推荐布局检测：known=$known mismatch=$mismatch（全部=${LayoutPreset.ALL}）")
        result.putInt(LayoutPreset.MISMATCH, mismatch)
        result.putInt(LayoutPreset.KNOWN, known)
        if (apply) {
            var done = 0
            for ((item, value) in settings) {
                if (item.bit and mask == 0) continue
                try {
                    value.apply()
                    done = done or item.bit
                } catch (t: Throwable) {
                    L.hookError("推荐布局：写入或回读${item.shortName}失败", t)
                }
            }
            result.putInt(LayoutPreset.DONE, done)
        }
        return result
    }

    private fun staticMethod(type: Class<*>, name: String, returns: Class<*>, vararg args: Class<*>) =
        type.getDeclaredMethod(name, *args).also {
            require(Modifier.isPublic(it.modifiers) && Modifier.isStatic(it.modifiers) && it.returnType == returns)
        }
}
