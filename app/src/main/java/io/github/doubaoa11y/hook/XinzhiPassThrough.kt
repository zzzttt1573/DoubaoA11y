package io.github.doubaoa11y.hook

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import io.github.doubaoa11y.ConfigSpec
import io.github.doubaoa11y.XinzhiBroadcast
import io.github.doubaoa11y.XinzhiBroadcast.CLOSED
import io.github.doubaoa11y.XinzhiBroadcast.FULL

object XinzhiPassThrough {
    private val worker by lazy {
        Handler(HandlerThread("XinzhiPassThrough").apply { start() }.looper)
    }
    private val proxy = Uri.parse("content://${ConfigSpec.SETTINGS_AUTHORITY}/config")
    private var context: Context? = null
    @Volatile private var desired = CLOSED
    @Volatile private var sent: Int? = CLOSED
    val requested: Boolean get() = desired != CLOSED && sent?.let { it != CLOSED } == true

    fun sync(ctx: Context, windowEligible: Boolean, panelOpen: Boolean) {
        if (Build.VERSION.SDK_INT < 31) return
        val eligible = windowEligible && !panelOpen && A11yState.xinzhiMain &&
            A11yState.recording && Config.b("tatansFast")
        val upperExpanded = eligible && FullscreenMode.active && FullscreenMode.wanted
        val top = if (eligible && !upperExpanded) FullscreenMode.measuredKeyboardTop() else null
        val next = XinzhiBroadcast.region(eligible, upperExpanded, top)
        if (next != desired) {
            context = ctx
            update(next)
        }
    }

    fun reapply(ctx: Context, windowEligible: Boolean, panelOpen: Boolean) {
        if (Build.VERSION.SDK_INT < 31) return
        val eligible = windowEligible && !panelOpen && A11yState.xinzhiMain &&
            A11yState.recording && Config.b("tatansFast")
        val upperExpanded = eligible && FullscreenMode.active && FullscreenMode.wanted
        val top = if (eligible && !upperExpanded) FullscreenMode.measuredKeyboardTop() else null
        val next = XinzhiBroadcast.region(eligible, upperExpanded, top)
        if (next == CLOSED) return
        context = ctx
        desired = next
        sent = null
        worker.removeCallbacks(deliver)
        worker.post(deliver)
    }

    fun close() = update(CLOSED)

    private fun update(next: Int) {
        if (desired == next) return
        desired = next
        worker.removeCallbacks(deliver)
        worker.post(deliver)
    }

    private val deliver = object : Runnable {
        override fun run() {
            val next = desired
            if (sent == next) return
            val ctx = context ?: return
            try {
                try {
                    ctx.packageManager.getPackageInfo(XinzhiBroadcast.PACKAGE, 0)
                    XinzhiBroadcast.send(ctx, next)
                } catch (direct: Exception) {
                    L.w("心智穿透直发不可用，尝试模块代理：${direct.javaClass.simpleName}")
                    check(ctx.contentResolver.call(proxy, "xinzhiPassThrough", next.toString(), null)
                        ?.getBoolean("applied") == true)
                }
                sent = next
            } catch (t: Throwable) {
                sent = null
                L.hookError("XinzhiPassThrough.deliver", t)
                if (desired == next) worker.postDelayed(this, 1000)
            }
        }
    }

    fun describe(): String = when {
        Build.VERSION.SDK_INT < 31 -> "心智读屏：当前系统使用触摸浏览和双击"
        !A11yState.xinzhiMain -> "心智读屏：当前服务使用触摸浏览和双击"
        sent == null -> "心智读屏：穿透请求失败，正在重试"
        sent != desired -> "心智读屏：正在更新触摸穿透"
        desired == FULL -> "心智读屏：已请求整屏触摸穿透"
        desired > 0 -> "心智读屏：已请求键盘区域穿透，顶边为 ${desired} 像素"
        else -> "心智读屏：当前未请求触摸穿透"
    }
}
