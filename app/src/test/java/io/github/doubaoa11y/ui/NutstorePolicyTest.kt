package io.github.doubaoa11y.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 坚果云 WebDAV 纯逻辑测试：地址拼装、鉴权头、PROPFIND 解析、错误文案。 */
class NutstorePolicyTest {

    @Test
    fun urlFor_encodesChineseAndSpaces() {
        val url = NutstorePolicy.urlFor(listOf("豆包输入法无障碍", "备份", "豆包 无障碍备份_2026.zip"))
        assertTrue(url.startsWith("https://dav.jianguoyun.com/dav/"))
        assertTrue(url.endsWith(".zip"))
        assertTrue(!url.contains(" "))
        assertTrue(!url.contains("豆"))
    }

    @Test
    fun urlFor_dirEndsWithSlash() {
        val url = NutstorePolicy.dirUrl()
        assertTrue(url.endsWith("/"))
        assertEquals(
            NutstorePolicy.urlFor(NutstorePolicy.DIR_SEGMENTS) + "/",
            url,
        )
    }

    @Test
    fun authHeader_isBasicBase64() {
        // "a@b.c:pass" 的 Base64
        assertEquals("Basic YUBiLmM6cGFzcw==", NutstorePolicy.authHeader("a@b.c", "pass"))
    }

    @Test
    fun checkCredentials_requiresBoth() {
        assertTrue(NutstorePolicy.checkCredentials("", "x") is NutstorePolicy.Check.Err)
        assertTrue(NutstorePolicy.checkCredentials("a@b.c", " ") is NutstorePolicy.Check.Err)
        assertEquals(
            NutstorePolicy.Check.Ok("a@b.c", "pw"),
            NutstorePolicy.checkCredentials(" a@b.c ", " pw "),
        )
    }

    @Test
    fun parsePropfind_listsZipFilesOnly() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:multistatus xmlns:d="DAV:">
              <d:response>
                <d:href>/dav/%E8%B1%86%E5%8C%85/备份/</d:href>
                <d:propstat><d:prop>
                  <d:resourcetype><d:collection/></d:resourcetype>
                </d:prop></d:propstat>
              </d:response>
              <d:response>
                <d:href>/dav/x/%E8%B1%86%E5%8C%85%E5%A4%87%E4%BB%BD_20261229.zip</d:href>
                <d:propstat><d:prop>
                  <d:getcontentlength>12345</d:getcontentlength>
                  <d:getlastmodified>Mon, 29 Dec 2026 00:00:00 GMT</d:getlastmodified>
                  <d:resourcetype/>
                </d:prop></d:propstat>
              </d:response>
              <d:response>
                <d:href>/dav/x/readme.txt</d:href>
                <d:propstat><d:prop><d:getcontentlength>3</d:getcontentlength></d:prop></d:propstat>
              </d:response>
            </d:multistatus>
        """.trimIndent()
        val files = NutstorePolicy.parsePropfind(xml)
        assertEquals(1, files.size)
        assertEquals("豆包备份_20261229.zip", files[0].name)
        assertEquals(12345L, files[0].size)
    }

    @Test
    fun parsePropfind_sortsNewestNameFirst() {
        fun entry(name: String) =
            "<d:response><d:href>/dav/x/$name</d:href><d:propstat><d:prop>" +
                "<d:getcontentlength>1</d:getcontentlength></d:prop></d:propstat></d:response>"
        val xml = "<d:multistatus xmlns:d=\"DAV:\">" +
            entry("a_20260101.zip") + entry("a_20261229.zip") + "</d:multistatus>"
        val files = NutstorePolicy.parsePropfind(xml)
        assertEquals(listOf("a_20261229.zip", "a_20260101.zip"), files.map { it.name })
    }

    @Test
    fun errorMessage_mapsKnownCodes() {
        assertTrue(NutstorePolicy.errorMessage(401).contains("应用密码"))
        assertTrue(NutstorePolicy.errorMessage(404).contains("不存在"))
        assertTrue(NutstorePolicy.errorMessage(500).contains("500"))
    }
}
