package io.github.doubaoa11y

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Point
import android.graphics.Rect
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import android.view.WindowManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 模块进程侧的读屏接口代理（供 [SettingsProvider] 在校验调用方 UID 为豆包输入法后使用）。
 *
 * 豆包 1.5.6 等高 targetSdk 版本在未声明读屏 `<queries>` 时，输入法进程无法直接绑定
 * 天坦读屏的 `tatans.intent.action.IME_SERVICE` 或向解说/点明/保益发送控制请求。
 * 本模块清单声明了主流读屏的 `<queries>`，可作为兜底代理转发，并在豆包进程死亡时自动撤掉穿透。
 */
object ReaderBridge {
    private const val TATANS_PKG = "com.android.tback"
    private const val TATANS_ACTION = "tatans.intent.action.IME_SERVICE"
    private const val TATANS_DESCRIPTOR = "net.tatans.soundback.ITatansImeService"
    private const val TATANS_CONN_DESCRIPTOR = "net.tatans.soundback.ITatansImeConnection"
    private const val TX_ON_INPUT_MODE_CHANGED = 2
    private const val TX_SET_PASS_THROUGH = 3
    private const val TX_PERFORM_ACTION = 9
    private const val TX_SET_IME_CONNECTION = 10
    private const val ACTION_IME_EXPANDED = 10000
    private const val ACTION_IME_COLLAPSED = 10001
    private const val CONN_TX_GET_CLIP = 4
    private const val CONN_TX_IS_SHOWN = 5

    private const val TALKMAN_PKG = "com.nirenr.talkman"
    private const val TALKMAN_SHOW = "com.nirenr.talkman.ACTION_INPUTMETHOD_SHOW"
    private const val TALKMAN_RECT = "com.nirenr.talkman.EXTRA_RECT_DATA"

    private val lock = Any()
    private const val BIND_TIMEOUT_MS = 4000L
    private var appCtx: Context? = null
    private var remote: IBinder? = null
    private var binding = false
    private var bound = false
    private var bindStartedAt = 0L
    private var requestGeneration = 0L
    @Volatile
    private var lastSuppressed = false
    private var waitLatch: CountDownLatch? = null
    private var trackedToken: IBinder? = null

    /** 提供给天坦读屏挂 linkToDeath 的连接对象：模块进程异常退出时天坦读屏会自动清零屏蔽与穿透状态 */
    private val imeConnBinder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) {
                reply?.writeString(TATANS_CONN_DESCRIPTOR)
                return true
            }
            if (code in 1..CONN_TX_IS_SHOWN) {
                data.enforceInterface(TATANS_CONN_DESCRIPTOR)
                reply?.writeNoException()
                when (code) {
                    CONN_TX_GET_CLIP -> reply?.writeString("")
                    CONN_TX_IS_SHOWN -> reply?.writeInt(if (lastSuppressed) 1 else 0)
                }
                return true
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    private val deathRecipient = IBinder.DeathRecipient {
        val ctx = synchronized(lock) { appCtx } ?: return@DeathRecipient
        tatansPassThrough(ctx, Rect(), token = null, disconnect = true, suppress = false)
    }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            synchronized(lock) {
                if (!binding && !bound) return
                remote = service
                binding = false
                if (service != null) transactSetImeConnection(service)
                waitLatch?.countDown()
                waitLatch = null
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            val ctx: Context?
            val wasBound: Boolean
            val latch: CountDownLatch?
            synchronized(lock) {
                ctx = appCtx
                remote = null
                binding = false
                wasBound = bound
                bound = false
                lastSuppressed = false
                latch = waitLatch
                waitLatch = null
            }
            latch?.countDown()
            if (wasBound && ctx != null) {
                runCatching { ctx.unbindService(this) }
            }
        }

        override fun onBindingDied(name: ComponentName?) {
            val ctx: Context?
            val wasBound: Boolean
            val latch: CountDownLatch?
            synchronized(lock) {
                ctx = appCtx
                remote = null
                binding = false
                wasBound = bound
                bound = false
                lastSuppressed = false
                latch = waitLatch
                waitLatch = null
            }
            latch?.countDown()
            if (wasBound && ctx != null) {
                try {
                    ctx.unbindService(this)
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun tatansPassThrough(
        ctx: Context,
        rect: Rect,
        token: IBinder?,
        disconnect: Boolean,
        suppress: Boolean = false,
    ): Bundle {
        val c = ctx.applicationContext ?: ctx
        fun result(bound: Boolean, applied: Boolean) = Bundle().apply {
            putBoolean("bound", bound)
            putBoolean("connected", applied)
            putBoolean("applied", applied)
            putBoolean("suppressed", applied && suppress)
        }
        val session: Long
        val latch: CountDownLatch?
        synchronized(lock) {
            session = ++requestGeneration
            appCtx = c
            trackTokenLocked(token)
            if (disconnect) {
                val b = remote
                if (b != null && !applyTatansState(c, b, Rect(), false)) return result(bound, false)
                if (bound) runCatching { c.unbindService(conn) }
                binding = false
                bound = false
                remote = null
                lastSuppressed = false
                waitLatch?.countDown()
                waitLatch = null
                unlinkTokenLocked()
                return result(false, true)
            }
            val staleDead = remote != null && remote?.isBinderAlive != true
            val bindTimedOut = binding && remote == null &&
                SystemClock.uptimeMillis() - bindStartedAt >= BIND_TIMEOUT_MS
            if (staleDead || bindTimedOut) {
                if (bound) runCatching { c.unbindService(conn) }
                remote = null
                binding = false
                bound = false
                lastSuppressed = false
                waitLatch?.countDown()
                waitLatch = null
            }
            if (!bound && remote == null) {
                binding = true
                bindStartedAt = SystemClock.uptimeMillis()
                waitLatch = CountDownLatch(1)
                bound = try {
                    c.bindService(Intent(TATANS_ACTION).setPackage(TATANS_PKG), conn, Context.BIND_AUTO_CREATE)
                } catch (_: Throwable) { false }
                if (!bound) {
                    binding = false
                    waitLatch = null
                    return result(false, false)
                }
            }
            latch = if (remote == null) waitLatch else null
        }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            try { latch?.await(250, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        synchronized(lock) {
            val b = remote ?: return result(bound, false)
            if (session != requestGeneration) return result(bound, false)
            val applied = applyTatansState(c, b, rect, suppress)
            if (applied) lastSuppressed = suppress
            return result(bound, applied)
        }
    }

    fun talkmanPassThrough(ctx: Context, rect: Rect, pkg: String = TALKMAN_PKG): Bundle {
        val c = ctx.applicationContext ?: ctx
        val target = if (pkg == TALKMAN_PKG || pkg.startsWith("$TALKMAN_PKG.")) pkg else TALKMAN_PKG
        val ok = try {
            val area = if (rect.isEmpty) Rect(-1, 0, 0, 0) else Rect(rect)
            c.sendBroadcast(
                Intent(TALKMAN_SHOW)
                    .putExtra(TALKMAN_RECT, area)
                    .setPackage(target)
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            )
            true
        } catch (_: Throwable) {
            false
        }
        return Bundle().apply { putBoolean("applied", ok) }
    }

    fun readerControl(ctx: Context, pkg: String, on: Boolean, imeWindowOnly: Boolean = false): Bundle = Bundle().apply {
        try {
            ReaderControlTransport.send(ctx.applicationContext ?: ctx, pkg, on, imeWindowOnly)
            putBoolean("applied", true)
        } catch (t: Throwable) {
            putBoolean("applied", false)
            putString("error", "${t.javaClass.simpleName}: ${t.message}")
        }
    }

    fun dianmingSpeak(ctx: Context, text: String): Bundle = Bundle().apply {
        putBoolean("spoken", ReaderControlTransport.speakDianming(ctx.applicationContext ?: ctx, text))
    }

    fun dianmingStop(ctx: Context): Bundle = Bundle().apply {
        ReaderControlTransport.stopDianming(ctx.applicationContext ?: ctx)
        putBoolean("stopped", true)
    }

    private fun trackTokenLocked(token: IBinder?) {
        if (token == null || token === trackedToken) return
        unlinkTokenLocked()
        try {
            token.linkToDeath(deathRecipient, 0)
            trackedToken = token
        } catch (_: Throwable) {
            trackedToken = null
        }
    }

    private fun unlinkTokenLocked() {
        val old = trackedToken ?: return
        trackedToken = null
        try {
            old.unlinkToDeath(deathRecipient, 0)
        } catch (_: Throwable) {
        }
    }

    private fun applyTatansState(ctx: Context?, b: IBinder, rect: Rect, suppress: Boolean): Boolean {
        if (suppress) {
            val fullRect = displayAppSize(ctx) ?: rect
            if (!transactPassThrough(b, fullRect)) return false
            return transactPerformAction(b, ACTION_IME_EXPANDED)
        }
        // 面板打开或撤掉穿透时：先撤穿透、再退出全屏抑制态、再补撤一次，避免天坦仍停留在全屏透传模式
        val ok1 = transactPassThrough(b, rect)
        val reset = !(lastSuppressed || rect.isEmpty) || resetTatansSuppression(b)
        val ok2 = if (rect.isEmpty) transactPassThrough(b, rect) else ok1
        return ok1 && reset && ok2
    }

    private fun resetTatansSuppression(b: IBinder): Boolean {
        val collapsed = transactPerformAction(b, ACTION_IME_COLLAPSED)
        return transactInputModeChanged(b, false) && collapsed
    }

    @Suppress("DEPRECATION")
    private fun displayAppSize(c: Context?): Rect? {
        if (c == null) return null
        return try {
            val wm = c.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return null
            val p = Point()
            wm.defaultDisplay?.getSize(p)
            if (p.x > 0 && p.y > 0) Rect(0, 0, p.x, p.y) else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun transactSetImeConnection(b: IBinder): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(TATANS_DESCRIPTOR)
            data.writeStrongBinder(b)
            data.writeStrongBinder(imeConnBinder)
            if (!b.transact(TX_SET_IME_CONNECTION, data, reply, 0)) return false
            reply.readException()
            true
        } catch (_: Throwable) {
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun transactPerformAction(b: IBinder, action: Int): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(TATANS_DESCRIPTOR)
            data.writeStrongBinder(b)
            data.writeInt(action)
            data.writeString("")
            if (!b.transact(TX_PERFORM_ACTION, data, reply, 0)) return false
            reply.readException()
            true
        } catch (_: Throwable) {
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun transactInputModeChanged(b: IBinder, fullScreen: Boolean): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(TATANS_DESCRIPTOR)
            data.writeStrongBinder(b)
            data.writeInt(if (fullScreen) 1 else 0)
            if (!b.transact(TX_ON_INPUT_MODE_CHANGED, data, reply, 0)) return false
            reply.readException()
            true
        } catch (_: Throwable) {
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun transactPassThrough(b: IBinder, r: Rect): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            val left = if (r.isEmpty) -1 else r.left
            val top = if (r.isEmpty) 0 else r.top
            val right = if (r.isEmpty) 0 else r.right
            val bottom = if (r.isEmpty) 0 else r.bottom
            data.writeInterfaceToken(TATANS_DESCRIPTOR)
            data.writeStrongBinder(b)
            data.writeInt(left)
            data.writeInt(top)
            data.writeInt(right)
            data.writeInt(bottom)
            if (!b.transact(TX_SET_PASS_THROUGH, data, reply, 0)) return false
            reply.readException()
            true
        } catch (_: Throwable) {
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }
}

/** 模块代理和输入法本地共用读屏请求协议。 */
internal object ReaderControlTransport {
    const val DIANMING = "com.dianming.phoneapp"
    private const val DIANMING_ACTION = "$DIANMING.SpeakServiceForApp"
    private const val DIANMING_DESCRIPTOR = "com.dianming.phoneapp.ISpeakService"
    private const val DIANMING_TX_CLEAR_SPEAK = 4
    private const val DIANMING_TX_SET_BOOL = 23
    private const val DIANMING_TX_SPEAK4 = 39
    private const val DIANMING_TX_IME_PASSTHROUGH = 53
    private const val DIANMING_TX_SPEAK3 = 57
    private const val DIANMING_KEY_CLOSED = "TouchExplorationClosed"
    val CONTROL_PACKAGES = setOf("com.bjbyhd.voiceback", "com.bjbyhd.screenreader", DIANMING)

    private const val DM_LEGACY = -1
    private const val DM_BIND_TIMEOUT_MS = 4000L
    private val dmLock = Any()
    private var dmAppCtx: Context? = null
    private var dmRemote: IBinder? = null
    private var dmBinding = false
    private var dmBound = false
    private var dmBindStartedAt = 0L
    private var dmLatch: CountDownLatch? = null

    private val dmConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            synchronized(dmLock) {
                dmRemote = service
                dmBinding = false
                dmLatch?.countDown()
                dmLatch = null
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            val ctx: Context?
            val wasBound: Boolean
            val latch: CountDownLatch?
            synchronized(dmLock) {
                ctx = dmAppCtx
                dmRemote = null
                dmBinding = false
                wasBound = dmBound
                dmBound = false
                latch = dmLatch
                dmLatch = null
            }
            latch?.countDown()
            if (wasBound && ctx != null) {
                runCatching { ctx.unbindService(this) }
            }
        }

        override fun onBindingDied(name: ComponentName?) {
            val ctx: Context?
            val wasBound: Boolean
            val latch: CountDownLatch?
            synchronized(dmLock) {
                ctx = dmAppCtx
                dmRemote = null
                dmBinding = false
                wasBound = dmBound
                dmBound = false
                latch = dmLatch
                dmLatch = null
            }
            latch?.countDown()
            if (wasBound && ctx != null) {
                runCatching { ctx.unbindService(this) }
            }
        }
    }

    fun send(c: Context, pkg: String, on: Boolean, imeWindowOnly: Boolean = false) {
        require(pkg in CONTROL_PACKAGES) { "不支持的读屏包名" }
        if (pkg == DIANMING) {
            sendDianming(c, on, imeWindowOnly)
        } else {
            c.sendBroadcast(
                Intent("com.bjbyhd.action.TOUCH_EXPLORATION")
                    .setPackage(pkg)
                    .putExtra("exploration_state", on)
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND or Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            )
        }
    }

    /**
     * 新版点明读屏（Android 11+ / 15.10+）通过绑定 SpeakServiceForApp 调用：
     * - 半屏模式（imeWindowOnly=true）：调用 ISpeakService tx=53 仅穿透 TYPE_INPUT_METHOD 键盘窗口，
     *   键盘上方的 App 界面保留点明正常触摸浏览；
     * - 全屏模式（imeWindowOnly=false）：调用 tx=23 ("TouchExplorationClosed", true) 整屏穿透；
     * - 恢复（on=true）：按已启用的通道清除穿透，旧版无通道记录时同时复核两者。
     */
    private fun sendDianming(c: Context, on: Boolean, imeWindowOnly: Boolean) {
        // 在执行请求的进程保存通道。进程重启后仍需按原通道恢复。
        val prefs = c.getSharedPreferences("dm_transport", Context.MODE_PRIVATE)
        val binder = dianmingBinder(c)
        synchronized(dmLock) {
            val previous = prefs.getInt("channel", 0)
            if (on && previous == DM_LEGACY) {
                startDianmingLegacy(c, true)
            } else if (on) {
                checkNotNull(binder) { "点明绑定未完成" }
                val half = previous == DIANMING_TX_IME_PASSTHROUGH
                val full = previous == DIANMING_TX_SET_BOOL
                // 旧版恢复记录没有通道信息，两个通道都要确认。
                val halfCleared = full || transactDianmingImePassthrough(binder, false)
                val fullCleared = half || transactDianmingClosed(binder, false)
                check(halfCleared && fullCleared) { "点明穿透通道未恢复" }
            } else {
                if (previous == DM_LEGACY) {
                    if (!imeWindowOnly) {
                        startDianmingLegacy(c, false)
                        return
                    }
                    startDianmingLegacy(c, true)
                }
                if (imeWindowOnly && previous == DIANMING_TX_SET_BOOL)
                    check(binder != null && transactDianmingClosed(binder, false))
                if (!imeWindowOnly && previous == DIANMING_TX_IME_PASSTHROUGH)
                    check(binder != null && transactDianmingImePassthrough(binder, false))
                val channel = when {
                    imeWindowOnly -> {
                        check(binder != null && transactDianmingImePassthrough(binder, true)) { "点明键盘区域穿透未生效" }
                        DIANMING_TX_IME_PASSTHROUGH
                    }
                    binder != null && transactDianmingClosed(binder, true) -> DIANMING_TX_SET_BOOL
                    else -> {
                        check(!dmBinding && previous != DIANMING_TX_SET_BOOL) { "点明接口尚未就绪" }
                        startDianmingLegacy(c, false)
                        DM_LEGACY
                    }
                }
                prefs.edit().putInt("channel", channel).commit()
                return
            }
            prefs.edit().remove("channel").commit()
        }
    }

    // 连接回调只公布 Binder。超时或主线程不能等待时，由策略重新发起，
    // 不缓存穿透请求，避免隐藏后绑定成功或重连时执行旧命令。
    private fun dianmingBinder(c: Context): IBinder? {
        val latch = synchronized(dmLock) {
            val existing = dmRemote
            if (existing != null && existing.isBinderAlive) return existing
            val staleDead = existing != null
            val bindTimedOut = dmBinding &&
                SystemClock.uptimeMillis() - dmBindStartedAt >= DM_BIND_TIMEOUT_MS
            if (staleDead || bindTimedOut) {
                val oldCtx = dmAppCtx
                if (dmBound && oldCtx != null) runCatching { oldCtx.unbindService(dmConn) }
                dmRemote = null
                dmBinding = false
                dmBound = false
                dmLatch?.countDown()
                dmLatch = null
            }
            if (!dmBinding) {
                val app = c.applicationContext ?: c
                dmAppCtx = app
                dmBindStartedAt = SystemClock.uptimeMillis()
                dmLatch = CountDownLatch(1)
                dmBinding = try {
                    app.bindService(Intent(DIANMING_ACTION).setPackage(DIANMING), dmConn, Context.BIND_AUTO_CREATE)
                } catch (_: Throwable) { false }
                dmBound = dmBinding
                if (!dmBinding) dmLatch = null
            }
            dmLatch
        }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            try { latch?.await(200, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        return synchronized(dmLock) { dmRemote?.takeIf { it.isBinderAlive } }
    }

    private fun transactDianmingImePassthrough(b: IBinder, enable: Boolean): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DIANMING_DESCRIPTOR)
            data.writeInt(if (enable) 1 else 0)
            val ok = b.transact(DIANMING_TX_IME_PASSTHROUGH, data, reply, 0)
            if (ok) reply.readException()
            ok
        } catch (_: Throwable) {
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    /** 点明处于 TouchExplorationClosed 穿透态时会静默无障碍事件播报，优先走 tx=39 主语音库通道，失败再回退 tx=57 */
    fun speakDianming(c: Context, text: String): Boolean {
        if (text.isEmpty()) return false
        val b = synchronized(dmLock) { dmRemote } ?: return false
        if (transactDianmingSpeak4(b, text)) return true
        return transactDianmingSpeak3(b, text)
    }

    fun stopDianming(c: Context) {
        val b = synchronized(dmLock) { dmRemote } ?: return
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DIANMING_DESCRIPTOR)
            if (b.transact(DIANMING_TX_CLEAR_SPEAK, data, reply, 0)) reply.readException()
        } catch (_: Throwable) {
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun transactDianmingSpeak3(b: IBinder, text: String): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DIANMING_DESCRIPTOR)
            data.writeString(text)
            data.writeInt(0)
            data.writeStrongBinder(null)
            val ok = b.transact(DIANMING_TX_SPEAK3, data, reply, 0)
            if (ok) reply.readException()
            ok
        } catch (_: Throwable) {
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun transactDianmingSpeak4(b: IBinder, text: String): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DIANMING_DESCRIPTOR)
            data.writeInt(0)
            data.writeString(text)
            data.writeInt(0)
            data.writeStrongBinder(null)
            val ok = b.transact(DIANMING_TX_SPEAK4, data, reply, 0)
            if (ok) reply.readException()
            ok
        } catch (_: Throwable) {
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun transactDianmingClosed(b: IBinder, closed: Boolean): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DIANMING_DESCRIPTOR)
            data.writeString(DIANMING_KEY_CLOSED)
            data.writeInt(if (closed) 1 else 0)
            val ok = b.transact(DIANMING_TX_SET_BOOL, data, reply, 0)
            if (ok) reply.readException()
            ok
        } catch (_: Throwable) {
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun startDianmingLegacy(c: Context, on: Boolean) {
        val intent = Intent(DIANMING_ACTION).setPackage(DIANMING)
            .putExtra("TouchExplorationMode", if (on) 1 else 0)
            .putExtra("notifyInput", true)
        val errors = mutableListOf<String>()
        val resolved = try {
            c.packageManager.resolveService(intent, 0)?.serviceInfo?.let {
                ComponentName(it.packageName, it.name)
            }
        } catch (t: Throwable) {
            errors.add("解析服务：${t.javaClass.simpleName}: ${t.message}")
            null
        }
        val fallback = ComponentName(DIANMING, DIANMING_ACTION)
        for (component in listOf(resolved, fallback).distinct()) {
            val name = component?.className ?: "按 action 启动"
            try {
                if (c.startService(Intent(intent).setComponent(component)) != null) return
                errors.add("$name 返回 null")
            } catch (t: Throwable) {
                errors.add("$name：${t.javaClass.simpleName}: ${t.message}")
            }
        }
        error("点明控制服务启动失败：${errors.joinToString("；")}")
    }
}
