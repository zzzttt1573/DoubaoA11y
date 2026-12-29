package io.github.doubaoa11y.ui

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 坚果云 WebDAV 网络执行（复合版 ours.2）：建目录、上传、列表、下载。
 * 全部阻塞调用，调用方须放后台线程。凭据由设置页传入，不落日志、
 * 不进备份。纯逻辑（地址/鉴权/解析/错误文案）在 [NutstorePolicy]。
 */
object NutstoreWebDav {

    class NutstoreException(message: String) : Exception(message)

    private const val TIMEOUT_MS = 30_000

    private fun open(url: String, user: String, pass: String, method: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = TIMEOUT_MS
        conn.readTimeout = 120_000
        conn.setRequestProperty("Authorization", NutstorePolicy.authHeader(user, pass))
        conn.setRequestProperty("User-Agent", "DoubaoA11y")
        setMethod(conn, method)
        return conn
    }

    /** Android 的 HttpURLConnection 对 PROPFIND/MKCOL 可能拒收，反射改 method 字段兜底。 */
    private fun setMethod(conn: HttpURLConnection, method: String) {
        try {
            conn.requestMethod = method
        } catch (_: Throwable) {
            val field = HttpURLConnection::class.java.getDeclaredField("method")
            field.isAccessible = true
            field.set(conn, method)
        }
    }

    private fun requireOk(conn: HttpURLConnection, vararg okCodes: Int): Int {
        val code = conn.responseCode
        if (code !in okCodes) {
            runCatching { conn.errorStream?.close() }
            throw NutstoreException(NutstorePolicy.errorMessage(code))
        }
        return code
    }

    /** 逐级建备份目录；已存在（405）算成功。 */
    fun ensureDir(user: String, pass: String) {
        for (url in NutstorePolicy.dirLevelUrls()) {
            val conn = open(url, user, pass, "MKCOL")
            try {
                requireOk(conn, 201, 405)
            } finally {
                conn.disconnect()
            }
        }
    }

    /** 上传备份文件到坚果云备份目录（同名覆盖）。 */
    fun upload(user: String, pass: String, file: File, remoteName: String) {
        ensureDir(user, pass)
        val conn = open(NutstorePolicy.fileUrl(remoteName), user, pass, "PUT")
        try {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/zip")
            conn.setFixedLengthStreamingMode(file.length())
            FileInputStream(file).use { input ->
                conn.outputStream.use { out -> input.copyTo(out, 64 * 1024) }
            }
            requireOk(conn, 200, 201, 204)
        } finally {
            conn.disconnect()
        }
    }

    /** 列坚果云备份目录里的 .zip（最新在前）；目录不存在返回空表。 */
    fun list(user: String, pass: String): List<NutstorePolicy.RemoteFile> {
        val conn = open(NutstorePolicy.dirUrl(), user, pass, "PROPFIND")
        try {
            conn.setRequestProperty("Depth", "1")
            conn.doOutput = true
            val body = """<?xml version="1.0" encoding="utf-8"?>
                <d:propfind xmlns:d="DAV:"><d:prop>
                <d:getcontentlength/><d:getlastmodified/><d:resourcetype/>
                </d:prop></d:propfind>""".toByteArray(Charsets.UTF_8)
            conn.setFixedLengthStreamingMode(body.size)
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            if (code == 404) return emptyList()
            if (code != 207 && code != 200) throw NutstoreException(NutstorePolicy.errorMessage(code))
            val xml = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            return NutstorePolicy.parsePropfind(xml)
        } finally {
            conn.disconnect()
        }
    }

    /** 下载坚果云备份到本地文件（限大小，防异常响应撑爆存储）。 */
    fun download(user: String, pass: String, remoteName: String, dest: File) {
        val conn = open(NutstorePolicy.fileUrl(remoteName), user, pass, "GET")
        try {
            requireOk(conn, 200)
            dest.parentFile?.mkdirs()
            conn.inputStream.use { input ->
                FileOutputStream(dest).use { out ->
                    AppStorage.copyLimited(input, out, ZipBackup.MAX_UNIFIED_TOTAL.toLong())
                }
            }
        } finally {
            conn.disconnect()
        }
    }
}
