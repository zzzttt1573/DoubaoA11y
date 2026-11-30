package io.github.doubaoa11y.hook

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import io.github.doubaoa11y.ConfigSpec
import io.github.doubaoa11y.ReaderControlTransport

object ReaderControl {
    private var context: Context? = null
    private var recovery: SharedPreferences? = null
    private val main = Handler(Looper.getMainLooper())
    private val policy = ReaderControlPolicy()
    private var visible = false
    private var lastDianmingImeOnly: Boolean? = null
    val requested: Boolean get() = policy.owner.isNotEmpty()

    private val dianmingRefresh = Runnable {
        if (visible && requested && A11yState.readerPackage == ReaderControlTransport.DIANMING && !FullscreenMode.active) {
            send(ReaderControlTransport.DIANMING, on = false, imeWindowOnly = true)
        }
    }

    fun init(c: Context) {
        context = c.applicationContext ?: c
        try {
            val prefs = c.getSharedPreferences("reader_control_recovery", Context.MODE_PRIVATE)
            recovery = prefs
            policy.recover(prefs.getString("owner", "").orEmpty())
            restore()
            scheduleTick()
        } catch (t: Throwable) {
            L.hookError("ReaderControl.init", t)
        }
    }

    fun shown() {
        visible = true
        sync()
        scheduleTick()
    }

    fun hidden() {
        visible = false
        main.removeCallbacks(dianmingRefresh)
        lastDianmingImeOnly = null
        restore()
        scheduleTick()
    }

    private val tick = Runnable {
        try {
            if (visible) {
                sync()
            } else {
                restore()
            }
        } catch (t: Throwable) {
            L.hookError("ReaderControl.tick", t)
        } finally {
            scheduleTick()
        }
    }

    private fun scheduleTick() {
        main.removeCallbacks(tick)
        when {
            visible -> main.postDelayed(tick, 300)
            requested -> main.postDelayed(tick, ReaderControlPolicy.RETRY_MS)
        }
    }

    fun sync() {
        try {
            val c = context ?: return
            val pkg = A11yState.readerPackage
            val dmHalfCapable = visible && pkg == ReaderControlTransport.DIANMING && Build.VERSION.SDK_INT >= 30
            val imeOnly = dmHalfCapable && !FullscreenMode.active
            val state = ReaderControlPolicy.Conditions(
                pkg = pkg,
                fullscreen = FullscreenMode.active || dmHalfCapable,
                awake = (c.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive,
                recording = A11yState.recording,
                doubleTap = Config.typeMode == ConfigSpec.TYPE_DOUBLE_TAP,
                panelOpen = TatansBridge.panelOpen(),
                explorationOn = !A11yState.explorationOff,
            )
            policy.sync(state, SystemClock::uptimeMillis, ::saveOwner) { targetPkg, on ->
                send(targetPkg, on, imeWindowOnly = !on && imeOnly)
            }
            // 点明在全屏与半屏之间切换时实时更新穿透范围（tx=23 整屏 <-> tx=53 仅键盘窗口）
            if (requested && pkg == ReaderControlTransport.DIANMING && state.wantsPause && lastDianmingImeOnly != imeOnly) {
                if (send(pkg, on = false, imeWindowOnly = imeOnly)) {
                    lastDianmingImeOnly = imeOnly
                    if (imeOnly) {
                        main.removeCallbacks(dianmingRefresh)
                        main.postDelayed(dianmingRefresh, 220L)
                    }
                }
            }
            if (!requested) {
                lastDianmingImeOnly = null
                main.removeCallbacks(dianmingRefresh)
            }
        } catch (t: Throwable) {
            L.hookError("ReaderControl.sync", t)
            restore()
        }
    }

    private fun restore() {
        policy.restore(::saveOwner) { pkg, on -> send(pkg, on, imeWindowOnly = false) }
    }

    private fun saveOwner(pkg: String): Boolean = try {
        val editor = checkNotNull(recovery) { "读屏恢复记录未初始化" }.edit()
        if (pkg.isEmpty()) editor.remove("owner") else editor.putString("owner", pkg)
        check(editor.commit()) { "写入读屏恢复记录失败" }
        true
    } catch (t: Throwable) {
        L.hookError("ReaderControl.saveOwner", t)
        false
    }

    private val proxyUri = Uri.parse("content://${ConfigSpec.SETTINGS_AUTHORITY}/config")

    private fun canSeePackage(c: Context, pkg: String): Boolean {
        if (Build.VERSION.SDK_INT < 30) return true
        return try {
            c.packageManager.getPackageInfo(pkg, 0)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun sendViaProxy(c: Context, pkg: String, on: Boolean, imeWindowOnly: Boolean): Boolean = try {
        val result = c.contentResolver.call(
            proxyUri,
            "readerControl",
            null,
            Bundle().apply {
                putString("pkg", pkg)
                putBoolean("on", on)
                putBoolean("imeWindowOnly", imeWindowOnly)
            },
        )
        check(result?.getBoolean("applied", false) == true) {
            result?.getString("error") ?: "模块代理未返回成功结果"
        }
        true
    } catch (t: Throwable) {
        L.hookError("ReaderControl.proxy($pkg, 恢复=$on)", t)
        false
    }

    private fun sendLocally(c: Context, pkg: String, on: Boolean, imeWindowOnly: Boolean): Boolean = try {
        ReaderControlTransport.send(c, pkg, on, imeWindowOnly)
        true
    } catch (t: Throwable) {
        L.hookError("ReaderControl.local($pkg, 恢复=$on)", t)
        false
    }

    private fun send(pkg: String, on: Boolean, imeWindowOnly: Boolean = false): Boolean {
        val c = context ?: return false
        val viaProxy = if (canSeePackage(c, pkg)) {
            if (sendLocally(c, pkg, on, imeWindowOnly)) false
            else if (sendViaProxy(c, pkg, on, imeWindowOnly)) true
            else return false
        } else {
            if (sendViaProxy(c, pkg, on, imeWindowOnly)) true
            else if (sendLocally(c, pkg, on, imeWindowOnly)) false
            else return false
        }
        if (pkg == ReaderControlTransport.DIANMING) {
            if (on) {
                lastDianmingImeOnly = null
                main.removeCallbacks(dianmingRefresh)
            } else {
                lastDianmingImeOnly = imeWindowOnly
                if (imeWindowOnly) {
                    main.removeCallbacks(dianmingRefresh)
                    main.postDelayed(dianmingRefresh, 220L)
                }
            }
        }
        val mode = when {
            on -> "恢复触摸浏览"
            imeWindowOnly -> "半屏键盘穿透"
            else -> "直接触摸"
        }
        L.i("读屏接口请求${if (viaProxy) "（代理）" else ""}：$pkg $mode；响应以实际事件为准")
        return true
    }

    fun describe() = if (requested) "已请求保益/点明直接触摸，响应以实际事件为准" else "保留读屏触摸浏览"
}
