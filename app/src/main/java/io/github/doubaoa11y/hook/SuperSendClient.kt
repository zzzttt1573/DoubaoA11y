package io.github.doubaoa11y.hook

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import io.github.doubaoa11y.AssistAccessibilityService
import io.github.doubaoa11y.ConfigSpec
import java.util.concurrent.Executors

/**
 * 豆包进程调用模块辅助无障碍服务的轻量异步客户端：
 * 所有跨进程 ContentProvider IPC 均在后台单线程执行，避免阻塞输入法主线程。
 */
object SuperSendClient {
    data class Response(
        val status: String,
        val matchedLabel: String = "",
        val diag: String = "",
    )

    private val providerUri: Uri = Uri.parse("content://${ConfigSpec.SETTINGS_AUTHORITY}/config")
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "DoubaoA11y-SuperSend").apply { isDaemon = true }
    }

    fun requestSuperSend(
        ctx: Context,
        wordsRaw: String,
        onResult: (Response) -> Unit,
    ) {
        val app = ctx.applicationContext ?: ctx
        executor.execute {
            val response = try {
                val extras = Bundle().apply {
                    if (wordsRaw.isNotEmpty()) putString("words", wordsRaw.take(16000))
                }
                val out = app.contentResolver.call(providerUri, "assistAction", "superSend", extras)
                if (out == null) {
                    Response(AssistAccessibilityService.STATUS_NOT_CONNECTED)
                } else {
                    Response(
                        status = out.getString("status").orEmpty().ifEmpty { AssistAccessibilityService.STATUS_CLICK_FAILED },
                        matchedLabel = out.getString("matchedLabel").orEmpty(),
                        diag = out.getString("diag").orEmpty(),
                    )
                }
            } catch (t: Throwable) {
                L.hookError("SuperSendClient.requestSuperSend", t)
                Response(AssistAccessibilityService.STATUS_CLICK_FAILED)
            }
            main.post { onResult(response) }
        }
    }
}
