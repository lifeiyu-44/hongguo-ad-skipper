package com.hongguo.adskip

/**
 * 广告请求域名库。
 *
 * 数据来源（2026-11 从红果短剧 7.4.x 官方 APK 反解 + 模拟器抓包）：
 * - 红果/番茄系广告由字节「巨量引擎」自营广告体系下发，App 内 TTNet 配置把
 *   ad.zijieapi.com / ads.zijieapi.com 调度到 ads3/ads5-normal*.zijieapi.com，
 *   并预连接这些域名；广告素材/落地页走 oceanengine.com、splash.click。
 * - 穿山甲（Pangle）SDK 的域名一并列入，覆盖其他同样使用穿山甲的 App。
 * - 其余为常见国内广告联盟，默认一起拦截；如误伤可在「拦截名单」里删改/加白。
 *
 * 只做域名级拦截（本地 DNS 过滤），不破解、不修改任何 App。
 */
object AdDomains {

    /** 字节跳动 / 巨量引擎（红果短剧广告主链路） */
    private val BYTEDANCE = listOf(
        "ad.zijieapi.com",
        "ads.zijieapi.com",
        "ads3-normal.zijieapi.com",
        "ads3-normal-hl.zijieapi.com",
        "ads3-normal-lf.zijieapi.com",
        "ads3-normal-lq.zijieapi.com",
        "ads5-normal.zijieapi.com",
        "ads5-normal-hl.zijieapi.com",
        "ads5-normal-lf.zijieapi.com",
        "ads5-normal-lq.zijieapi.com",
        "ad.oceanengine.com",
        "brand.oceanengine.com",
        "clue.oceanengine.com",
        "leads.oceanengine.com",
        "splash.click",
        // 广告素材签名 CDN（实测抓包出现，内容图片走 p*-novel-sign，不受影响）
        "p3-ad-sign.byteimg.com",
        // 第三方广告监测（实测抓包出现）
        "kuiniuca.com",
    )

    /** 穿山甲 / Pangle SDK（含国内与国际） */
    private val PANGLE = listOf(
        "pangle.io",
        "pangle.cn",
        "pangolin-sdk-tos.pangle.io",
        "pangolin-sdk-tos.pangle.cn",
        "pangolin-sdk-tos.com",
    )

    /**
     * 字节 HTTP DNS 服务。App 可能用它绕过系统 DNS 直接解析广告域名；
     * 拦掉后 TTNet 会回落到系统 DNS，广告域名就会经过本机过滤。
     * 注：这两个域名本身不是广告，若发现某功能异常可移到自定义名单外。
     */
    private val HTTP_DNS = listOf(
        "dig.bdurl.net",
        "dig.zjurl.cn",
    )

    /** 其他常见广告联盟（避免装别的 App 时广告漏网） */
    private val OTHER = listOf(
        // 优量汇（腾讯广点通）
        "gdt.qq.com",
        "pgdt.gtimg.cn",
        "pgdt.gtimg.com",
        // 快手联盟
        "ad.e.kuaishou.com",
        "open.e.kuaishou.com",
        // 百度联盟
        "mobads.baidu.com",
        "cpro.baidu.com",
        // Sigmob / Mintegral
        "sigmob.com",
        "sigmob.cn",
        "mbridge.com",
        "mintegral.com",
        "mintegral.cn",
        // 海外常见
        "applovin.com",
        "unityads.unity3d.com",
        "ads.unitychina.cn",
        "adcolony.com",
        "vungle.com",
        "inmobi.com",
        "googleads.g.doubleclick.net",
        "pagead2.googlesyndication.com",
        "doubleclick.net",
    )

    val BUILT_IN: List<String> = BYTEDANCE + PANGLE + HTTP_DNS + OTHER

    /** 用户追加的自定义拦截域名（由 MainActivity 写入，服务端热更新） */
    @Volatile
    var custom: Set<String> = emptySet()

    /**
     * 判断 host 是否命中拦截名单。
     * 规则：完全相等，或 host 是名单域名的子域名（foo.example.com 命中 example.com）。
     */
    fun isBlocked(host: String): Boolean {
        if (host.isBlank()) return false
        val h = host.trim().trimEnd('.').lowercase()
        if (h.isEmpty()) return false
        for (raw in BUILT_IN) {
            if (matches(h, raw)) return true
        }
        for (raw in custom) {
            if (matches(h, raw)) return true
        }
        return false
    }

    /** 是否为「防绕过」类拦截（HTTP DNS 等），这类不计入广告拦截统计，避免用户误解 */
    fun isBypassHelper(host: String): Boolean {
        val h = host.trim().trimEnd('.').lowercase()
        return HTTP_DNS.any { matches(h, it) }
    }

    private fun matches(host: String, entry: String): Boolean {
        val d = entry.trim().trimStart('.').trimEnd('.').lowercase()
        if (d.isEmpty()) return false
        return host == d || host.endsWith(".$d")
    }
}
