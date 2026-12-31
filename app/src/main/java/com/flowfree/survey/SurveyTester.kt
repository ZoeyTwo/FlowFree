package com.flowfree.survey

import android.net.ConnectivityManager
import android.net.Network
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * 白名单测绘引擎（v2.0）：
 *  - 不开 VPN、不碰娱乐流量，只用 Network.socketFactory 绑定指定网口做探测
 *  - 完整链路逐步报告：DNS → TCP → TLS(SNI) → HTTP GET → 读响应
 *  - 形态A测试：用高德域名解析出的 IP，换成别的 SNI 握手（检验白名单是否按 IP 段放行）
 *  - 形态B测试：对高德 CDN IP:80 发任意 Host 的 HTTP 请求（检验 CDN 是否转发）
 *  - 网口流量监控：读 /sys/class/net 各网口 statistics 下的 rx/tx 字节计数，看高德导航流量从哪个口出
 */
class SurveyTester(private val log: (String) -> Unit) {

    companion object {
        /** 高德系域名（运营商白名单内，作为"应放行"基准） */
        val AMAP_DOMAINS = listOf(
            "auto.amap.com", "restapi.amap.com", "api.amap.com",
            "store.is.autonavi.com", "www.amap.com",
        )

        /** 对照组：应被白名单拦截的娱乐域名 */
        val CONTROL_DOMAINS = listOf(
            "music.163.com", "www.bilibili.com", "www.qq.com",
        )

        /** 阿里系公共域名（检验是否连带放行同公司其它服务） */
        val EXTRA_DOMAINS = listOf("oss.aliyuncs.com", "img.alicdn.com")

        /** 形态A用的 SNI 伪装名 */
        val SNI_SPOOF = listOf("auto.amap.com", "music.163.com", "img.alicdn.com")

        /** 测试X：已知被拉黑的 IP（对照组 TLS reset 的），配高德 SNI 再试 */
        val BLACKLIST_SNI_TEST = listOf("music.163.com", "www.bilibili.com", "www.qq.com")

        /** 测试Y：QUIC/UDP 443 目标（检验 UDP 是否被放行） */
        val QUIC_TEST = listOf(
            "www.bilibili.com" to 443,   // B站 QUIC
            "www.google.com" to 443,     // 纯对照组（UDP 白名单外）
            "223.5.5.5" to 443,          // 阿里 DoQ/UDP 443
        )

        /** 娱乐应用关键域名全量表（IP直连批量测，判定哪些应用可免流） */
        val APP_DOMAINS: Map<String, List<String>> = linkedMapOf(
            "网易云音乐" to listOf(
                "music.163.com", "interface.music.163.com", "p1.music.126.net",
                "p2.music.126.net", "m801.music.126.net", "m701.music.126.net",
                "m804.music.126.net", "m704.music.126.net", "m8c.music.126.net",
            ),
            "QQ音乐" to listOf(
                "y.qq.com", "u.y.qq.com", "isure.stream.qqmusic.qq.com",
                "dl.stream.qqmusic.qq.com", "aqqmusic.tc.qq.com",
                "ws.stream.qqmusic.qq.com",
            ),
            "B站" to listOf(
                "www.bilibili.com", "api.bilibili.com", "upos-sz-mirror08c.bilivideo.com",
                "upos-sz-mirrorks3.bilivideo.com", "upos-hz-mirrorakam.akamaized.net",
                "cdn-bjust-a.hw.biligame.com",
            ),
            "抖音" to listOf(
                "www.douyin.com", "v3-web.douyinvod.com", "aweme.snssdk.com",
                "p3-sign.douyinpic.com", "v26-web.douyinvod.com",
            ),
            "喜马拉雅" to listOf(
                "www.ximalaya.com", "mobile.ximalaya.com", "itunes.ximalaya.com",
                "audio.xmcdn.com", "fdfs.xmcdn.com",
            ),
            "酷狗" to listOf(
                "www.kugou.com", "mobileservice.kugou.com", "songtrack.kugou.com",
                "fs.android.kugou.com", "yysample.kugou.com",
            ),
            "微信" to listOf(
                "weixin.qq.com", "szshort.weixin.qq.com", "szlong.weixin.qq.com",
                "szextshort.weixin.qq.com",
            ),
            "百度系(白名单内深挖)" to listOf(
                "www.baidu.com", "ss1.bdstatic.com", "dss0.baidu.com",
                "nim-nosdn.netease.im",  // 网易云 IM 走的云信
            ),
        )
    }

    private val trustAllCtx: SSLContext by lazy {
        val tm = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(c: Array<X509Certificate>?, a: String?) {}
            override fun checkServerTrusted(c: Array<X509Certificate>?, a: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        })
        SSLContext.getInstance("TLS").apply { init(null, tm, SecureRandom()) }
    }

    fun listIfaces(cm: ConnectivityManager): List<Pair<String, Network>> =
        cm.allNetworks.mapNotNull { n ->
            val name = cm.getLinkProperties(n)?.interfaceName ?: return@mapNotNull null
            name to n
        }

    /** 简单 TCP 连通性（复刻旧探测，但只报告不判定） */
    fun quickReach(net: Network, host: String = "223.5.5.5", port: Int = 443): String =
        try {
            val t0 = System.currentTimeMillis()
            net.socketFactory.createSocket().use {
                it.connect(InetSocketAddress(InetAddress.getByName(host), port), 4000)
            }
            "TCP✔ ${System.currentTimeMillis() - t0}ms"
        } catch (e: Exception) {
            "TCP✘ ${e.message}"
        }

    /** 读完响应（Connection: close 直到 EOF），返回 状态行 to 字节数 */
    private fun readHead(sock: Socket, maxBytes: Int = 65536): Pair<String, Int> {
        val ins = sock.getInputStream()
        val buf = ByteArray(4096)
        var total = 0
        var status = "?"
        while (total < maxBytes) {
            val n = ins.read(buf)
            if (n < 0) break
            if (total == 0) {
                val head = String(buf, 0, n.coerceAtMost(256), Charsets.US_ASCII)
                status = head.lineSequence().firstOrNull()?.trim() ?: "?"
            }
            total += n
        }
        return status to total
    }

    /**
     * 指定 IP + 指定 SNI/Host 的完整 HTTPS 探测（核心原语）。
     * 返回逐步结果：TCP✘ / TLS/HTTP✘ / ✔ 状态行, 字节, 耗时
     * 注：raw SSLSocket 不做证书主机名校验（信任所有证书），
     *     所以 SNI 换名时握手失败=被防火墙重置，而不是证书问题。
     */
    fun tlsProbeIp(
        net: Network, ip: InetAddress, sniHost: String, httpHost: String,
        port: Int = 443, timeoutMs: Int = 6000,
    ): String {
        val t0 = System.currentTimeMillis()
        val tcp: Socket = try {
            net.socketFactory.createSocket().also {
                it.connect(InetSocketAddress(ip, port), timeoutMs)
            }
        } catch (e: Exception) {
            return "TCP✘ ${e.message}"
        }
        return try {
            tcp.soTimeout = timeoutMs
            val ssl = trustAllCtx.socketFactory.createSocket(tcp, sniHost, port, true) as SSLSocket
            ssl.soTimeout = timeoutMs
            val p = ssl.sslParameters
            p.serverNames = listOf(SNIHostName(sniHost))
            ssl.sslParameters = p
            ssl.startHandshake()
            val out = ssl.getOutputStream()
            out.write(("GET / HTTP/1.1\r\nHost: $httpHost\r\n" +
                "User-Agent: Mozilla/5.0 (Linux; Android 11) FlowFreeSurvey/2.0\r\n" +
                "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
            out.flush()
            val (status, total) = readHead(ssl)
            ssl.close()
            "✔ $status, ${total}B, ${System.currentTimeMillis() - t0}ms"
        } catch (e: Exception) {
            "TLS/HTTP✘ ${e.message}"
        } finally {
            runCatching { tcp.close() }
        }
    }

    /**
     * 域名完整 HTTPS：优先本网口 DNS，失败则用 resolverNet 解析后 IP 直连。
     */
    fun httpsProbe(net: Network, host: String, resolverNet: Network? = null, port: Int = 443): String {
        var ips: List<InetAddress> = emptyList()
        try {
            ips = net.getAllByName(host).toList()
        } catch (_: Exception) {}
        if (ips.isEmpty() && resolverNet != null && resolverNet !== net) {
            try {
                ips = resolverNet.getAllByName(host).toList()
                log("      DNS(经备用) $host → ${ips.joinToString(", ") { it.hostAddress ?: "?" }}")
            } catch (_: Exception) {}
        } else if (ips.isNotEmpty()) {
            log("      DNS $host → ${ips.joinToString(", ") { it.hostAddress ?: "?" }}")
        }
        if (ips.isEmpty()) return "DNS✘ 本网口与备用网口均解析失败"
        return tlsProbeIp(net, ips.first(), host, host, port)
    }

    /** 明文 HTTP（形态B）：对 IP:80 发任意 Host */
    fun httpProbeIp(net: Network, ip: InetAddress, host: String, port: Int = 80): String {
        val t0 = System.currentTimeMillis()
        return try {
            val tcp = net.socketFactory.createSocket()
            tcp.soTimeout = 6000
            tcp.connect(InetSocketAddress(ip, port), 6000)
            val out = tcp.getOutputStream()
            out.write(("GET / HTTP/1.1\r\nHost: $host\r\n" +
                "User-Agent: Mozilla/5.0 (Linux; Android 11) FlowFreeSurvey/2.0\r\n" +
                "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
            out.flush()
            val (status, total) = readHead(tcp)
            tcp.close()
            "✔ $status, ${total}B, ${System.currentTimeMillis() - t0}ms"
        } catch (e: Exception) {
            "✘ ${e.message}"
        }
    }

    /**
     * 测试X核心：黑名单 IP + 白名单 SNI。
     * 通 = 防火墙只看 SNI；不通 = 纯 IP 白名单
     */
    fun sniSpoofOnBlockedIp(net: Network, blockedHost: String, sni: String, resolver: Network): String {
        val ip = try {
            resolver.getAllByName(blockedHost).firstOrNull()
        } catch (_: Exception) { null } ?: return "DNS✘（备用解析失败）"
        val t0 = System.currentTimeMillis()
        return try {
            val tcp = net.socketFactory.createSocket()
            tcp.connect(InetSocketAddress(ip, 443), 6000)
            tcp.soTimeout = 6000
            val ssl = trustAllCtx.socketFactory.createSocket(tcp, sni, 443, true) as SSLSocket
            val p = ssl.sslParameters
            p.serverNames = listOf(SNIHostName(sni))
            ssl.sslParameters = p
            ssl.startHandshake()
            val out = ssl.getOutputStream()
            out.write(("GET / HTTP/1.1\r\nHost: $blockedHost\r\n" +
                "User-Agent: Mozilla/5.0 FlowFreeSurvey/2.3\r\nConnection: close\r\n\r\n")
                .toByteArray(Charsets.US_ASCII))
            out.flush()
            val (status, total) = readHead(ssl)
            ssl.close()
            "✔✔✔ 握手成功! $status, ${total}B, ${System.currentTimeMillis() - t0}ms"
        } catch (e: Exception) {
            "TLS✘ ${e.message}"
        }
    }

    /**
     * 手工构造 TLS1.2 ClientHello（真实SNI）。
     * 返回 (报文, SNI主机名在报文中的起始偏移) —— 分片测试需要知道 SNI 跨段位置。
     */
    fun buildClientHello(host: String): Pair<ByteArray, Int> {
        val name = host.toByteArray(Charsets.US_ASCII)
        fun u16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())
        fun u24(v: Int) = byteArrayOf((v shr 16).toByte(), (v shr 8).toByte(), v.toByte())
        fun ext(type: Int, body: ByteArray) =
            u16(type) + u16(body.size) + body

        // SNI 扩展 body: list_len + [type=0, name_len, name]
        val sniBody = u16(name.size + 3) + byteArrayOf(0x00) + u16(name.size) + name
        val exts = ext(0x0000, sniBody) +                       // server_name
            ext(0x000a, u16(4) + u16(0x0017) + u16(0x001d)) +   // supported_groups: secp256r1, x25519
            ext(0x000b, byteArrayOf(0x01, 0x00)) +              // ec_point_formats: uncompressed
            ext(0x000d, u16(8) + u16(0x0401) + u16(0x0501) + u16(0x0201) + u16(0x0403)) + // sig_algs
            ext(0x0023, byteArrayOf())                          // session_ticket

        val suites = byteArrayOf(
            0xC0.toByte(), 0x2F, 0xC0.toByte(), 0x30, 0xC0.toByte(), 0x2B, 0xC0.toByte(), 0x2C,   // ECDHE-RSA/AES-GCM 系列
            0x00, 0x9E.toByte(), 0x00, 0x9F.toByte(),          // DHE-RSA AES-GCM
            0x00, 0x2F, 0x00, 0x35, 0x00, 0x0A, 0x00, 0x05,    // RSA AES/3DES 兜底
        )
        val rnd = ByteArray(32).also { SecureRandom().nextBytes(it) }

        val body = java.io.ByteArrayOutputStream()
        body.write(byteArrayOf(0x03, 0x03))       // client_version TLS1.2
        body.write(rnd)                            // random
        body.write(0x00)                           // session_id len=0
        body.write(u16(suites.size)); body.write(suites)
        body.write(byteArrayOf(0x01, 0x00))        // compression: null
        body.write(u16(exts.size)); body.write(exts)

        val hs = byteArrayOf(0x01) + u24(body.size()) + body.toByteArray()
        val record = byteArrayOf(0x16, 0x03, 0x01) + u16(hs.size) + hs

        // sniName 偏移 = record头5 + hs头4 + version2 + rnd32 + sidLen1 + suites头2
        //            + suites.n + comp2 + exts头2 + sniExt头4 + list头2 + entry头3
        val sniStart = 5 + 4 + 2 + 32 + 1 + 2 + suites.size + 2 + 2 + 4 + 2 + 3
        return record to sniStart
    }

    /**
     * 测试Z：TLS 分片绕过 —— 真实SNI，把 ClientHello 拆成两段 TCP 发送。
     * 防火墙若不做跨段重组就看不清 SNI → 放行 → 服务器照常回 ServerHello/证书。
     * 返回判定：收到字节=穿透；RST=被拦；超时=静默丢弃。
     */
    fun fragmentProbe(net: Network, host: String, splitAt: Int, resolver: Network): String {
        val ip = try {
            resolver.getAllByName(host).firstOrNull()
        } catch (_: Exception) { null } ?: return "DNS✘"
        val (ch, sniStart) = buildClientHello(host)
        val split = if (splitAt < 0) ch.size else (sniStart + splitAt).coerceIn(1, ch.size - 1)
        val where = if (splitAt < 0) "不分片(对照)" else "SNI内偏移+$splitAt"
        return try {
            val tcp = net.socketFactory.createSocket()
            tcp.tcpNoDelay = true
            tcp.soTimeout = 4000
            tcp.connect(InetSocketAddress(ip, 443), 5000)
            val out = tcp.getOutputStream()
            out.write(ch, 0, split); out.flush()
            Thread.sleep(30)
            out.write(ch, split, ch.size - split); out.flush()
            val ins = tcp.getInputStream()
            val first = ins.read()   // 4s 超时
            if (first < 0) "✘ 连接关闭($where)"
            else {
                val rest = ByteArray(63)
                val n = runCatching { ins.read(rest) }.getOrDefault(0)
                val recType = first
                val verdict = when (recType) {
                    0x16 -> "✔✔✔ 分片穿透成功! ServerHello ${n + 1}B ($where)"
                    0x15 -> "⚠ 服务器拒绝握手(alert)——但防火墙已过 ($where)"
                    else -> "? 首字节 0x%02X ($where)".format(recType)
                }
                tcp.close()
                verdict
            }
        } catch (e: java.net.SocketTimeoutException) {
            "✘ 超时无回包($where)——可能静默丢弃"
        } catch (e: Exception) {
            "TLS✘ ${e.message}($where)"
        }
    }

    /**
     * 测试W：伪装SNI时服务器返回的证书是否匹配真域名。
     * 匹配 → 透明 SNI 改写代理可行；不匹配 → 需 MITM/CA 或分片方案。
     */
    fun certCheckSpoofedSni(net: Network, realHost: String, sni: String, resolver: Network): String {
        val ip = try {
            resolver.getAllByName(realHost).firstOrNull()
        } catch (_: Exception) { null } ?: return "DNS✘"
        return try {
            val tcp = net.socketFactory.createSocket()
            tcp.connect(InetSocketAddress(ip, 443), 5000)
            tcp.soTimeout = 5000
            val ssl = trustAllCtx.socketFactory.createSocket(tcp, sni, 443, true) as SSLSocket
            val p = ssl.sslParameters
            p.serverNames = listOf(SNIHostName(sni))
            ssl.sslParameters = p
            ssl.startHandshake()
            val certs = ssl.session.peerCertificates
            val x509 = certs[0] as X509Certificate
            val subj = x509.subjectX500Principal.name.take(80)
            val sans = x509.subjectAlternativeNames
                ?.mapNotNull { it[1] as? String } ?: emptyList()
            val match = sans.any { s ->
                s.equals(realHost, true) ||
                    (s.startsWith("*.") && realHost.endsWith(s.substring(1), true))
            }
            ssl.close()
            if (match) "✔✔✔ 证书匹配真域名! CN=$subj ←←← 透明SNI改写可行"
            else "✘ 证书不匹配 CN=$subj SAN=${sans.take(3)}"
        } catch (e: Exception) {
            "✘ ${e.message}"
        }
    }

    /**
     * 测试Y：QUIC/UDP 443 连通性。
     * 发一个 QUIC Initial 包（合法格式但不完整握手），看是否有任何字节回来。
     * 有回包 = UDP 443 放行（可绕 TCP 白名单）；超时 = UDP 被拦。
     */
    fun quicProbe(net: Network, host: String, port: Int, resolver: Network): String {
        val ip = try {
            if (host.matches(Regex("\\d+\\.\\d+\\.\\d+\\.\\d+")))
                InetAddress.getByName(host)
            else resolver.getAllByName(host).firstOrNull()
        } catch (_: Exception) { null } ?: return "DNS✘"
        return try {
            val udp = java.net.DatagramSocket()
            udp.soTimeout = 5000
            net.bindSocket(udp)
            // 最小 QUIC Initial：长包头 0xC0 + 版本 0x00000001 + DCID/SCID + token + payload
            val pkt = ByteArray(1200)
            pkt[0] = 0xC0.toByte()
            // version
            pkt[1] = 0; pkt[2] = 0; pkt[3] = 0; pkt[4] = 1
            // DCID(8) SCID(8) 随机
            val rnd = java.security.SecureRandom()
            val ids = ByteArray(16); rnd.nextBytes(ids)
            pkt[5] = 8
            System.arraycopy(ids, 0, pkt, 6, 8)
            pkt[14] = 8
            System.arraycopy(ids, 8, pkt, 15, 8)
            // token(0) + length + packet number + payload（粗略，够触发服务端响应/重置即可）
            // 填 payload 为 TLS ClientHello 占位
            for (i in 35 until 1200) pkt[i] = ((i * 7) and 0xFF).toByte()
            val addr = InetSocketAddress(ip, port)
            udp.send(java.net.DatagramPacket(pkt, pkt.size, addr))
            val t0 = System.currentTimeMillis()
            val buf = ByteArray(1500)
            val resp = java.net.DatagramPacket(buf, buf.size)
            udp.receive(resp)   // 5s 超时
            val ms = System.currentTimeMillis() - t0
            udp.close()
            "✔ UDP有回包 ${resp.length}B ${ms}ms ←←← QUIC 可能可用"
        } catch (e: Exception) {
            "✘ ${e.javaClass.simpleName}: ${e.message}（UDP 443 被拦或无响应）"
        }
    }

    /**
     * 对一个网口跑全套测绘。resolverNet：DNS 解析用的网口
     * （eth1.2/23 的 DNS 被掐，用 eth1.21 解析后拿 IP 直连）。
     */
    fun deepTest(name: String, net: Network, resolverNet: Network? = null, cm: ConnectivityManager? = null) {
        log("══ $name 深度测绘开始 ══")

        // 该网口的 DNS 服务器（判断 DNS 是否被掐的关键证据）
        if (cm != null) {
            val dns = cm.getLinkProperties(net)?.dnsServers
            log("── 该网口 DNS 服务器: ${if (dns.isNullOrEmpty()) "（无/被掐）" else dns.joinToString("、") { it.hostAddress ?: "?" }}")
        }

        log("── 高德系域名（白名单内基准）──")
        for (h in AMAP_DOMAINS) log("  $h → ${httpsProbe(net, h, resolverNet)}")

        log("── 对照组（预计被拦）──")
        for (h in CONTROL_DOMAINS) log("  $h → ${httpsProbe(net, h, resolverNet)}")

        log("── 阿里系公共域名 ──")
        for (h in EXTRA_DOMAINS) log("  $h → ${httpsProbe(net, h, resolverNet)}")

        // IP 直连测绘：绕过本网口 DNS，用 resolverNet 解析后拿 IP + SNI 直连
        val resolver = resolverNet ?: net
        log("── IP直连测绘（DNS 经 ${if (resolver === net) "本网口" else "备用网口"} 解析，IP+SNI 直连本网口）──")
        val allDomains = AMAP_DOMAINS + CONTROL_DOMAINS + EXTRA_DOMAINS
        val resolved = linkedMapOf<String, InetAddress>()
        for (h in allDomains) {
            try {
                resolver.getAllByName(h).firstOrNull()?.let { resolved[h] = it }
            } catch (_: Exception) {}
        }
        if (resolved.isEmpty()) {
            log("  （备用 DNS 也全失败，无法做 IP 直连测绘）")
        } else {
            for ((h, ip) in resolved) {
                log("  $h=${ip.hostAddress} 直连本网口 → ${tlsProbeIp(net, ip, h, h)}")
            }
        }

        // ── 测试X：黑名单IP + 白名单SNI ──
        log("── 测试X：被拉黑IP + 高德SNI（判防火墙类型）──")
        for (h in BLACKLIST_SNI_TEST) {
            val r = sniSpoofOnBlockedIp(net, h, "auto.amap.com", resolver)
            log("  $h + SNI=auto.amap.com → $r")
        }

        // ── 测试Y：QUIC/UDP 443 ──
        log("── 测试Y：QUIC/UDP 443 连通性 ──")
        for ((h, p) in QUIC_TEST) {
            log("  $h:$p UDP → ${quicProbe(net, h, p, resolver)}")
        }

        // ── 应用全量表：IP 直连批量测 ──
        log("── 应用免流判定表（DNS经备用解析，IP直连本网口）──")
        for ((app, domains) in APP_DOMAINS) {
            log("  ▣ $app")
            var ok = 0
            var total = 0
            for (h in domains) {
                val ip = try {
                    resolver.getAllByName(h).firstOrNull()
                } catch (_: Exception) { null }
                if (ip == null) {
                    log("    $h → DNS✘")
                    continue
                }
                total++
                val r = tlsProbeIp(net, ip, h, h)
                if (r.startsWith("✔")) ok++
                log("    $h=${ip.hostAddress} → $r")
            }
            log("  ▣ $app 小结: $ok/$total 域名可直连" +
                (if (total > 0 && ok == total) " ←←← 该应用可免流!"
                 else if (total > 0 && ok == 0) " ← 该应用彻底无戏"
                 else " ← 部分可用，需看具体域名"))
        }

        log("── 形态A：蹭高德 IP 段（高德IP + 换SNI握手）──")
        val amapIps = linkedMapOf<String, InetAddress>()
        for (h in AMAP_DOMAINS) {
            try {
                resolver.getAllByName(h).firstOrNull()?.let { amapIps[h] = it }
            } catch (_: Exception) {}
        }
        val uniqIps = amapIps.values.distinct().take(3)
        if (uniqIps.isEmpty()) {
            log("  （高德域名 DNS 全失败，跳过形态A/B）")
        } else {
            log("  高德 IP: ${amapIps.entries.joinToString("  ") { "${it.key}=${it.value.hostAddress}" }}")
            for (ip in uniqIps) {
                for (sni in SNI_SPOOF) {
                    log("  IP=${ip.hostAddress} SNI=$sni → ${tlsProbeIp(net, ip, sni, sni)}")
                }
            }
            log("── 形态B：CDN 中转（高德IP:80 + 任意Host）──")
            for (ip in uniqIps.take(2)) {
                log("  IP=${ip.hostAddress} Host=music.163.com → ${httpProbeIp(net, ip, "music.163.com")}")
                log("  IP=${ip.hostAddress} Host=auto.amap.com → ${httpProbeIp(net, ip, "auto.amap.com")}")
            }
        }
        log("══ $name 测绘结束 ══")
    }

    /** 读所有网口的累计字节数（rx, tx），失败返回空/跳过该口 */
    fun ifaceStats(): Map<String, LongArray> {
        val out = mutableMapOf<String, LongArray>()
        val files = File("/sys/class/net").listFiles() ?: return out
        for (f in files) {
            val name = f.name
            if (name == "lo") continue
            try {
                val rx = File(f, "statistics/rx_bytes").readText().trim().toLong()
                val tx = File(f, "statistics/tx_bytes").readText().trim().toLong()
                out[name] = longArrayOf(rx, tx)
            } catch (_: Exception) {}
        }
        return out
    }

    /** 备用路径：/proc/net/dev（部分 ROM 未封，部分被封） */
    fun procNetDev(): Map<String, LongArray> {
        val out = mutableMapOf<String, LongArray>()
        try {
            val lines = File("/proc/net/dev").readLines()
            for (l in lines.drop(2)) {
                val parts = l.split(Regex("[: |]+")).filter { it.isNotBlank() }
                // iface rx_bytes rx_packets ... tx_bytes tx_packets ...
                if (parts.size >= 10 && parts[0] != "lo") {
                    out[parts[0]] = longArrayOf(parts[1].toLong(), parts[9].toLong())
                }
            }
        } catch (_: Exception) {}
        return out
    }

    /** 高德系应用的 UID（TrafficStats 按 UID 统计用；兜底方案，区分不了网口） */
    fun amapUids(pm: android.content.pm.PackageManager): List<Int> =
        try {
            pm.getInstalledPackages(0)
                .filter { it.packageName.contains("autonavi") || it.packageName.contains("amap") }
                .mapNotNull { it.applicationInfo?.uid }
        } catch (_: Exception) { emptyList() }

    /**
     * 决定性补测（v2.3）：分片绕过 + 伪装SNI证书匹配 + 80端口Host，只测被拉黑域名，约 1 分钟。
     * 分片穿透成功 → v3.0 做透明分片代理（零证书问题，最优解）
     * 证书匹配 → v3.0 做 SNI 改写代理
     * 都失败 → 仅剩 MITM/CA 路线
     */
    fun decisiveTest(name: String, net: Network, resolver: Network) {
        log("══ $name 决定性补测 ══")
        val targets = BLACKLIST_SNI_TEST
        log("── 测试Z：TLS分片绕过（真实SNI，ClientHello拆两段）──")
        for (h in targets) {
            log("  $h 不分片对照 → ${fragmentProbe(net, h, -1, resolver)}")
            log("  $h 分片0(段界在SNI前) → ${fragmentProbe(net, h, 0, resolver)}")
            log("  $h 分片+1(SNI切1字节) → ${fragmentProbe(net, h, 1, resolver)}")
            log("  $h 分片+6(SNI切一半) → ${fragmentProbe(net, h, 6, resolver)}")
        }
        log("── 测试W：伪装SNI时证书是否匹配真域名 ──")
        for (h in targets) {
            log("  $h(SNI=auto.amap.com) → ${certCheckSpoofedSni(net, h, "auto.amap.com", resolver)}")
        }
        log("── 测试V：明文HTTP 80 + 真实Host ──")
        for (h in targets) {
            val ip = try { resolver.getAllByName(h).firstOrNull() } catch (_: Exception) { null }
            if (ip != null) log("  $h=${ip.hostAddress}:80 → ${httpProbeIp(net, ip, h)}")
        }
        log("══ $name 补测结束 ══")
    }
}
