package io.github.doubaoa11y.hook

import io.github.doubaoa11y.ConfigSpec

object ReaderDetection {
    data class Service(val pkg: String, val name: String, val requestsTouch: Boolean)
    data class State(val readerPackage: String, val touchExploration: Boolean) {
        val readerOn: Boolean get() = touchExploration || readerPackage.isNotEmpty()
    }

    const val XINZHI = io.github.doubaoa11y.XinzhiBroadcast.PACKAGE
    const val XINZHI_MAIN = "$XINZHI/com.prudence.reader.TalkBackService"
    const val TALKMAN_PREFIX = "com.nirenr.talkman"
    val manualDirectReaders = setOf("fyi.quin.backtalk", "fyi.quin.backtalk.test", "io.github.aaron_gh.sandfly")

    /** 解说读屏全系列包名（标准版 com.nirenr.talkman、极客版/lite com.nirenr.talkman.geek 等） */
    fun isTalkman(pkg: String): Boolean = pkg == TALKMAN_PREFIX || pkg.startsWith("$TALKMAN_PREFIX.")

    // Secure 设置反映当前启用项，避免刚关闭的服务仍残留在管理器快照中。
    fun enabledComponents(services: List<Service>, setting: String?): Set<String> =
        (if (setting == null) services else parseServices(setting)).mapTo(HashSet()) {
            val name = if (it.name.startsWith('.')) it.pkg + it.name else it.name
            "${it.pkg}/$name"
        }

    private val readerPackages = ReaderControlPolicy.packages + manualDirectReaders + setOf(
        "com.google.android.marvin.talkback", "com.android.tback", "com.nirenr.talkman",
        "com.samsung.android.accessibility.talkback", XINZHI,
    )

    // 自动化工具、跳广告、输入法及其他已知辅助服务。
    private val notReaderPrefixes = listOf(
        "io.github.doubaoa11y",
        "hello.litiaotiao.", "li.songe.gkd", "com.arlosoft.macrodroid", "org.autojs.", "com.stardust.",
        "com.zdanjian.", "com.x7890.", "me.zhanghai.", "bin.mt.",
        "com.miui.", "com.xiaomi.", "com.mipay.", "com.milink.", "com.android.settings", "com.android.systemui",
        "com.google.android.accessibility.switchaccess",
        "com.iflytek.", "com.baidu.input", "com.sohu.inputmethod", "com.tencent.wetype", "com.tatans.inputmethod",
        ConfigSpec.TARGET_PACKAGE,
        "com.ss.android.", "com.xingin.", "tv.danmaku.", "com.netease.uuremote", "com.limelight",
        "com.eureka.nvdapocketremote",
    )
    private val notReaderClasses = listOf("SelectToSpeak", "SwitchAccess", "AccessibilityMenu", "VoiceAccess")

    fun parseServices(value: String?): List<Service> = value.orEmpty().split(':').mapNotNull { entry ->
        val component = entry.trim()
        val slash = component.indexOf('/')
        if (slash <= 0 || slash == component.lastIndex || component.lastIndexOf('/') != slash ||
            component.any { it.isWhitespace() }) return@mapNotNull null
        val pkg = component.substring(0, slash)
        val name = component.substring(slash + 1)
        Service(pkg, if (name.startsWith('.')) pkg + name else name, false)
    }

    fun detect(enabled: Boolean, touch: Boolean, services: List<Service>, setting: String?): State {
        if (!enabled) return State("", false)
        // 同优先级时以系统设置为先，避免切换读屏时列表里尚未更新的旧服务抢占。
        val reader = (parseServices(setting).asSequence() + services.asSequence())
            .filter { it.pkg.isNotEmpty() && it.name.isNotEmpty() }
            .maxByOrNull(::priority)?.takeIf { priority(it) > 0 }
        return State(reader?.pkg.orEmpty(), touch)
    }

    private fun priority(service: Service): Int = with(service) {
        when {
            notReaderClasses.any { name.contains(it) } || notReaderPrefixes.any { pkg.startsWith(it) } -> 0
            pkg in readerPackages || isTalkman(pkg) -> 4
            requestsTouch -> 3
            name.endsWith("TalkBackService") || name.endsWith("SoundBackService") ||
                name.contains("ScreenReader") -> 2
            else -> 1
        }
    }
}
