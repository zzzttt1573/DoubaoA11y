package io.github.doubaoa11y

import android.content.Context
import android.media.AudioAttributes
import java.io.File

/** 用户确认的自制内置音频；用户覆盖仅保存在模块私有目录。与豆包进程共享 SoundPlayer 播放内核。 */
object SoundEngine {
    val events = linkedMapOf(
        "key" to "触摸按键",
        "gesture" to "手势成功",
        "boundary" to "边界或操作失败",
        "double" to "双击或编辑选项",
        "scroll" to "翻页、切键盘或候选",
        "voice" to "语音开始",
    )
    val slots = listOf("key", "boundary", "gesture", "double", "scroll", "voice")
    val assets = listOf("light_tap.ogg", "end_cue.ogg", "swipe_cue.ogg", "double_tap.ogg", "page_turn.ogg", "record_start.wav")
    val keys = mapOf(
        "key" to "sfxKey",
        "boundary" to "sfxFail",
        "gesture" to "sfxGesture",
        "double" to "sfxDouble",
        "scroll" to "sfxScroll",
        "voice" to "sfxVoice",
    )
    val labels = listOf("轻触声", "结束提示声", "滑动提示声", "双击声", "翻页声", "起录提示声")

    private val engine = SoundPlayer()

    fun priorityOf(event: String): Int = when (event) {
        "voice" -> SoundPlayer.PRIORITY_VOICE
        "boundary" -> SoundPlayer.PRIORITY_ALERT
        else -> SoundPlayer.PRIORITY_NORMAL
    }

    fun file(c: Context, id: String): File {
        require(io.github.doubaoa11y.ui.ZipBackup.validSlot(id))
        return File(c.filesDir, "sounds/$id.audio")
    }

    fun imports(c: Context) = io.github.doubaoa11y.ui.ZipBackup.audioFiles(File(c.filesDir, "sounds"))

    fun names(c: Context): org.json.JSONObject = try {
        org.json.JSONObject(c.getSharedPreferences(ConfigSpec.SETTINGS_PREFS, 0).getString("soundNames", "{}") ?: "{}")
    } catch (_: org.json.JSONException) {
        org.json.JSONObject()
    }

    fun label(c: Context, id: String): String {
        if (id.startsWith("builtin.")) {
            val idx = slots.indexOf(id.removePrefix("builtin."))
            return if (idx >= 0) labels[idx] else "内置音效"
        }
        return names(c).optString(id).ifBlank {
            val idx = slots.indexOf(id)
            if (idx >= 0) "导入的" + labels[idx] else "导入音频"
        }
    }

    fun selection(c: Context, event: String): String {
        val p = c.getSharedPreferences(ConfigSpec.SETTINGS_PREFS, 0)
        val key = keys.getValue(event)
        val saved = p.getString(key + "Id", "").orEmpty()
        if (saved.isNotEmpty()) {
            if (saved.startsWith("builtin.") && saved.removePrefix("builtin.") in slots) return saved
            if (io.github.doubaoa11y.ui.ZipBackup.validSlot(saved) && file(c, saved).isFile) return saved
            return "builtin.$event"
        }
        val old = slots.getOrNull(p.getInt(key, slots.indexOf(event))) ?: event
        return if (file(c, old).isFile) old else "builtin.$old"
    }

    fun volumePercent(c: Context): Int =
        c.getSharedPreferences(ConfigSpec.SETTINGS_PREFS, Context.MODE_PRIVATE).getInt("soundVolume", 50).coerceIn(0, 100)

    fun wantUsage(c: Context): Int {
        val prefs = c.getSharedPreferences(ConfigSpec.SETTINGS_PREFS, Context.MODE_PRIVATE)
        return if (prefs.getBoolean("soundA11yStream", false)) {
            AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY
        } else {
            AudioAttributes.USAGE_MEDIA
        }
    }

    fun invalidate(id: String) {
        engine.invalidate(id)
    }

    fun prewarm(c: Context) {
        val app = c.applicationContext ?: c
        val usage = wantUsage(app)
        engine.prewarmAssets(
            usage,
            slots.mapIndexed { idx, slot ->
                "builtin.$slot" to { app.assets.openFd("sfx/${assets[idx]}") }
            },
        )
        val boundFiles = keys.keys.map { selection(app, it) }
            .filter { !it.startsWith("builtin.") && io.github.doubaoa11y.ui.ZipBackup.validSlot(it) }
            .distinct()
            .map { id -> id to file(app, id) }
            .filter { it.second.isFile }
        if (boundFiles.isNotEmpty()) engine.prewarmFiles(usage, boundFiles)
    }

    fun play(c: Context, event: String, preview: Boolean = false, rawSlot: Boolean = false): Boolean {
        if (!rawSlot && event !in events) return false
        val app = c.applicationContext ?: c
        val prefs = app.getSharedPreferences(ConfigSpec.SETTINGS_PREFS, Context.MODE_PRIVATE)
        if (!preview && (!prefs.getBoolean("moduleOn", true) || !prefs.getBoolean("soundOn", false))) return false
        val volume = prefs.getInt("soundVolume", 50).coerceIn(0, 100) / 100f
        if (volume <= 0f) return true
        val priority = if (rawSlot) SoundPlayer.PRIORITY_NORMAL else priorityOf(event)
        val seq = engine.accept(priority, preview)
        if (seq < 0L) return true
        val selected = if (rawSlot) event else selection(app, event)
        val slot = selected.removePrefix("builtin.").takeIf { it in slots }
            ?: event.takeIf { it in slots } ?: "key"
        val usage = wantUsage(app)
        val guard: (() -> Boolean)? = if (preview) null else {
            { prefs.getBoolean("moduleOn", true) && prefs.getBoolean("soundOn", false) }
        }
        val custom = if (!selected.startsWith("builtin.") && io.github.doubaoa11y.ui.ZipBackup.validSlot(selected)) {
            file(app, selected)
        } else null
        if (custom?.isFile == true) {
            engine.playFile(
                seq = seq,
                key = selected,
                file = custom,
                wantUsage = usage,
                volume = volume,
                preview = preview,
                guard = guard,
            )
        } else {
            val idx = slots.indexOf(slot).coerceAtLeast(0)
            engine.playAsset(
                seq = seq,
                key = "builtin.$slot",
                opener = { app.assets.openFd("sfx/${assets[idx]}") },
                wantUsage = usage,
                volume = volume,
                guard = guard,
            )
        }
        return true
    }

    /** 试听外部音频文件（导入列表预听） */
    fun previewFile(c: Context, target: File): Boolean {
        if (!target.isFile) return false
        val app = c.applicationContext ?: c
        val volume = volumePercent(app) / 100f
        if (volume <= 0f) return false
        val seq = engine.accept(SoundPlayer.PRIORITY_NORMAL, preview = true)
        engine.previewExternalFile(seq, target, wantUsage(app), volume)
        return true
    }

    fun stop() {
        engine.stop()
    }
}
