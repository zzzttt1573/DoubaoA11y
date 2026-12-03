package io.github.doubaoa11y

import android.content.res.AssetFileDescriptor
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.SoundPool
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File

/**
 * 统一的低延迟音效播放内核（供设置进程 SoundEngine 与豆包进程 Sound 共用）：
 * - 内置音效与 ≤ 512 KB 的自定义短音频统一预热到 SoundPool，触摸热路径零 I/O、零 prepareAsync；
 * - 超大自定义音频或 SoundPool 加载失败时自动降级到 MediaPlayer；
 * - 支持按事件语义分级节流与抢占（voice 起录保护 > boundary 边界/失败穿透 > 普通事件 35ms 合并）；
 * - 切音频流（媒体 / 无障碍）时用版本号隔离旧回调并预热常用音频；改音量不重建池。
 */
class SoundPlayer {
    companion object {
        const val PRIORITY_NORMAL = 1
        const val PRIORITY_ALERT = 2
        const val PRIORITY_VOICE = 3

        /** SoundPool 适合加载的自定义短音频上限（512 KB，避免解码后超出 SoundPool 1 MB 缓冲区） */
        const val MAX_POOL_FILE_BYTES = 512L * 1024L
        private const val NORMAL_THROTTLE_MS = 35L
        private const val VOICE_PROTECT_MS = 150L
        private const val PENDING_EXPIRE_MS = 250L
        private const val MEDIA_PLAYER_TIMEOUT_MS = 5500L
    }

    private data class PendingPlay(
        val key: String,
        val soundId: Int,
        val volume: Float,
        val at: Long,
        val seq: Long,
        val generation: Long,
    )

    private val main = Handler(Looper.getMainLooper())
    private var pool: SoundPool? = null
    private var player: MediaPlayer? = null
    private var usage = -1
    private var poolGeneration = 0L

    private val soundIds = HashMap<String, Int>()
    private val readyIds = HashSet<Int>()
    private val failedKeys = HashSet<String>()
    private var activeStreamId = 0
    private var pending: PendingPlay? = null

    @Volatile private var sequence = 0L
    private var lastPlayAt = 0L
    private var lastPriority = 0

    /**
     * 按语义检查节流与抢占。返回 true 表示允许本次播放。
     * - preview=true 不受节流限制；
     * - voice（起录音）可抢占普通/边界音，并开启 150ms 保护期；
     * - boundary（边界/失败音）可穿透普通事件的 35ms 节流；
     * - 普通事件在 35ms 内或起录保护期内直接合并丢弃。
     */
    @Synchronized
    fun accept(priority: Int, preview: Boolean): Long {
        if (!preview) {
            val now = SystemClock.uptimeMillis()
            val elapsed = now - lastPlayAt
            when {
                priority >= PRIORITY_VOICE -> {
                    if (lastPriority >= PRIORITY_VOICE && elapsed < NORMAL_THROTTLE_MS) return -1L
                }
                priority >= PRIORITY_ALERT -> {
                    if (lastPriority >= PRIORITY_VOICE && elapsed < VOICE_PROTECT_MS) return -1L
                    if (lastPriority >= PRIORITY_ALERT && elapsed < NORMAL_THROTTLE_MS) return -1L
                }
                else -> {
                    if (lastPriority >= PRIORITY_VOICE && elapsed < VOICE_PROTECT_MS) return -1L
                    if (elapsed < NORMAL_THROTTLE_MS) return -1L
                }
            }
            lastPlayAt = now
            lastPriority = priority
        }
        return ++sequence
    }

    /** 预热一组文件到当前 usage 的 SoundPool（在主线程执行，SoundPool.load 本身异步解码） */
    fun prewarmFiles(wantUsage: Int, items: List<Pair<String, File>>) {
        runOnMain {
            try {
                ensurePool(wantUsage)
                val p = pool ?: return@runOnMain
                for ((key, file) in items) {
                    if (soundIds.containsKey(key) || key in failedKeys) continue
                    if (!file.isFile || file.length() !in 1L..MAX_POOL_FILE_BYTES) continue
                    val id = p.load(file.absolutePath, 1)
                    if (id != 0) soundIds[key] = id else failedKeys.add(key)
                }
            } catch (_: Throwable) {
            }
        }
    }

    /** 预热一组 AssetFileDescriptor 到当前 usage 的 SoundPool（设置进程直接读 assets 用） */
    fun prewarmAssets(wantUsage: Int, items: List<Pair<String, () -> AssetFileDescriptor?>>) {
        runOnMain {
            try {
                ensurePool(wantUsage)
                val p = pool ?: return@runOnMain
                for ((key, opener) in items) {
                    if (soundIds.containsKey(key) || key in failedKeys) continue
                    val afd = try { opener() } catch (_: Throwable) { null } ?: continue
                    val id = afd.use { p.load(it, 1) }
                    if (id != 0) soundIds[key] = id else failedKeys.add(key)
                }
            } catch (_: Throwable) {
            }
        }
    }

    /** 失效某个自定义音的已加载缓存（导入替换、删除或同步更新后调用） */
    fun invalidate(key: String) {
        runOnMain {
            failedKeys.remove(key)
            val id = soundIds.remove(key) ?: return@runOnMain
            readyIds.remove(id)
            if (pending?.key == key) pending = null
            try {
                pool?.unload(id)
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * 播放本地文件（自定义或已提取内置音）：
     * - 优先走 SoundPool 热播放；
     * - 未就绪时：非试听且存在已就绪的回退音则立即播放回退音（并后台继续加载目标音供下次使用），否则挂起等待加载完成（250ms 内有效）；
     * - 超过 512 KB 或 SoundPool 加载失败时自动降级 MediaPlayer。
     */
    fun playFile(
        seq: Long,
        key: String,
        file: File,
        wantUsage: Int,
        volume: Float,
        preview: Boolean,
        fallbackKey: String? = null,
        fallbackFile: File? = null,
        guard: (() -> Boolean)? = null,
        missing: ((String) -> Unit)? = null,
    ) {
        runOnMain {
            if (seq != sequence) return@runOnMain
            if (guard != null && !guard()) {
                stopNow()
                return@runOnMain
            }
            val ready = soundIds[key]
            if (usage == wantUsage && ready != null && ready in readyIds) {
                stopPlaybackOnly()
                activeStreamId = pool?.play(ready, volume, volume, 1, 0, 1f) ?: 0
                if (activeStreamId != 0) return@runOnMain
            }
            if (!file.isFile || file.length() <= 0L) {
                missing?.invoke(key)
                if (fallbackKey != null && fallbackFile != null && !fallbackFile.isFile) missing?.invoke(fallbackKey)
                if (fallbackKey != null && fallbackFile != null && fallbackFile.isFile) {
                    playFileNow(seq, fallbackKey, fallbackFile, wantUsage, volume, preview, null, null)
                }
                return@runOnMain
            }
            playFileNow(seq, key, file, wantUsage, volume, preview, fallbackKey, fallbackFile)
        }
    }

    /** 直接播放 APK Asset（设置页内置音试听） */
    fun playAsset(
        seq: Long,
        key: String,
        opener: () -> AssetFileDescriptor?,
        wantUsage: Int,
        volume: Float,
        guard: (() -> Boolean)? = null,
    ) {
        runOnMain {
            if (seq != sequence) return@runOnMain
            if (guard != null && !guard()) {
                stopNow()
                return@runOnMain
            }
            try {
                stopPlaybackOnly()
                ensurePool(wantUsage)
                val p = pool ?: return@runOnMain
                val existing = soundIds[key]
                if (existing != null) {
                    if (existing in readyIds) {
                        activeStreamId = p.play(existing, volume, volume, 1, 0, 1f)
                    } else {
                        pending = PendingPlay(key, existing, volume, SystemClock.uptimeMillis(), seq, poolGeneration)
                    }
                    return@runOnMain
                }
                val afd = opener() ?: return@runOnMain
                val id = afd.use { p.load(it, 1) }
                if (id != 0) {
                    soundIds[key] = id
                    pending = PendingPlay(key, id, volume, SystemClock.uptimeMillis(), seq, poolGeneration)
                }
            } catch (_: Throwable) {
                pending = null
            }
        }
    }

    /** 仅用 MediaPlayer 试听外部未入库文件（避免把临时试听文件塞进 SoundPool） */
    fun previewExternalFile(seq: Long, file: File, wantUsage: Int, volume: Float) {
        runOnMain {
            if (seq != sequence) return@runOnMain
            if (!file.isFile || file.length() <= 0L) return@runOnMain
            playWithMediaPlayer(seq, file, wantUsage, volume, null, null)
        }
    }

    fun stop() {
        sequence++
        runOnMain { stopNow() }
    }

    private fun playFileNow(
        seq: Long,
        key: String,
        file: File,
        wantUsage: Int,
        volume: Float,
        preview: Boolean,
        fallbackKey: String?,
        fallbackFile: File?,
    ) {
        val canPool = key !in failedKeys && file.length() in 1L..MAX_POOL_FILE_BYTES
        if (canPool) {
            try {
                stopPlaybackOnly()
                ensurePool(wantUsage)
                val p = pool
                if (p != null) {
                    val existing = soundIds[key]
                    if (existing != null) {
                        if (existing in readyIds) {
                            activeStreamId = p.play(existing, volume, volume, 1, 0, 1f)
                            return
                        }
                        if (!preview && tryPlayReadyFallback(p, fallbackKey, volume)) return
                        pending = PendingPlay(key, existing, volume, SystemClock.uptimeMillis(), seq, poolGeneration)
                        return
                    }
                    val id = p.load(file.absolutePath, 1)
                    if (id != 0) {
                        soundIds[key] = id
                        if (!preview && tryPlayReadyFallback(p, fallbackKey, volume)) return
                        pending = PendingPlay(key, id, volume, SystemClock.uptimeMillis(), seq, poolGeneration)
                        return
                    }
                    failedKeys.add(key)
                }
            } catch (_: Throwable) {
                failedKeys.add(key)
            }
        }
        playWithMediaPlayer(seq, file, wantUsage, volume, fallbackKey, fallbackFile)
    }

    private fun tryPlayReadyFallback(p: SoundPool, fallbackKey: String?, volume: Float): Boolean {
        if (fallbackKey == null) return false
        val fbId = soundIds[fallbackKey] ?: return false
        if (fbId !in readyIds) return false
        activeStreamId = p.play(fbId, volume, volume, 1, 0, 1f)
        return true
    }

    private fun playWithMediaPlayer(
        seq: Long,
        file: File,
        wantUsage: Int,
        volume: Float,
        fallbackKey: String?,
        fallbackFile: File?,
    ) {
        try {
            stopNow()
            val mp = MediaPlayer()
            player = mp
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(wantUsage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            mp.setVolume(volume, volume)
            mp.setDataSource(file.absolutePath)
            mp.setOnPreparedListener { prepared ->
                try {
                    if (player === prepared && seq == sequence) {
                        prepared.start()
                    } else if (player === prepared) {
                        stopNow()
                    } else {
                        prepared.release()
                    }
                } catch (_: Throwable) {
                    if (player === mp) stopNow()
                }
            }
            mp.setOnCompletionListener { if (player === it) stopNow() }
            mp.setOnErrorListener { _, _, _ ->
                if (player === mp) {
                    stopNow()
                    if (fallbackKey != null && fallbackFile != null && fallbackFile.isFile) {
                        playFileNow(seq, fallbackKey, fallbackFile, wantUsage, volume, false, null, null)
                    }
                }
                true
            }
            mp.prepareAsync()
            main.postDelayed({ if (player === mp) stopNow() }, MEDIA_PLAYER_TIMEOUT_MS)
        } catch (_: Throwable) {
            stopNow()
            if (fallbackKey != null && fallbackFile != null && fallbackFile.isFile) {
                playFileNow(seq, fallbackKey, fallbackFile, wantUsage, volume, false, null, null)
            }
        }
    }

    private fun ensurePool(wantUsage: Int) {
        if (pool != null && usage == wantUsage) return
        val old = pool
        pool = null
        soundIds.clear()
        readyIds.clear()
        failedKeys.clear()
        pending = null
        activeStreamId = 0
        usage = wantUsage
        val gen = ++poolGeneration
        val created = SoundPool.Builder()
            .setMaxStreams(1)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(wantUsage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            .build()
        created.setOnLoadCompleteListener { p, sampleId, status ->
            main.post {
                if (pool !== p || poolGeneration != gen) return@post
                if (status == 0) {
                    readyIds.add(sampleId)
                    pending?.takeIf { it.soundId == sampleId && it.seq == sequence && it.generation == gen }?.let { req ->
                        pending = null
                        if (SystemClock.uptimeMillis() - req.at <= PENDING_EXPIRE_MS) {
                            activeStreamId = p.play(sampleId, req.volume, req.volume, 1, 0, 1f)
                        }
                    }
                } else {
                    val key = soundIds.entries.firstOrNull { it.value == sampleId }?.key
                    if (key != null) {
                        soundIds.remove(key)
                        failedKeys.add(key)
                    }
                    if (pending?.soundId == sampleId) pending = null
                }
            }
        }
        pool = created
        try {
            old?.release()
        } catch (_: Throwable) {
        }
    }

    private fun stopPlaybackOnly() {
        pending = null
        try {
            player?.release()
        } catch (_: Throwable) {
        }
        player = null
        try {
            if (activeStreamId != 0) pool?.stop(activeStreamId)
        } catch (_: Throwable) {
        }
        activeStreamId = 0
    }

    private fun stopNow() {
        stopPlaybackOnly()
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }
}
