package io.github.doubaoa11y.hook

import android.content.Context
import io.github.doubaoa11y.BootGuardPolicy
import io.github.doubaoa11y.ConfigSpec
import java.io.File
import java.io.FileOutputStream

/**
 * 进程级启动看门狗：在 HookEntry 最早阶段记录主输入法进程启动计数。
 * 连续闪退达到阈值后自动熔断为安全模式（跳过业务 Hook，仅保留日志采集与状态/日志广播），
 * 让键盘恢复可弹出，且用户可直接在模块首页一键复制 Android 11+ 系统保存的崩溃日志与 Tombstone。
 */
object BootGuard {
    private const val FILE_NAME = "doubao_a11y_boot_guard.txt"
    private val lock = Any()

    @Volatile
    var active = false
        private set

    @Volatile
    var reason = ""
        private set

    @Volatile
    private var stateFile: File? = null

    /**
     * 在 HookEntry.handleLoadPackage 早期调用。
     * 仅主输入法进程参与失败计数；子进程（如 :Setting）只跟随读取安全模式状态，避免误计数。
     */
    fun onProcessStart(dataDirPath: String?, processName: String?): Boolean {
        if (dataDirPath.isNullOrBlank()) return false
        return synchronized(lock) {
            try {
                val filesDir = File(dataDirPath, "files")
                val file = File(filesDir, FILE_NAME)
                stateFile = file
                val prev = readState(file)
                val ver = ConfigSpec.MODULE_VERSION_CODE
                if (processName != ConfigSpec.TARGET_PACKAGE) {
                    val subSafe = BootGuardPolicy.isSubProcessSafeMode(prev, ver)
                    active = subSafe
                    reason = if (subSafe) prev?.reason.orEmpty() else ""
                    return@synchronized subSafe
                }
                val now = System.currentTimeMillis()
                val decision = BootGuardPolicy.onMainProcessStart(prev, ver, now)
                writeStateAtomic(file, decision.next)
                active = decision.enterSafeMode
                reason = decision.next.reason
                if (decision.enterSafeMode) {
                    L.w("BootGuard 触发防闪退安全模式：${reason.ifEmpty { "连续启动失败" }}（版本=$ver）")
                }
                decision.enterSafeMode
            } catch (t: Throwable) {
                L.hookError("BootGuard.onProcessStart", t)
                active = false
                reason = ""
                false
            }
        }
    }

    /** 正常模式下 ImeService 存活满 5 秒后调用，清零连续失败计数。 */
    fun markHealthy(ctx: Context? = null) {
        synchronized(lock) {
            if (active) return
            try {
                val file = resolveFile(ctx) ?: return
                val prev = readState(file)
                val next = BootGuardPolicy.onHealthy(prev, ConfigSpec.MODULE_VERSION_CODE, System.currentTimeMillis())
                writeStateAtomic(file, next)
            } catch (t: Throwable) {
                L.hookError("BootGuard.markHealthy", t)
            }
        }
    }

    /** 用户在首页点击“退出安全模式重试”时重置安全模式标记，下次重启豆包即恢复完整模式。 */
    fun exitSafeMode(ctx: Context? = null): Boolean {
        return synchronized(lock) {
            try {
                val file = resolveFile(ctx) ?: return@synchronized false
                val next = BootGuardPolicy.onExitSafeMode(ConfigSpec.MODULE_VERSION_CODE, System.currentTimeMillis())
                writeStateAtomic(file, next)
                reason = ""
                true
            } catch (t: Throwable) {
                L.hookError("BootGuard.exitSafeMode", t)
                false
            }
        }
    }

    private fun resolveFile(ctx: Context?): File? {
        stateFile?.let { return it }
        val d = ctx?.filesDir ?: return null
        return File(d, FILE_NAME).also { stateFile = it }
    }

    private fun readState(file: File): BootGuardPolicy.State? {
        if (!file.isFile || !file.canRead()) return null
        return runCatching { BootGuardPolicy.decode(file.readText(Charsets.UTF_8)) }.getOrNull()
    }

    /** 原子落盘：临时文件 + fd.sync() + 同目录 renameTo（禁用 Files.createLink 避免 SELinux 拦截）。 */
    private fun writeStateAtomic(target: File, state: BootGuardPolicy.State) {
        val dir = target.parentFile ?: return
        if (!dir.exists() && !dir.mkdirs()) return
        val content = BootGuardPolicy.encode(state).toByteArray(Charsets.UTF_8)
        val tmp = File(dir, "$FILE_NAME.tmp.${android.os.Process.myPid()}")
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(content)
                fos.flush()
                fos.fd.sync()
            }
            if (!tmp.renameTo(target)) {
                target.delete()
                if (!tmp.renameTo(target)) {
                    FileOutputStream(target).use { fos ->
                        fos.write(content)
                        fos.flush()
                        fos.fd.sync()
                    }
                }
            }
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }
}
