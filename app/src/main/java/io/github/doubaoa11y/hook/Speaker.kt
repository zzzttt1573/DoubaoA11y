package io.github.doubaoa11y.hook

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager

/** 通过当前读屏播报模块提示。 */
object Speaker {
    private var ctx: Context? = null
    private var am: AccessibilityManager? = null
    private var pkg = ""
    private var muteUntil = 0L
    fun init(c: Context) {
        ctx = c.applicationContext ?: c
        am = c.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        pkg = c.packageName
    }
    fun mute(ms: Long) { muteUntil = SystemClock.uptimeMillis() + ms }
    fun unmute() { muteUntil = 0L }
    fun readerWillSpeak(): Boolean = !TatansBridge.readerEventsSuppressed
    fun echo(text: String) = speak(text)

    fun speak(text: String) {
        if (!A11yState.recording || text.isBlank() || SystemClock.uptimeMillis() < muteUntil) return
        readerSay(text)
    }

    private const val PKG_TALKMAN = "com.nirenr.talkman"
    private const val PKG_DIANMING = "com.dianming.phoneapp"
    private const val PKG_XINZHI = "com.aaa.xzhd.xzreader.voiceback"

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private fun speakViaDianming(text: String): Boolean {
        val c = ctx ?: return false
        if (io.github.doubaoa11y.ReaderControlTransport.speakDianming(c, text)) return true
        return try {
            val res = c.contentResolver.call(
                io.github.doubaoa11y.SettingsProvider.URI,
                "dianmingSpeak",
                null,
                Bundle().apply { putString("text", text) },
            )
            res?.getBoolean("spoken", false) == true
        } catch (_: Throwable) {
            false
        }
    }

    private fun stopViaDianming() {
        val c = ctx ?: return
        io.github.doubaoa11y.ReaderControlTransport.stopDianming(c)
        try {
            c.contentResolver.call(io.github.doubaoa11y.SettingsProvider.URI, "dianmingStop", null, null)
        } catch (_: Throwable) {
        }
    }

    private fun readerSay(text: String) {
        // sendAccessibilityEvent 必须在主线程调用；其他线程调用时投递回去
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            mainHandler.post { readerSay(text) }
            return
        }
        val m = am ?: return
        try {
            if (!m.isEnabled) return
            val now = SystemClock.uptimeMillis()
            // 点明读屏在 TouchExplorationClosed 穿透状态下会静默所有无障碍事件播报，直接走 ISpeakService.speak
            if (A11yState.readerPackage == PKG_DIANMING && ReaderControl.requested) {
                if (speakViaDianming(text)) return
            }
            // 心智读屏对 TYPE_VIEW_HOVER_ENTER(128) 有触摸状态与时间窗过滤，穿透态下候选词和上半屏手势易被丢弃；
            // 改发 TYPE_ANNOUNCEMENT(16384) 直达播报路径。
            if (A11yState.readerPackage == PKG_XINZHI) {
                @Suppress("DEPRECATION")
                val ev = event(AccessibilityEvent.TYPE_ANNOUNCEMENT)
                ev.packageName = pkg
                ev.className = "android.inputmethodservice.Keyboard\$Key"
                ev.text.add(text)
                ev.contentDescription = text
                ev.eventTime = now
                m.sendAccessibilityEvent(ev)
                return
            }
            // 解说收到无 source 的 HOVER_ENTER 时，若当前未按屏且上一条事件恰好是编辑框的
            // TYPE_VIEW_TEXT_SELECTION_CHANGED(8192)（常见于抬手打字刚写入组字串后），会静默丢弃播报。
            // 仅在解说下先发一次无副作用的 HOVER_EXIT(256) 刷新上一事件类型，避免候选和提示偶发漏读。
            if (A11yState.readerPackage == PKG_TALKMAN) {
                val exit = event(AccessibilityEvent.TYPE_VIEW_HOVER_EXIT)
                exit.packageName = pkg
                exit.className = "android.inputmethodservice.Keyboard\$Key"
                exit.eventTime = now
                m.sendAccessibilityEvent(exit)
            }
            val ev = event(AccessibilityEvent.TYPE_VIEW_HOVER_ENTER)
            ev.packageName = pkg
            ev.className = "android.inputmethodservice.Keyboard\$Key"
            ev.contentDescription = text
            ev.eventTime = now
            m.sendAccessibilityEvent(ev)
        } catch (t: Throwable) { L.hookError("Speaker.reader", t) }
    }
    fun stop() {
        val m = am ?: return
        try {
            if (!m.isEnabled) return
            if (A11yState.readerPackage == PKG_DIANMING && ReaderControl.requested) {
                stopViaDianming()
                return
            }
            val ev = event(AccessibilityEvent.TYPE_VIEW_HOVER_EXIT)
            ev.packageName = pkg
            ev.className = "android.inputmethodservice.Keyboard\$Key"
            ev.eventTime = SystemClock.uptimeMillis()
            m.sendAccessibilityEvent(ev)
        } catch (t: Throwable) { L.hookError("Speaker.stop", t) }
    }
    private fun event(type: Int): AccessibilityEvent = if (Build.VERSION.SDK_INT >= 30) AccessibilityEvent(type)
        else @Suppress("DEPRECATION") AccessibilityEvent.obtain(type)
}
