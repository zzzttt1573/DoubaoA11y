package io.github.doubaoa11y.ui

import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64

/**
 * 坚果云 WebDAV 纯逻辑（复合版 ours.2）：地址拼装、Basic 鉴权头、
 * PROPFIND 列表解析、凭据校验与错误文案。网络执行在 [NutstoreWebDav]。
 *
 * 坚果云 WebDAV 地址固定 https://dav.jianguoyun.com/dav/，账号填登录
 * 邮箱，密码必须是「第三方应用密码」（账户信息→安全选项→添加应用
 * 密码），登录密码会被拒（401）。备份目录固定「豆包输入法无障碍/备份」，
 * 与本地备份文件夹同名，云端一眼能认。
 */
object NutstorePolicy {

    const val BASE = "https://dav.jianguoyun.com/dav"
    val DIR_SEGMENTS = listOf("豆包输入法无障碍", "备份")

    /** 凭据在设置页 prefs 里的键：不进 ConfigSpec、不广播、不进备份。 */
    const val PREF_USER = "nutstoreUser"
    const val PREF_PASS = "nutstorePass"

    data class RemoteFile(val name: String, val size: Long, val modified: String)

    sealed class Check {
        data class Ok(val user: String, val pass: String) : Check()
        data class Err(val msg: String) : Check()
    }

    fun checkCredentials(user: String, pass: String): Check {
        val u = user.trim()
        val p = pass.trim()
        if (u.isEmpty()) return Check.Err("先填坚果云账号（登录邮箱）")
        if (p.isEmpty()) return Check.Err("先填坚果云应用密码（不是登录密码）")
        return Check.Ok(u, p)
    }

    /** 路径段逐段百分号编码（空格 %20 不用 +，WebDAV 路径语义）。 */
    fun urlFor(segments: List<String>): String =
        BASE + segments.joinToString("") { "/" + encodeSegment(it) }

    fun dirUrl(): String = urlFor(DIR_SEGMENTS) + "/"

    fun fileUrl(name: String): String = urlFor(DIR_SEGMENTS + name)

    /** 逐级建目录的 URL（MKCOL 不建父级，须一层一层来）。 */
    fun dirLevelUrls(): List<String> =
        DIR_SEGMENTS.indices.map { urlFor(DIR_SEGMENTS.subList(0, it + 1)) + "/" }

    private fun encodeSegment(s: String): String =
        URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    fun authHeader(user: String, pass: String): String =
        "Basic " + Base64.getEncoder().encodeToString("$user:$pass".toByteArray(Charsets.UTF_8))

    /**
     * 解析 PROPFIND（Depth:1）响应：只留 .zip 文件（跳过目录与无关文件），
     * 名字从 href 末段解码，大小取 getcontentlength。按名字倒序——
     * 备份名带时间戳，倒序即最新在前。
     */
    fun parsePropfind(xml: String): List<RemoteFile> {
        val out = ArrayList<RemoteFile>()
        val responseRe = Regex("(?is)<[^>]*:?response[^>]*>(.*?)</[^>]*:?response>")
        val hrefRe = Regex("(?is)<[^>]*:?href[^>]*>(.*?)</[^>]*:?href>")
        val lenRe = Regex("(?is)<[^>]*:?getcontentlength[^>]*>(\\d+)</[^>]*:?getcontentlength>")
        val modRe = Regex("(?is)<[^>]*:?getlastmodified[^>]*>(.*?)</[^>]*:?getlastmodified>")
        for (m in responseRe.findAll(xml)) {
            val body = m.groupValues[1]
            val href = hrefRe.find(body)?.groupValues?.get(1)?.trim() ?: continue
            if (href.endsWith("/")) continue
            val rawName = href.substringAfterLast('/')
            val name = try {
                URLDecoder.decode(rawName, "UTF-8")
            } catch (_: Throwable) {
                rawName
            }
            if (!name.endsWith(".zip", ignoreCase = true)) continue
            val size = lenRe.find(body)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val modified = modRe.find(body)?.groupValues?.get(1)?.trim().orEmpty()
            out.add(RemoteFile(name, size, modified))
        }
        return out.sortedByDescending { it.name }
    }

    /** HTTP 状态码 → 用户能听懂的话。 */
    fun errorMessage(code: Int): String = when (code) {
        401, 403 -> "坚果云拒绝登录（$code）：账号要填登录邮箱，密码要填第三方应用密码，不是登录密码"
        404 -> "坚果云上不存在这个文件或目录（404）"
        405 -> "坚果云目录已存在或不允许这个操作（405）"
        409 -> "坚果云父目录不存在（409）"
        507 -> "坚果云空间或流量不足（507）"
        429, 503 -> "坚果云请求太频繁，稍后再试（$code）"
        else -> "坚果云返回错误（$code）"
    }
}
