package io.github.doubaoa11y.hook

import android.content.Context
import android.os.Build
import com.reandroid.arsc.chunk.xml.AndroidManifestBlock
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.callbacks.XC_LoadPackage
import io.github.doubaoa11y.ConfigSpec
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipFile

/** 模块入口（assets/xposed_init） */
class HookEntry : IXposedHookLoadPackage {
    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != ConfigSpec.TARGET_PACKAGE) return
        if (installed) return
        installed = true
        try {
            val hostVer = resolveHostVersion(lpparam)
            if (hostVer != null && ConfigSpec.isOfficialA11yDoubao(hostVer.first, hostVer.second)) {
                L.w("检测到豆包输入法 ${hostVer.second.ifEmpty { hostVer.first.toString() }}（${hostVer.first}）>= ${ConfigSpec.MIN_OFFICIAL_A11Y_VERSION_NAME}，官方已内置无障碍，跳过全部 hook 安装")
                return
            }
            L.i("加载到进程 ${lpparam.processName}，开始安装 hook")
            val cl = lpparam.classLoader
            installStep("MetasecCompat.install") { MetasecCompat.install(lpparam) }
            installStep("NativeBackup.installEarlyRestoreHook") { NativeBackup.installEarlyRestoreHook(lpparam.appInfo?.dataDir) }
            installStep("KeyboardViewHooks.install") { KeyboardViewHooks.install(cl) }
            installStep("JniHooks.install") { JniHooks.install(cl) }
            installStep("ServiceHooks.install") { ServiceHooks.install(cl) }
            installStep("InputHooks.install") { InputHooks.install() }
            installStep("InputHooks.installInner") { InputHooks.installInner(cl) }
            installStep("ViewA11yHooks.install") { ViewA11yHooks.install() }
            installStep("Voice.install") { Voice.install() }
            installStep("Candidates.install") { Candidates.install() }
            installStep("CustomToolbar.install") { CustomToolbar.install() }
            installStep("ToolbarInject.install") { ToolbarInject.install(cl) }
            installStep("EditHooks.install") { EditHooks.install(cl) }
            installStep("StepSlider.install") { StepSlider.install(cl) }
            installStep("Doubao157Hooks.install") { Doubao157Hooks.install(cl) }
            // 豆包自己的设置页在 :Setting 进程，只在那里补开关、复选框、滑块的无障碍信息
            if (lpparam.processName == ConfigSpec.TARGET_PACKAGE + ":Setting") installStep("NativeSettingsA11y.install") { NativeSettingsA11y.install(cl) }
            L.i("hook 安装结束：${Hooker.summary()}")
            val d = Hooker.details()
            if (d.isNotBlank()) L.w("hook 问题明细：\n$d")
        } catch (t: Throwable) {
            L.e("安装 hook 出错（输入法不受影响）", t)
        }
    }

    /**
     * 安全读取宿主豆包版本，禁止触碰豆包自身的任何类（避免提前触发 <clinit>）。
     * 优先走系统上下文 PackageManager，失败时回退直接读取 APK 内的二进制 AndroidManifest.xml。
     */
    private fun resolveHostVersion(lpparam: XC_LoadPackage.LoadPackageParam): Pair<Long, String>? {
        readVersionViaSystemContext()?.let { return it }
        val apkPath = lpparam.appInfo?.sourceDir ?: return null
        return readVersionFromApk(apkPath)
    }

    private fun readVersionViaSystemContext(): Pair<Long, String>? {
        return try {
            val atCls = Class.forName("android.app.ActivityThread")
            val at = atCls.getDeclaredMethod("currentActivityThread").invoke(null) ?: return null
            val sysCtx = atCls.getDeclaredMethod("getSystemContext").invoke(at) as? Context ?: return null
            val pi = sysCtx.packageManager.getPackageInfo(ConfigSpec.TARGET_PACKAGE, 0)
            val code = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
            code to (pi.versionName ?: "")
        } catch (_: Throwable) {
            null
        }
    }

    private fun readVersionFromApk(apkPath: String): Pair<Long, String>? {
        return try {
            val file = File(apkPath)
            if (!file.isFile || !file.canRead()) return null
            ZipFile(file).use { zf ->
                val entry = zf.getEntry("AndroidManifest.xml") ?: return null
                val raw = zf.getInputStream(entry).use { it.readBytes() }
                val manifest = AndroidManifestBlock().apply { readBytes(ByteArrayInputStream(raw)) }
                val code = (manifest.versionCode ?: 0).toLong()
                val name = manifest.versionName ?: ""
                if (code == 0L && name.isEmpty()) null else (code to name)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private inline fun installStep(name: String, install: () -> Unit) {
        try { install() } catch (t: Throwable) { L.hookError("安装 $name", t) }
    }

    companion object {
        @Volatile
        private var installed = false
    }
}
