package io.github.doubaoa11y.hook

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.github.doubaoa11y.ConfigSpec
import io.github.doubaoa11y.ReaderControlTransport

object ReaderControl {
    private var context: Context? = null
    private var recovery: SharedPreferences? = null
    private val main = Handler(Looper.getMainLooper())
    private val policy = ReaderControlPolicy()
    private var visible = false
    @Volatile
    private var lastDianmingImeOnly: Boolean? = null
    val requested: Boolean get() = policy.owner.isNotEmpty()
    /** 点明读屏当前处于 TouchExplorationClosed 整屏穿透态（此状态下点明静默 8192 等无障碍事件播报） */
    val dianmingFullSuppressed: Boolean
        get() = requested &&
            A11yState.readerPackage == ReaderControlTransport.DIANMING &&
            lastDianmingImeOnly == false

    private fun conditions(pkg: String) = ReaderControlPolicy.Conditions(
        pkg = pkg,
        fullscreen = FullscreenMode.active || (pkg == ReaderControlTransport.DIANMING && Build.VERSION.SDK_INT >= 30),
        windowEligible = visible && ServiceHooks.allowsPassThrough(),
        recording = A11yState.recording,
        doubleTap = Config.typeMode == ConfigSpec.TYPE_DOUBLE_TAP,
        panelOpen = TatansBridge.panelOpen(),
        explorationOn = !A11yState.explorationOff,
    )

    private var halfSwitch = 0L

    private fun rememberMode(imeOnly: Boolean?) {
        if (lastDianmingImeOnly == imeOnly) return
        lastDianmingImeOnly = imeOnly
        val change = ++halfSwitch
        if (imeOnly != true) return
        ServiceHooks.later(220, "ReaderControl.halfRefresh") {
            val pkg = A11yState.readerPackage
            if (halfSwitch == change && policy.controls(pkg) && pkg == ReaderControlTransport.DIANMING &&
                !FullscreenMode.active && conditions(pkg).wantsPause) {
                send(pkg, on = false, imeWindowOnly = true)
            }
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
        XinzhiPassThrough.close()
        rememberMode(null)
        restore()
        scheduleTick()
    }

    private val tick = Runnable {
        try {
            if (visible && !ServiceHooks.allowsPassThrough()) {
                ServiceHooks.endWindow("巡检发现键盘窗口不可见")
            } else if (visible) {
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
            val pkg = A11yState.readerPackage
            val state = conditions(pkg)
            context?.let { XinzhiPassThrough.sync(it, state.windowEligible, state.panelOpen) }
            val imeOnly = pkg == ReaderControlTransport.DIANMING && !FullscreenMode.active
            policy.sync(state, SystemClock::uptimeMillis, ::saveOwner) { targetPkg, on ->
                send(targetPkg, on, imeWindowOnly = !on && imeOnly)
            }
            // 点明在全屏与半屏之间切换时实时更新穿透范围（tx=23 整屏 <-> tx=53 仅键盘窗口）
            if (policy.controls(pkg) && pkg == ReaderControlTransport.DIANMING && state.wantsPause && lastDianmingImeOnly != imeOnly) {
                if (!send(pkg, on = false, imeWindowOnly = imeOnly)) rememberMode(null)
            }
            if (!requested) rememberMode(null)
        } catch (t: Throwable) {
            L.hookError("ReaderControl.sync", t)
            restore()
        }
    }

    /** 全屏状态下穿透疑似失效时强制重发一次（仅对当前已持有或应持有的读屏通道生效）。 */
    fun reapply(why: String) {
        try {
            val pkg = A11yState.readerPackage
            val state = conditions(pkg)
            context?.let { XinzhiPassThrough.reapply(it, state.windowEligible, state.panelOpen) }
            if (policy.controls(pkg) && state.wantsPause) {
                val imeOnly = pkg == ReaderControlTransport.DIANMING && !FullscreenMode.active
                L.i("读屏穿透自愈（$why）：强制重发 $pkg（imeOnly=$imeOnly）")
                if (!send(pkg, on = false, imeWindowOnly = imeOnly) && pkg == ReaderControlTransport.DIANMING) {
                    rememberMode(null)
                }
            } else if (state.wantsPause) {
                sync()
            }
        } catch (t: Throwable) {
            L.hookError("ReaderControl.reapply", t)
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
        // 同一 owner 的切换和恢复必须回到实际启用它的进程。
        val route = if (pkg == ReaderControlTransport.DIANMING) recovery?.getString("dmRoute", null) else null
        val preferProxy = route == "proxy" || (route == null && !canSeePackage(c, pkg))
        fun deliver(proxy: Boolean) = if (proxy) sendViaProxy(c, pkg, on, imeWindowOnly)
            else sendLocally(c, pkg, on, imeWindowOnly)
        val viaProxy = when {
            deliver(preferProxy) -> preferProxy
            route == null && deliver(!preferProxy) -> !preferProxy
            else -> return false
        }
        if (pkg == ReaderControlTransport.DIANMING) {
            recovery?.edit()?.apply {
                if (on) remove("dmRoute") else putString("dmRoute", if (viaProxy) "proxy" else "local")
            }?.commit()
            rememberMode(if (on) null else imeWindowOnly)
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
