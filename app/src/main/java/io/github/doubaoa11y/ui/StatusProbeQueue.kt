package io.github.doubaoa11y.ui

/** 首页主线程持有。一个回执对应一次 APK 探测，探测期间只保留最新请求的回执。 */
internal class StatusProbeQueue<R> {
    data class Request<R>(val id: Long, val receipt: R)

    private var latest = 0L
    private var running = false
    private var pending: Request<R>? = null

    fun begin(): Long {
        pending = null
        return ++latest
    }

    fun isCurrent(id: Long) = id == latest

    fun receive(id: Long, receipt: R): Request<R>? {
        if (!isCurrent(id)) return null
        val request = Request(id, receipt)
        if (running) {
            pending = request
            return null
        }
        running = true
        return request
    }

    fun finish(): Request<R>? {
        val next = pending
        pending = null
        running = next != null
        return next
    }
}
