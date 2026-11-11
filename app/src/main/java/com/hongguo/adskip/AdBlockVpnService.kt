package com.hongguo.adskip

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.OsConstants
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 广告请求拦截：本地 VPN + DNS 过滤。
 *
 * 原理：
 * 1. 用 VpnService 建一个「只接管 DNS」的本地 VPN：虚拟 DNS 地址 10.111.222.2，
 *    只给这个地址加一条 /32 路由，其余流量完全不走 VPN（不改变上网路径）。
 * 2. 系统解析器把 App 的域名查询发到虚拟 DNS，本服务解析 DNS 包：
 *    - 命中广告域名 → 直接返回 NXDOMAIN（广告 SDK 拿不到服务器，广告就无法加载）；
 *    - 其他域名 → 通过受保护的 UDP Socket 转发给真实 DNS，把结果原样回给 App。
 * 3. 全部在本机完成，不经过任何第三方服务器，也不上传数据。
 *
 * 注意：部分 App 自带 HTTP DNS / DoH 可绕过域名过滤；红果短剧的广告域名不在
 * 其 HTTP DNS 白名单内，因此本方案对红果有效。
 */
class AdBlockVpnService : VpnService() {

    companion object {
        private const val TAG = "AdBlockVpn"
        private const val ACTION_STOP = "com.hongguo.adskip.action.STOP_ADBLOCK"
        private const val CHANNEL_ID = "adblock"
        private const val NOTIFY_ID = 1001

        private const val VPN_ADDR = "10.111.222.1"
        private const val VPN6_ADDR = "fd00:1111:2222::1"
        private const val DNS_ADDR = "10.111.222.2"

        fun start(ctx: Context) {
            ContextCompat.startForegroundService(
                ctx, Intent(ctx, AdBlockVpnService::class.java)
            )
        }

        fun stop(ctx: Context) {
            // VpnService 被系统绑定，直接 stopService 不一定生效；发送停止指令让它自己收尾
            try {
                ctx.startService(
                    Intent(ctx, AdBlockVpnService::class.java).setAction(ACTION_STOP)
                )
            } catch (_: Exception) {
                ctx.stopService(Intent(ctx, AdBlockVpnService::class.java))
            }
        }

        /** 自定义名单变更后热更新（无需重启 VPN） */
        fun reloadCustomDomains(ctx: Context) {
            AdDomains.custom = Prefs.getCustomAdDomains(ctx)
        }
    }

    @Volatile
    private var running = false

    /** 上次建立隧道的时间，用于忽略「刚建立时」的网络回调风暴 */
    @Volatile
    private var lastEstablishAt = 0L

    private var tun: ParcelFileDescriptor? = null
    private var tunOut: FileOutputStream? = null
    private var readerThread: Thread? = null
    private val workers = Executors.newFixedThreadPool(4)

    private val cache = ConcurrentHashMap<String, CacheEntry>()
    private data class CacheEntry(val resp: ByteArray, val expireAt: Long)

    private val writeLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 底层网络切换（Wi-Fi ↔ 流量）时 DNS 地址会变，需要重建路由，否则过滤会漏 */
    private val netCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = scheduleRebuild()
        override fun onLost(network: Network) = scheduleRebuild()
        override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) =
            scheduleRebuild()
    }
    private val rebuildRunnable = Runnable { rebuildTunnel() }
    private var callbackRegistered = false

    override fun onCreate() {
        super.onCreate()
        AdBlockState.load(this)
        AdDomains.custom = Prefs.getCustomAdDomains(this)
        try {
            val request = android.net.NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            getSystemService(ConnectivityManager::class.java)
                .registerNetworkCallback(request, netCallback)
            callbackRegistered = true
        } catch (_: Exception) {
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            Prefs.setAdBlockEnabled(this, false)
            shutdownTunnel()
            return START_NOT_STICKY
        }

        ensureChannel()
        startForegroundCompat()

        if (!running) {
            if (!establishVpn()) {
                stopSelf()
                return START_NOT_STICKY
            }
            AdBlockState.running.value = true
        }
        return START_STICKY
    }

    override fun onRevoke() {
        stopSelf()
    }

    override fun onDestroy() {
        running = false
        AdBlockState.running.value = false
        AdBlockState.persist(this)
        mainHandler.removeCallbacks(rebuildRunnable)
        if (callbackRegistered) {
            try {
                getSystemService(ConnectivityManager::class.java)
                    .unregisterNetworkCallback(netCallback)
            } catch (_: Exception) {
            }
            callbackRegistered = false
        }
        try {
            tunOut?.close()
        } catch (_: Exception) {
        }
        try {
            tun?.close()
        } catch (_: Exception) {
        }
        tunOut = null
        tun = null
        readerThread?.interrupt()
        readerThread = null
        workers.shutdownNow()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    // ---------------------------------------------------------------- VPN 建立

    private fun establishVpn(): Boolean {
        val builder = Builder()
            .setSession(getString(R.string.app_name))
            .setMtu(1500)
            .allowBypass()
            .addAddress(VPN_ADDR, 32)
            .addAddress(VPN6_ADDR, 128)
            .addDnsServer(DNS_ADDR)
            // 只接管虚拟 DNS 地址：其它流量不经过 VPN
            .addRoute(DNS_ADDR, 32)

        try {
            builder.allowFamily(OsConstants.AF_INET6)
        } catch (_: Exception) {
        }

        // 手机/模拟器实际使用的 DNS 往往不是我们设置的虚拟 DNS：
        // 系统解析器会优先用底层网络的 IPv4/IPv6 DNS（如路由器 192.168.5.1、运营商 DNS）。
        // 把这些 DNS 的 /32、/128 路由也接进 VPN，才能保证所有查询都经过过滤。
        for (dns in underlyingDnsServers()) {
            try {
                when (dns) {
                    is Inet4Address -> builder.addRoute(dns, 32)
                    is Inet6Address -> builder.addRoute(dns, 128)
                }
            } catch (_: Exception) {
            }
        }

        val pfd = try {
            builder.establish()
        } catch (_: Exception) {
            null
        } ?: return false

        tun = pfd
        tunOut = FileOutputStream(pfd.fileDescriptor)
        running = true
        lastEstablishAt = SystemClock.elapsedRealtime()
        readerThread = Thread({ readLoop(pfd) }, "adblock-dns").apply {
            isDaemon = true
            start()
        }
        return true
    }

    private fun scheduleRebuild() {
        mainHandler.removeCallbacks(rebuildRunnable)
        mainHandler.postDelayed(rebuildRunnable, 1200)
    }

    /** 网络切换后重建隧道：重新收集底层 DNS 并加路由 */
    @Synchronized
    private fun rebuildTunnel() {
        if (!running) return
        if (SystemClock.elapsedRealtime() - lastEstablishAt < 3000) return

        running = false
        try {
            tunOut?.close()
        } catch (_: Exception) {
        }
        try {
            tun?.close()
        } catch (_: Exception) {
        }
        tunOut = null
        tun = null
        readerThread?.interrupt()
        readerThread = null

        if (establishVpn()) {
            AdBlockState.running.value = true
        } else {
            stopSelf()
        }
    }

    /** 主动关闭：先断开 TUN，再结束前台服务（否则系统绑定会让 stopService 无效） */
    private fun shutdownTunnel() {
        running = false
        AdBlockState.running.value = false
        AdBlockState.persist(this)
        try {
            tunOut?.close()
        } catch (_: Exception) {
        }
        try {
            tun?.close()
        } catch (_: Exception) {
        }
        tunOut = null
        tun = null
        readerThread?.interrupt()
        readerThread = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** 底层网络（排除 VPN 自己）的全部 DNS 地址 */
    private fun underlyingDnsServers(): List<InetAddress> {
        val result = ArrayList<InetAddress>(4)
        try {
            val cm = getSystemService(ConnectivityManager::class.java)
            for (net in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
                val lp = cm.getLinkProperties(net) ?: continue
                for (dns in lp.dnsServers) {
                    if (!dns.isAnyLocalAddress && !dns.isLoopbackAddress) result.add(dns)
                }
            }
        } catch (_: Exception) {
        }
        return result
    }

    private fun startForegroundCompat() {
        val type = if (Build.VERSION.SDK_INT >= 34) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        try {
            ServiceCompat.startForeground(this, NOTIFY_ID, buildNotification(), type)
        } catch (_: Exception) {
            // 部分 ROM 不允许 specialUse 前台服务时，退回普通服务继续工作
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.adblock_channel_name),
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                setShowBadge(false)
                setSound(null, null)
            }
        )
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, AdBlockVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_shield)
            .setContentTitle(getString(R.string.adblock_notification_title))
            .setContentText(
                getString(R.string.adblock_notification_text, AdBlockState.blockedCount.value)
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, getString(R.string.adblock_notification_stop), stop)
            .build()
    }

    // ---------------------------------------------------------------- 收包 / 解析

    private fun readLoop(pfd: ParcelFileDescriptor) {
        val input = FileInputStream(pfd.fileDescriptor)
        val buf = ByteArray(32768)
        while (running) {
            val n = try {
                input.read(buf)
            } catch (_: Exception) {
                break
            }
            if (n <= 0) continue
            val pkt = buf.copyOf(n)
            try {
                handlePacket(pkt)
            } catch (_: Exception) {
                // 单个坏包不影响后续
            }
        }
        try {
            input.close()
        } catch (_: Exception) {
        }
    }

    private fun handlePacket(pkt: ByteArray) {
        val q = parseQuery(pkt) ?: return
        if (BuildConfig.DEBUG) android.util.Log.d(TAG, "dns query: ${q.name}")
        if (AdDomains.isBlocked(q.name)) {
            if (!AdDomains.isBypassHelper(q.name)) AdBlockState.onBlocked(this, q.name)
            val resp = buildBlockedDns(q)
            writePacket(buildResponse(q, resp))
            return
        }
        workers.execute {
            val resp = resolveUpstream(q) ?: return@execute
            writePacket(buildResponse(q, resp))
        }
    }

    private fun parseQuery(pkt: ByteArray): DnsQuery? {
        if (pkt.isEmpty()) return null
        return when ((pkt[0].toInt() shr 4) and 0x0f) {
            4 -> parseQueryV4(pkt)
            6 -> parseQueryV6(pkt)
            else -> null
        }
    }

    private fun parseQueryV4(pkt: ByteArray): DnsQuery? {
        if (pkt.size < 28) return null
        val ihl = (pkt[0].toInt() and 0x0f) * 4
        if (ihl < 20 || pkt.size < ihl + 8 + 12) return null

        val totalLen = ((pkt[2].toInt() and 0xff) shl 8) or (pkt[3].toInt() and 0xff)
        if (totalLen < ihl + 8 + 12 || totalLen > pkt.size) return null
        if ((pkt[9].toInt() and 0xff) != 17) return null // UDP

        val srcIp = pkt.copyOfRange(12, 16)
        val dstIp = pkt.copyOfRange(16, 20)
        val srcPort = ((pkt[ihl].toInt() and 0xff) shl 8) or (pkt[ihl + 1].toInt() and 0xff)
        val dstPort = ((pkt[ihl + 2].toInt() and 0xff) shl 8) or (pkt[ihl + 3].toInt() and 0xff)
        if (dstPort != 53) return null

        val udpLen = ((pkt[ihl + 4].toInt() and 0xff) shl 8) or (pkt[ihl + 5].toInt() and 0xff)
        val dnsOff = ihl + 8
        val dnsLen = udpLen - 8
        if (dnsLen < 12 || dnsOff + dnsLen > pkt.size) return null

        return parseDnsPayload(
            pkt.copyOfRange(dnsOff, dnsOff + dnsLen),
            srcIp, dstIp, srcPort, v6 = false
        )
    }

    private fun parseQueryV6(pkt: ByteArray): DnsQuery? {
        if (pkt.size < 40 + 8 + 12) return null
        val payloadLen = ((pkt[4].toInt() and 0xff) shl 8) or (pkt[5].toInt() and 0xff)
        if (payloadLen < 8 + 12) return null
        val totalLen = 40 + payloadLen
        if (totalLen > pkt.size) return null
        if ((pkt[6].toInt() and 0xff) != 17) return null // UDP

        val srcIp = pkt.copyOfRange(8, 24)
        val dstIp = pkt.copyOfRange(24, 40)
        val udpOff = 40
        val srcPort = ((pkt[udpOff].toInt() and 0xff) shl 8) or (pkt[udpOff + 1].toInt() and 0xff)
        val dstPort = ((pkt[udpOff + 2].toInt() and 0xff) shl 8) or (pkt[udpOff + 3].toInt() and 0xff)
        if (dstPort != 53) return null

        val udpLen = ((pkt[udpOff + 4].toInt() and 0xff) shl 8) or
                (pkt[udpOff + 5].toInt() and 0xff)
        val dnsOff = udpOff + 8
        val dnsLen = udpLen - 8
        if (dnsLen < 12 || dnsOff + dnsLen > totalLen) return null

        return parseDnsPayload(
            pkt.copyOfRange(dnsOff, dnsOff + dnsLen),
            srcIp, dstIp, srcPort, v6 = true
        )
    }

    private fun parseDnsPayload(
        dns: ByteArray,
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        v6: Boolean
    ): DnsQuery? {
        val flags = ((dns[2].toInt() and 0xff) shl 8) or (dns[3].toInt() and 0xff)
        if ((flags and 0x8000) != 0) return null // 只处理查询
        val qdCount = ((dns[4].toInt() and 0xff) shl 8) or (dns[5].toInt() and 0xff)
        if (qdCount < 1) return null

        val parsed = readQName(dns, 12) ?: return null
        val name = parsed.first
        val qtypeOff = parsed.second
        if (qtypeOff + 4 > dns.size) return null
        val qtype = ((dns[qtypeOff].toInt() and 0xff) shl 8) or
                (dns[qtypeOff + 1].toInt() and 0xff)
        val questionEnd = qtypeOff + 4

        return DnsQuery(
            name = name,
            qtype = qtype,
            srcIp = srcIp,
            dstIp = dstIp,
            srcPort = srcPort,
            dns = dns,
            questionEnd = questionEnd,
            v6 = v6
        )
    }

    /** 读取 DNS 问题区域名，返回 (域名, 域名之后 qtype 的偏移) */
    private fun readQName(dns: ByteArray, start: Int): Pair<String, Int>? {
        val sb = StringBuilder()
        var p = start
        var qtypeOffset = -1
        var jumps = 0
        while (p < dns.size) {
            val len = dns[p].toInt() and 0xff
            if (len == 0) {
                if (qtypeOffset < 0) qtypeOffset = p + 1
                break
            }
            if ((len and 0xc0) == 0xc0) {
                if (p + 1 >= dns.size) return null
                if (qtypeOffset < 0) qtypeOffset = p + 2
                val ptr = ((len and 0x3f) shl 8) or (dns[p + 1].toInt() and 0xff)
                if (ptr >= p || ++jumps > 8) return null
                p = ptr
                continue
            }
            if (len > 63 || p + 1 + len > dns.size) return null
            if (sb.isNotEmpty()) sb.append('.')
            sb.append(String(dns, p + 1, len, Charsets.ISO_8859_1))
            p += 1 + len
        }
        if (qtypeOffset < 0 || sb.isEmpty()) return null
        return sb.toString() to qtypeOffset
    }

    // ---------------------------------------------------------------- 响应构造

    private fun buildResponse(q: DnsQuery, payload: ByteArray): ByteArray {
        return if (q.v6) {
            buildIpv6Udp(q.dstIp, q.srcIp, 53, q.srcPort, payload)
        } else {
            buildIpv4Udp(q.dstIp, q.srcIp, 53, q.srcPort, payload)
        }
    }

    private fun buildBlockedDns(q: DnsQuery): ByteArray {
        val out = q.dns.copyOf(q.questionEnd)
        // QR=1, RD=1, RA=1, RCODE=3(NXDOMAIN)
        out[2] = 0x81.toByte()
        out[3] = 0x83.toByte()
        // ANCOUNT / NSCOUNT / ARCOUNT 置 0
        out[6] = 0
        out[7] = 0
        out[8] = 0
        out[9] = 0
        out[10] = 0
        out[11] = 0
        return out
    }

    private fun resolveUpstream(q: DnsQuery): ByteArray? {
        val key = q.name.lowercase() + "/" + q.qtype
        val now = System.currentTimeMillis()
        cache[key]?.let { e ->
            if (e.expireAt > now) {
                val copy = e.resp.copyOf()
                if (copy.size >= 2) {
                    copy[0] = q.dns[0]
                    copy[1] = q.dns[1]
                }
                return copy
            }
            cache.remove(key)
        }

        val resp = queryUpstream(q.dns) ?: return null
        val rcode = (resp[3].toInt() and 0x0f)
        val tc = (resp[2].toInt() and 0x02) != 0
        if (!tc && rcode == 0 && resp.size < 4096) {
            if (cache.size > 256) cache.clear()
            cache[key] = CacheEntry(resp.copyOf(), now + 120_000)
        }
        return resp
    }

    private fun queryUpstream(dns: ByteArray): ByteArray? {
        for (server in upstreamServers()) {
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket()
                protect(socket)
                socket.soTimeout = 3000
                socket.send(DatagramPacket(dns, dns.size, server, 53))
                val buf = ByteArray(4096)
                val packet = DatagramPacket(buf, buf.size)
                socket.receive(packet)
                if (packet.length >= 12) return buf.copyOf(packet.length)
            } catch (_: Exception) {
                // 换下一个 DNS
            } finally {
                try {
                    socket?.close()
                } catch (_: Exception) {
                }
            }
        }
        return null
    }

    /** 取底层网络（跳过 VPN 自己）的 IPv4 DNS；失败则用国内公共 DNS */
    private fun upstreamServers(): List<InetAddress> {
        val v4 = underlyingDnsServers().filterIsInstance<Inet4Address>()
        if (v4.isNotEmpty()) return v4
        val fallback = ArrayList<InetAddress>(2)
        try {
            fallback.add(InetAddress.getByName("223.5.5.5"))
            fallback.add(InetAddress.getByName("119.29.29.29"))
        } catch (_: Exception) {
        }
        return fallback
    }

    /** 组装 IPv4 + UDP 响应包（源 = 虚拟 DNS，目的 = 原请求方） */
    private fun buildIpv4Udp(
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        dstPort: Int,
        payload: ByteArray
    ): ByteArray {
        val udpLen = 8 + payload.size
        val total = 20 + udpLen
        val p = ByteArray(total)
        p[0] = 0x45
        p[2] = (total ushr 8).toByte()
        p[3] = total.toByte()
        p[6] = 0x40 // DF
        p[8] = 64 // TTL
        p[9] = 17 // UDP
        System.arraycopy(srcIp, 0, p, 12, 4)
        System.arraycopy(dstIp, 0, p, 16, 4)

        var sum = 0
        var i = 0
        while (i < 20) {
            sum += ((p[i].toInt() and 0xff) shl 8) or (p[i + 1].toInt() and 0xff)
            i += 2
        }
        while ((sum ushr 16) != 0) sum = (sum and 0xffff) + (sum ushr 16)
        val ck = sum.inv() and 0xffff
        p[10] = (ck ushr 8).toByte()
        p[11] = ck.toByte()

        p[20] = (srcPort ushr 8).toByte()
        p[21] = srcPort.toByte()
        p[22] = (dstPort ushr 8).toByte()
        p[23] = dstPort.toByte()
        p[24] = (udpLen ushr 8).toByte()
        p[25] = udpLen.toByte()
        // IPv4 UDP 校验和可选，置 0
        p[26] = 0
        p[27] = 0
        System.arraycopy(payload, 0, p, 28, payload.size)
        return p
    }

    /** 组装 IPv6 + UDP 响应包（IPv6 的 UDP 校验和是必填项） */
    private fun buildIpv6Udp(
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        dstPort: Int,
        payload: ByteArray
    ): ByteArray {
        val udpLen = 8 + payload.size
        val total = 40 + udpLen
        val p = ByteArray(total)
        p[0] = 0x60
        p[4] = (udpLen ushr 8).toByte()
        p[5] = udpLen.toByte()
        p[6] = 17 // UDP
        p[7] = 64 // hop limit
        System.arraycopy(srcIp, 0, p, 8, 16)
        System.arraycopy(dstIp, 0, p, 24, 16)

        val udpOff = 40
        p[udpOff] = (srcPort ushr 8).toByte()
        p[udpOff + 1] = srcPort.toByte()
        p[udpOff + 2] = (dstPort ushr 8).toByte()
        p[udpOff + 3] = dstPort.toByte()
        p[udpOff + 4] = (udpLen ushr 8).toByte()
        p[udpOff + 5] = udpLen.toByte()
        System.arraycopy(payload, 0, p, udpOff + 8, payload.size)

        // 伪首部：src(16) + dst(16) + 长度(4) + 0(3) + nextHeader(1)
        var sum = 0L
        fun addWord(v: Int) {
            sum += v
        }
        var i = 0
        while (i < 16) {
            addWord(((srcIp[i].toInt() and 0xff) shl 8) or (srcIp[i + 1].toInt() and 0xff))
            i += 2
        }
        i = 0
        while (i < 16) {
            addWord(((dstIp[i].toInt() and 0xff) shl 8) or (dstIp[i + 1].toInt() and 0xff))
            i += 2
        }
        addWord((udpLen ushr 16) and 0xffff)
        addWord(udpLen and 0xffff)
        addWord(17)

        i = udpOff
        while (i < total - 1) {
            addWord(((p[i].toInt() and 0xff) shl 8) or (p[i + 1].toInt() and 0xff))
            i += 2
        }
        if (i < total) addWord((p[i].toInt() and 0xff) shl 8)
        while ((sum ushr 16) != 0L) sum = (sum and 0xffff) + (sum ushr 16)
        var ck = (sum.inv() and 0xffff).toInt()
        if (ck == 0) ck = 0xffff
        p[udpOff + 6] = (ck ushr 8).toByte()
        p[udpOff + 7] = ck.toByte()
        return p
    }

    private fun writePacket(pkt: ByteArray) {
        val out = tunOut ?: return
        synchronized(writeLock) {
            try {
                out.write(pkt)
                out.flush()
            } catch (_: Exception) {
                // TUN 已关闭时写入失败，忽略
            }
        }
    }

    private data class DnsQuery(
        val name: String,
        val qtype: Int,
        val srcIp: ByteArray,
        val dstIp: ByteArray,
        val srcPort: Int,
        val dns: ByteArray,
        val questionEnd: Int,
        val v6: Boolean
    )
}
