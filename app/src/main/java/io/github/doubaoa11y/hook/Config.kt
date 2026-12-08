package io.github.doubaoa11y.hook

import android.content.Context
import android.content.SharedPreferences
import io.github.doubaoa11y.ConfigSpec
import java.util.concurrent.ConcurrentHashMap

/** 豆包进程里的设置。没有 Context 之前使用默认值。 */
object Config {
    private val values = ConcurrentHashMap(ConfigSpec.defaults)
    private val strs = ConcurrentHashMap(ConfigSpec.strDefaults)
    private var prefs: SharedPreferences? = null

    fun b(key: String): Boolean =
        if (key in ConfigSpec.fixed) ConfigSpec.defaults[key] ?: false else values[key] ?: false

    private val ints = ConcurrentHashMap(ConfigSpec.intDefaults)

    fun i(key: String): Int = ints[key] ?: 0

    fun s(key: String): String = strs[key] ?: ""

    fun setInt(key: String, v: Int) {
        if (!ConfigSpec.intDefaults.containsKey(key)) return
        if (key == "shuangpinScheme" && ints[key] != v) MicrosoftShuangpin.reset()
        ints[key] = v
        try {
            prefs?.edit()?.putInt(key, v)?.apply()
        } catch (t: Throwable) {
            L.e("保存设置失败", t)
        }
    }

    fun setStr(key: String, v: String) {
        if (!ConfigSpec.strDefaults.containsKey(key)) return
        strs[key] = v
        try {
            prefs?.edit()?.putString(key, v)?.apply()
        } catch (t: Throwable) {
            L.e("保存设置失败", t)
        }
    }

    fun load(ctx: Context) {
        try {
            val p = ctx.getSharedPreferences(ConfigSpec.PREFS_NAME, Context.MODE_PRIVATE)
            prefs = p
            // 仅补充缺省手势，不覆盖用户自定义。
            ConfigSpec.migrateInput(p)
            ConfigSpec.migrateGestureDefaults(p)
            ConfigSpec.migrateEditOptions(p)
            applyPrefs(p)
            words.applyWords(p.getString(ConfigSpec.EXTRA_CUSTOM_WORDS, null))
        } catch (t: Throwable) {
            L.e("读取设置失败，使用默认值", t)
        }
    }

    private fun applyPrefs(p: SharedPreferences) {
        for (item in ConfigSpec.items) {
            values[item.key] = p.getBoolean(item.key, item.default)
        }
        for (item in ConfigSpec.intItems) {
            ints[item.key] = p.getInt(item.key, item.default)
        }
        for (item in ConfigSpec.strItems) {
            strs[item.key] = p.getString(item.key, item.default) ?: item.default
        }
    }

    /**
     * 主动去模块设置页那边把配置拉一遍（只读 ContentProvider）。
     *
     * 设置页和豆包是两个进程，各有一份 SharedPreferences。广播只在两边都活着的时候有效，
     * 豆包进程被冻结、刚开机、设置页改完就退出去，广播就丢了，豆包这边一直是默认值——
     * 用户看到的就是“设置改了没作用”。所以每次键盘弹出前都来拉一次，广播只当“立刻生效”的加速。
     *
     * 返回 true 表示这次拉到了不一样的值。
     */
    fun pull(ctx: Context): Boolean {
        val now = android.os.SystemClock.uptimeMillis()
        if (now < nextProbe) return false
        if (now - lastPull < 800) return false
        lastPull = now
        return try {
            if (isDirty("upperGestureMode")) setUpperModeFromIme(ctx, ints["upperGestureMode"] ?: ConfigSpec.UPPER_CANDIDATES)
            else if (isDirty("upperGestureOn")) setUpperOnFromIme(ctx, values["upperGestureOn"] ?: true)
            for (k in ConfigSpec.TOOLBAR_TOGGLE_KEYS) {
                if (isDirty(k)) setFromIme(ctx, k, values[k] ?: (ConfigSpec.defaults[k] ?: false))
            }
            if (isDirty("toolbarCustomOrder")) setStrFromIme(ctx, "toolbarCustomOrder", strs["toolbarCustomOrder"] ?: "")
            val req = appliedWordsVer?.let { v -> android.os.Bundle().apply { putString("wordsVer", v) } }
            val b = ctx.contentResolver.call(PULL_URI, "dump", null, req) ?: error("配置 Provider 未响应")
            nextProbe = 0L
            retryDelay = 1000L
            retryHandler.removeCallbacks(retryProbe)
            var changed = false
            val e = prefs?.edit()
            for (item in ConfigSpec.items) {
                if (isDirty(item.key)) continue
                if (!b.containsKey(item.key)) continue
                val v = b.getBoolean(item.key, item.default)
                if (values[item.key] != v) {
                    noteSchemeChange(item.key, v)
                    values[item.key] = v
                    changed = true
                }
                e?.putBoolean(item.key, v)
            }
            for (item in ConfigSpec.intItems) {
                if (item.key == "upperGestureMode" && isDirty(item.key)) continue
                if (!b.containsKey(item.key)) continue
                val v = b.getInt(item.key, item.default)
                if (ints[item.key] != v) {
                    if (item.key == "shuangpinScheme") MicrosoftShuangpin.reset()
                    ints[item.key] = v
                    changed = true
                }
                e?.putInt(item.key, v)
            }
            for (item in ConfigSpec.strItems) {
                if (isDirty(item.key)) continue
                if (!b.containsKey(item.key)) continue
                val v = b.getString(item.key) ?: item.default
                if (strs[item.key] != v) {
                    strs[item.key] = v
                    changed = true
                }
                e?.putString(item.key, v)
            }
            if (b.containsKey(ConfigSpec.EXTRA_CUSTOM_WORDS)) {
                val w = b.getString(ConfigSpec.EXTRA_CUSTOM_WORDS).orEmpty()
                if (words.applyWords(w)) {
                    e?.putString(ConfigSpec.EXTRA_CUSTOM_WORDS, w)
                    changed = true
                }
                appliedWordsVer = b.getString("wordsVer") ?: "${w.length}:${w.hashCode()}"
            }
            if (changed) {
                e?.apply()
                Sound.onConfigChanged()

                // 震动效果是预计算的，配置变了要重算，否则改设置不生效

                Haptic.refresh()
                L.i("已从设置页同步配置：${summary()}")
            } else {
                Sound.syncCustomSounds()
            }
            changed
        } catch (t: Throwable) {
            // 模块没装、provider 没起来、跨进程被拦：都不影响，继续用现有配置
            nextProbe = now + retryDelay
            retryHandler.removeCallbacks(retryProbe)
            retryHandler.postAtTime(retryProbe, nextProbe)
            retryDelay = (retryDelay * 2).coerceAtMost(60_000L)
            if (now >= nextWarning) {
                nextWarning = now + 60_000L
                L.w("配置同步暂不可用，将重试：${t.javaClass.simpleName}")
            }
            false
        }
    }

    @Volatile
    private var nextProbe = 0L
    private var retryDelay = 1000L
    private var nextWarning = 0L
    private val retryHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val retryProbe = Runnable {
        ServiceHooks.appContext?.let { if (pull(it) && ServiceHooks.windowShown) {
            FullscreenMode.refresh("配置恢复同步")
            TatansBridge.refresh("配置恢复同步")
            ToolbarInject.refreshToolbar()
        } }
    }
    fun allowProbe() { nextProbe = 0L }
    private var lastPull = 0L
    private val words = CustomWordState()
    @Volatile
    private var appliedWordsVer: String? = null

    /**
     * 把某个设置值写回设置页那一份（豆包进程里改的设置也要能持久）。
     * 不写回去的话，下次弹键盘 [pull] 会拿旧的覆盖回来。
     */
    fun push(ctx: Context?, key: String, v: Int) {
        if (ctx == null) return
        try {
            val b = android.os.Bundle().apply { putInt(key, v) }
            ctx.contentResolver.call(PUSH_URI, "set", null, b)
        } catch (t: Throwable) {
            L.w("写回设置页失败（$key）：${t.javaClass.simpleName}")
        }
    }


    /** 设置页那边的只读 ContentProvider（见 SettingsProvider） */
    private val PULL_URI = android.net.Uri.parse("content://${ConfigSpec.SETTINGS_AUTHORITY}/config")
    private val PUSH_URI = android.net.Uri.parse("content://${ConfigSpec.SETTINGS_AUTHORITY}/config")

    private fun noteSchemeChange(key: String, value: Boolean) {
        if ((key == "shuangpinRemap" || key == "virtualKeys" || key == "moduleOn") &&
            values[key] != value) MicrosoftShuangpin.reset()
    }

    fun set(key: String, v: Boolean) {
        if (!ConfigSpec.defaults.containsKey(key)) return
        noteSchemeChange(key, v)
        values[key] = v
        try {
            prefs?.edit()?.putBoolean(key, v)?.apply()
        } catch (t: Throwable) {
            L.e("保存设置失败", t)
        }
    }

    /**
     * 在输入法进程内切换设置（如工具栏切换上半屏手势、定制工具栏添加/移除按钮）：
     * 即使模块设置页后台已关闭、ContentProvider 暂时不可达，也先在本地生效并标记待同步，
     * 等设置页进程下次可访问时再写回，避免被旧配置覆盖。
     */
    fun setUpperModeFromIme(ctx: Context?, mode: Int) {
        val m = if (mode == ConfigSpec.UPPER_ON) ConfigSpec.UPPER_ON else ConfigSpec.UPPER_CANDIDATES
        values["upperGestureOn"] = true
        ints["upperGestureMode"] = m
        var pushed = false
        if (ctx != null) {
            pushed = try {
                val res = ctx.contentResolver.call(
                    PUSH_URI,
                    "setUpperOperation",
                    null,
                    android.os.Bundle().apply {
                        putBoolean("upperGestureOn", true)
                        putInt("upperGestureMode", m)
                    },
                )
                res?.getBoolean("saved") == true
            } catch (_: Throwable) {
                false
            }
        }
        try {
            prefs?.edit()
                ?.putBoolean("upperGestureOn", true)
                ?.putInt("upperGestureMode", m)
                ?.putBoolean("dirty_upperGestureOn", !pushed)
                ?.putBoolean("dirty_upperGestureMode", !pushed)
                ?.apply()
        } catch (t: Throwable) {
            L.e("保存设置失败", t)
        }
    }

    fun setUpperOnFromIme(ctx: Context?, on: Boolean) {
        values["upperGestureOn"] = on
        var pushed = false
        if (ctx != null) {
            pushed = try {
                val res = ctx.contentResolver.call(
                    PUSH_URI,
                    "setUpperOperation",
                    null,
                    android.os.Bundle().apply { putBoolean("upperGestureOn", on) },
                )
                res?.getBoolean("saved") == true
            } catch (_: Throwable) {
                false
            }
        }
        try {
            prefs?.edit()?.putBoolean("upperGestureOn", on)?.putBoolean("dirty_upperGestureOn", !pushed)?.apply()
        } catch (t: Throwable) {
            L.e("保存设置失败", t)
        }
    }

    fun setFromIme(ctx: Context?, key: String, v: Boolean) {
        if (!ConfigSpec.defaults.containsKey(key)) return
        noteSchemeChange(key, v)
        values[key] = v
        val method = when {
            key in ConfigSpec.TOOLBAR_TOGGLE_KEYS -> "setToolbar"
            else -> null
        }
        var pushed = false
        if (ctx != null && method != null) {
            pushed = try {
                val res = ctx.contentResolver.call(PUSH_URI, method, null, android.os.Bundle().apply { putBoolean(key, v) })
                res?.getBoolean("saved") == true
            } catch (_: Throwable) {
                false
            }
        }
        try {
            prefs?.edit()?.putBoolean(key, v)?.putBoolean("dirty_$key", !pushed)?.apply()
        } catch (t: Throwable) {
            L.e("保存设置失败", t)
        }
    }

    fun setStrFromIme(ctx: Context?, key: String, v: String) {
        if (!ConfigSpec.strDefaults.containsKey(key)) return
        strs[key] = v
        val method = if (key == "toolbarCustomOrder") "setToolbar" else null
        var pushed = false
        if (ctx != null && method != null) {
            pushed = try {
                val res = ctx.contentResolver.call(PUSH_URI, method, null, android.os.Bundle().apply { putString(key, v) })
                res?.getBoolean("saved") == true
            } catch (_: Throwable) {
                false
            }
        }
        try {
            prefs?.edit()?.putString(key, v)?.putBoolean("dirty_$key", !pushed)?.apply()
        } catch (t: Throwable) {
            L.e("保存设置失败", t)
        }
    }

    fun isDirty(key: String): Boolean = try {
        prefs?.getBoolean("dirty_$key", false) == true
    } catch (_: Throwable) {
        false
    }

    /** 推荐工具栏的开关和顺序是一份配置，两端各用一次提交保存。 */
    internal fun savePresetToolbar(ctx: Context, order: String, enabled: Set<String>) {
        val edit = checkNotNull(prefs).edit()
        val bundle = android.os.Bundle()
        for (key in ConfigSpec.TOOLBAR_TOGGLE_KEYS) {
            val value = key in enabled
            bundle.putBoolean(key, value)
            edit.putBoolean(key, value).remove("dirty_$key")
        }
        bundle.putString("toolbarCustomOrder", order)
        edit.putString("toolbarCustomOrder", order).remove("dirty_toolbarCustomOrder")
        check(ctx.contentResolver.call(PUSH_URI, "setToolbar", null, bundle)?.getBoolean("saved") == true)
        check(edit.commit())
        for (key in ConfigSpec.TOOLBAR_TOGGLE_KEYS) values[key] = key in enabled
        strs["toolbarCustomOrder"] = order
    }

    fun clearDirty(key: String) {
        try {
            prefs?.edit()?.putBoolean("dirty_$key", false)?.apply()
        } catch (_: Throwable) {
        }
    }

    /** 自定义解释词：单字（含扩展区代理对汉字） -> 词 */
    val customWords: Map<String, String> get() = words.customWords

    fun setCustomWords(s: String) {
        words.applyWords(s)
        appliedWordsVer = "${s.length}:${s.hashCode()}"
        try {
            prefs?.edit()?.putString(ConfigSpec.EXTRA_CUSTOM_WORDS, s)?.apply()
        } catch (t: Throwable) {
            L.e("保存自定义解释词失败", t)
        }
    }

    fun reset() {
        for (item in ConfigSpec.items) set(item.key, item.default)
        for (item in ConfigSpec.intItems) setInt(item.key, item.default)
        for (item in ConfigSpec.strItems) setStr(item.key, item.default)
    }

    /** 当前输入方式：半屏输入、标准输入或全屏输入 */
    val typeMode: Int get() = i("typeMode")

    val upperOn: Boolean get() = b("upperGestureOn")

    val upperMode: Int
        get() = if (!upperOn) ConfigSpec.UPPER_OFF
        else if (i("upperGestureMode") == ConfigSpec.UPPER_ON) ConfigSpec.UPPER_ON
        else ConfigSpec.UPPER_CANDIDATES

    val fullscreen: Boolean get() = upperMode == ConfigSpec.UPPER_ON

    fun summary(): String =
        ConfigSpec.items.joinToString("，") { "${it.key}=${if (b(it.key)) "开" else "关"}" } +
            ConfigSpec.intItems.joinToString("") { "，${it.key}=${i(it.key)}" } +
            ConfigSpec.strItems.joinToString("") { "，${it.key}=${s(it.key)}" }
}
