package io.github.doubaoa11y.hook

import android.content.Context
import android.media.AudioAttributes
import android.os.ParcelFileDescriptor
import io.github.doubaoa11y.SettingsProvider
import io.github.doubaoa11y.SoundEngine
import io.github.doubaoa11y.SoundPlayer
import io.github.doubaoa11y.ui.ZipBackup
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/**
 * 在豆包输入法进程内直接播放音效：
 * - 与设置进程共享 SoundPlayer 低延迟内核，内置音与 ≤ 512 KB 的自定义短音统一走 SoundPool；
 * - 跨进程通过 soundManifest 增量比对摘要，只拉取已绑定且内容变化的自定义音，同目录临时文件 + fd.sync() + renameTo 原子发布；
 * - 触摸热路径零主线程文件 I/O、零跨进程等待；改音量/显示名/无关配置零文件搬运。
 */
object Sound {
    private const val BUILTIN_CACHE_DIR = "sfx_builtin_v1"
    private const val CUSTOM_CACHE_DIR = "sounds_cache"
    private const val MANIFEST_PREFS = "doubaoa11y_sound_manifest"

    private var context: Context? = null
    private val engine = SoundPlayer()
    private val worker = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(8),
        ThreadPoolExecutor.DiscardOldestPolicy(),
    )

    private val missingCustomSlots = ConcurrentHashMap.newKeySet<String>()
    private val syncedSigs = ConcurrentHashMap<String, String>()
    private val readyBuiltins = ConcurrentHashMap<String, File>()
    private val readyCustoms = ConcurrentHashMap<String, File>()
    @Volatile private var lastAudioSig: String? = null

    fun init(c: Context) {
        val app = c.applicationContext ?: c
        context = app
        loadSavedSigs(app)
        lastAudioSig = computeAudioSig()
        worker.execute {
            try {
                ensureBuiltinsMaterialized(app)
                prewarmCurrent(app)
                syncCustomNow(app)
            } catch (t: Throwable) {
                L.hookError("Sound.init", t)
            }
        }
    }

    fun onConfigChanged() {
        val c = context ?: return
        if (!A11yState.moduleOn || !Config.b("soundOn")) {
            lastAudioSig = computeAudioSig()
            stop()
            return
        }
        val sig = computeAudioSig()
        if (sig == lastAudioSig) return
        lastAudioSig = sig
        missingCustomSlots.clear()
        readyCustoms.clear()
        worker.execute {
            try {
                ensureBuiltinsMaterialized(c)
                prewarmCurrent(c)
                syncCustomNow(c)
            } catch (t: Throwable) {
                L.hookError("Sound.onConfigChanged", t)
            }
        }
    }

    fun syncCustomSounds() {
        val c = context ?: return
        if (!A11yState.moduleOn || !Config.b("soundOn")) return
        worker.execute {
            try {
                ensureBuiltinsMaterialized(c)
                syncCustomNow(c)
            } catch (t: Throwable) {
                L.hookError("Sound.syncCustomSounds", t)
            }
        }
    }

    fun play(event: String) {
        if (!A11yState.recording || !Config.b("soundOn")) return
        if (event !in SoundEngine.events) return
        if (context == null) return
        val volume = Config.i("soundVolume").coerceIn(0, 100) / 100f
        if (volume <= 0f) return
        val seq = engine.accept(SoundEngine.priorityOf(event), preview = false)
        if (seq < 0L) return

        val selected = selectedFor(event)
        val fallbackSlot = selected.removePrefix("builtin.").takeIf { it in SoundEngine.slots }
            ?: event.takeIf { it in SoundEngine.slots } ?: "key"
        val fallbackKey = "builtin.$fallbackSlot"
        val fallbackFile = readyBuiltins[fallbackSlot]
        if (fallbackFile == null) rebuild(fallbackKey)
        val usage = wantUsage()
        val guard = { A11yState.recording && Config.b("soundOn") }

        if (!selected.startsWith("builtin.") && ZipBackup.validSlot(selected)) {
            val cached = readyCustoms[selected]?.takeUnless { selected in missingCustomSlots }
            if (cached != null) {
                engine.playFile(
                    seq = seq,
                    key = selected,
                    file = cached,
                    wantUsage = usage,
                    volume = volume,
                    preview = false,
                    fallbackKey = fallbackKey,
                    fallbackFile = fallbackFile,
                    guard = guard,
                    missing = ::rebuild,
                )
            } else {
                // 本地尚无缓存：立刻播已热内置回退音（零延迟），同时后台静默拉取供下次使用
                if (fallbackFile != null) {
                    engine.playFile(
                        seq = seq,
                        key = fallbackKey,
                        file = fallbackFile,
                        wantUsage = usage,
                        volume = volume,
                        preview = false,
                        guard = guard,
                        missing = ::rebuild,
                    )
                }
                if (selected !in missingCustomSlots) rebuild(selected)
            }
            return
        }

        if (fallbackFile != null) {
            engine.playFile(
                seq = seq,
                key = fallbackKey,
                file = fallbackFile,
                wantUsage = usage,
                volume = volume,
                preview = false,
                guard = guard,
                missing = ::rebuild,
            )
        }
    }

    private val rebuildAfter = ConcurrentHashMap<String, Long>()
    private fun rebuild(key: String) {
        val c = context ?: return
        val now = android.os.SystemClock.uptimeMillis()
        if (now < (rebuildAfter[key] ?: 0L)) return
        rebuildAfter[key] = now + 1000
        worker.execute {
            try {
                engine.invalidate(key)
                if (key.startsWith("builtin.")) {
                    val slot = key.removePrefix("builtin.")
                    readyBuiltins.remove(slot)
                    materializeBuiltin(c, slot)?.let {
                        readyBuiltins[slot] = it
                        engine.prewarmFiles(wantUsage(), listOf(key to it))
                    }
                } else {
                    readyCustoms.remove(key)
                    syncCustomNow(c)
                }
            } catch (t: Throwable) { L.hookError("Sound.rebuild", t) }
        }
    }

    fun stop() {
        engine.stop()
    }

    private fun wantUsage(): Int = if (Config.b("soundA11yStream")) {
        AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY
    } else {
        AudioAttributes.USAGE_MEDIA
    }

    private fun computeAudioSig(): String {
        val bindings = SoundEngine.keys.values.joinToString(",") { key ->
            "${Config.s(key + "Id")}:${Config.i(key)}"
        }
        return "${Config.b("soundOn")}|${Config.b("soundA11yStream")}|$bindings"
    }

    private fun selectedFor(event: String): String {
        val key = SoundEngine.keys[event] ?: return "builtin.$event"
        val saved = Config.s(key + "Id")
        if (saved.isNotEmpty()) {
            if (saved.startsWith("builtin.") && saved.removePrefix("builtin.") in SoundEngine.slots) return saved
            if (ZipBackup.validSlot(saved)) return saved
            return "builtin.$event"
        }
        val old = SoundEngine.slots.getOrNull(Config.i(key)) ?: event
        return if (readyCustoms.containsKey(old) && old !in missingCustomSlots) old else "builtin.$old"
    }

    private fun boundCustomIds(c: Context): Set<String> {
        val needed = LinkedHashSet<String>()
        for ((event, key) in SoundEngine.keys) {
            val saved = Config.s(key + "Id")
            if (saved.isNotEmpty()) {
                if (!saved.startsWith("builtin.") && ZipBackup.validSlot(saved)) needed.add(saved)
            } else {
                val old = SoundEngine.slots.getOrNull(Config.i(key)) ?: event
                needed.add(old)
            }
        }
        return needed
    }

    private fun prewarmCurrent(c: Context) {
        if (!Config.b("soundOn")) return
        val usage = wantUsage()
        val items = ArrayList<Pair<String, File>>()
        for (slot in SoundEngine.slots) {
            val f = builtinFile(c, slot)
            if (f != null && f.isFile && f.length() > 100L) {
                readyBuiltins[slot] = f
                items.add("builtin.$slot" to f)
            }
        }
        for (id in boundCustomIds(c)) {
            val f = customFile(c, id)
            if (f.isFile && f.length() in 1L..SoundPlayer.MAX_POOL_FILE_BYTES) {
                readyCustoms[id] = f
                items.add(id to f)
            }
        }
        if (items.isNotEmpty()) engine.prewarmFiles(usage, items)
    }

    private fun builtinFile(c: Context, slot: String): File? {
        val idx = SoundEngine.slots.indexOf(slot)
        if (idx < 0) return null
        return File(File(c.cacheDir, BUILTIN_CACHE_DIR), SoundEngine.assets[idx])
    }

    private fun ensureBuiltinsMaterialized(c: Context) {
        for (slot in SoundEngine.slots) {
            val out = builtinFile(c, slot)
            if (out == null || !out.isFile || out.length() <= 100L) {
                readyBuiltins.remove(slot)
                engine.invalidate("builtin.$slot")
            }
            materializeBuiltin(c, slot)?.let { readyBuiltins[slot] = it }
        }
    }

    private fun materializeBuiltin(c: Context, slot: String): File? {
        val idx = SoundEngine.slots.indexOf(slot)
        if (idx < 0) return null
        val assetName = SoundEngine.assets[idx]
        val out = builtinFile(c, slot) ?: return null
        if (out.isFile && out.length() > 100L) return out

        // 1) 宿主合并后的 assets（LSPatch 本地/集成模式）
        try {
            c.assets.open("sfx/$assetName").use { input ->
                if (writeAtomic(out, minBytes = 101L) { output -> input.copyTo(output) }) return out
            }
        } catch (_: Throwable) {
        }

        // 2) 模块包上下文的 assets（无需模块后台运行，直接读已安装 APK）
        try {
            val moduleCtx = c.createPackageContext("io.github.doubaoa11y", 0)
            moduleCtx.assets.open("sfx/$assetName").use { input ->
                if (writeAtomic(out, minBytes = 101L) { output -> input.copyTo(output) }) return out
            }
        } catch (_: Throwable) {
        }

        // 3) 从 classLoader / PackageManager 找到模块 APK 路径，按 zip 读取
        for (apk in moduleApks(c)) {
            try {
                ZipFile(apk).use { z ->
                    val entry = z.getEntry("assets/sfx/$assetName") ?: return@use
                    z.getInputStream(entry).use { input ->
                        if (writeAtomic(out, minBytes = 101L) { output -> input.copyTo(output) }) return out
                    }
                }
            } catch (_: Throwable) {
            }
        }
        return null
    }

    private fun moduleApks(c: Context): List<String> {
        val out = ArrayList<String>()
        try {
            val src = c.packageManager.getApplicationInfo("io.github.doubaoa11y", 0).sourceDir
            if (!src.isNullOrBlank()) out.add(src)
        } catch (_: Throwable) {
        }
        try {
            var cl: ClassLoader? = Sound::class.java.classLoader
            val baseCls = Class.forName("dalvik.system.BaseDexClassLoader")
            val pathListField = baseCls.getDeclaredField("pathList").apply { isAccessible = true }
            while (cl != null) {
                if (baseCls.isInstance(cl)) {
                    val pathList = pathListField.get(cl)
                    val elements = pathList?.javaClass?.getDeclaredField("dexElements")
                        ?.apply { isAccessible = true }?.get(pathList) as? Array<*>
                    if (elements != null) {
                        for (e in elements) {
                            if (e == null) continue
                            for (fName in arrayOf("path", "zip", "file")) {
                                val v = try {
                                    e.javaClass.getDeclaredField(fName).apply { isAccessible = true }.get(e)
                                } catch (_: Throwable) {
                                    null
                                }
                                val path = (v as? File)?.absolutePath ?: (v as? String)
                                if (!path.isNullOrBlank() && path.endsWith(".apk", true) && path !in out) {
                                    out.add(path)
                                }
                            }
                        }
                    }
                }
                cl = cl.parent
            }
        } catch (_: Throwable) {
        }
        return out
    }

    private fun customFile(c: Context, id: String): File = File(c.filesDir, "$CUSTOM_CACHE_DIR/$id.audio")

    private fun loadSavedSigs(c: Context) {
        try {
            val p = c.getSharedPreferences(MANIFEST_PREFS, Context.MODE_PRIVATE)
            for ((k, v) in p.all) {
                if (v is String) syncedSigs[k] = v
            }
        } catch (_: Throwable) {
        }
    }

    private fun saveSig(c: Context, id: String, sig: String?) {
        try {
            val p = c.getSharedPreferences(MANIFEST_PREFS, Context.MODE_PRIVATE)
            if (sig == null) {
                syncedSigs.remove(id)
                p.edit().remove(id).apply()
            } else {
                syncedSigs[id] = sig
                p.edit().putString(id, sig).apply()
            }
        } catch (_: Throwable) {
        }
    }

    private fun syncCustomNow(c: Context) {
        val needed = boundCustomIds(c)
        if (needed.isEmpty()) return
        val manifest = try {
            c.contentResolver.call(SettingsProvider.URI, "soundManifest", null, null)
        } catch (_: Throwable) {
            null
        }
        val prewarmBatch = ArrayList<Pair<String, File>>()
        for (id in needed) {
            val target = customFile(c, id)
            val remoteSig = manifest?.getString(id)
            if (manifest != null) {
                if (remoteSig == null) {
                    missingCustomSlots.add(id)
                    if (readyCustoms.remove(id) != null) engine.invalidate(id)
                    if (target.exists()) target.delete()
                    if (syncedSigs.containsKey(id)) saveSig(c, id, null)
                    continue
                }
                missingCustomSlots.remove(id)
                if (target.isFile && target.length() > 0L && syncedSigs[id] == remoteSig) {
                    readyCustoms[id] = target
                    continue
                }
                readyCustoms.remove(id)
                engine.invalidate(id)
                val fetched = fetchCustom(c, id, remoteSig)
                if (fetched != null) {
                    readyCustoms[id] = fetched
                    engine.invalidate(id)
                    if (fetched.length() <= SoundPlayer.MAX_POOL_FILE_BYTES) prewarmBatch.add(id to fetched)
                }
            } else {
                // Provider 暂不可用或旧版无 soundManifest：继续保留已有本地缓存，仅缺失时尝试拉取
                if (id in missingCustomSlots) continue
                if (target.isFile && target.length() > 0L) { readyCustoms[id] = target; continue }
                readyCustoms.remove(id)
                val fetched = fetchCustom(c, id, expectedSig = null)
                if (fetched != null) {
                    readyCustoms[id] = fetched
                    engine.invalidate(id)
                    if (fetched.length() <= SoundPlayer.MAX_POOL_FILE_BYTES) prewarmBatch.add(id to fetched)
                }
            }
        }
        if (prewarmBatch.isNotEmpty() && Config.b("soundOn")) {
            engine.prewarmFiles(wantUsage(), prewarmBatch)
        }
    }

    private fun fetchCustom(c: Context, id: String, expectedSig: String?): File? {
        if (!ZipBackup.validSlot(id)) return null
        return try {
            val b = c.contentResolver.call(SettingsProvider.URI, "openSound", id, null) ?: return null
            @Suppress("DEPRECATION")
            val pfd = b.getParcelable<ParcelFileDescriptor>("fd")
            if (pfd == null) {
                missingCustomSlots.add(id)
                return null
            }
            missingCustomSlots.remove(id)
            val sig = b.getString("sig") ?: expectedSig
            val target = customFile(c, id)
            val ok = pfd.use { d ->
                FileInputStream(d.fileDescriptor).use { input ->
                    writeAtomic(target, minBytes = 1L) { output -> input.copyTo(output) }
                }
            }
            if (ok) {
                if (sig != null) saveSig(c, id, sig)
                target
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        }
    }

    /** 同目录临时文件 + fd.sync() + 校验 + renameTo 原子发布（兼容 SELinux，失败保留旧副本） */
    private fun writeAtomic(target: File, minBytes: Long, writer: (FileOutputStream) -> Unit): Boolean {
        val dir = target.parentFile ?: return false
        if (!dir.exists()) dir.mkdirs()
        val temp = File(dir, ".${target.name}.${System.nanoTime()}.tmp")
        return try {
            FileOutputStream(temp).use { out ->
                writer(out)
                out.flush()
                runCatching { out.fd.sync() }
            }
            if (temp.length() < minBytes) {
                temp.delete()
                return false
            }
            if (temp.renameTo(target)) {
                true
            } else {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                true
            }
        } catch (_: Throwable) {
            runCatching { temp.delete() }
            false
        }
    }
}
