package com.flowfree.proxy

import android.net.Network
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.SecureRandom

/**
 * 免费通道 DNS 解析器（v3.2）。
 *
 * 背景：免费通道（eth1.2/1.23）没有配 DNS 服务器，娱乐通道在流量耗尽后被
 * 运营商整个关闭（连 DNS 都不通）。实测免费通道对公共 DNS IP 放行
 * （TCP 223.5.5.5:443 可连），所以直接绑免费通道向 223.5.5.5/119.29.29.29
 * 发标准 UDP DNS A 查询。
 *
 * 解析链：免费通道 UDP DNS（多服务器轮试）→ 备用 Network getAllByName → null
 */
object FreeDns {
    private const val TAG = "FreeDns"

    private val SERVERS = listOf("223.5.5.5", "119.29.29.29", "180.76.76.76")
    private val cache = HashMap<String, InetAddress>()
    private var freeNetForDns: android.net.Network? = null

    /** Android Network 可以 bind DatagramSocket / Socket（Network.bindSocket） */
    fun resolve(host: String, freeNet: android.net.Network?, fallbackNet: android.net.Network?): InetAddress? {
        cache[host]?.let { return it }

        // 1) 免费通道：UDP 查询（快），失败转 TCP DNS（实测免费通道 UDP 可能全拦、TCP 放行）
        if (freeNet != null) {
            for (server in SERVERS) {
                val ip = queryUdp(host, server, freeNet) ?: queryTcp(host, server, freeNet)
                if (ip != null) {
                    synchronized(cache) { cache[host] = ip }
                    return ip
                }
            }
        }
        // 2) 备用 Network（系统解析）
        if (fallbackNet != null) {
            try {
                fallbackNet.getAllByName(host).firstOrNull()?.let {
                    synchronized(cache) { cache[host] = it }
                    return it
                }
            } catch (_: Exception) {}
        }
        return null
    }

    /** DNS over TCP（RFC 1035 2字节长度前缀 + 报文）：UDP 被拦时的保底 */
    private fun queryTcp(host: String, server: String, freeNet: android.net.Network): InetAddress? {
        return try {
            val rnd = SecureRandom()
            val id = ByteArray(2).also { rnd.nextBytes(it) }

            fun nameLabels(h: String): ByteArray {
                val out = ByteArrayOutputStream()
                for (part in h.split(".")) {
                    out.write(part.length)
                    out.write(part.toByteArray(Charsets.US_ASCII))
                }
                out.write(0)
                return out.toByteArray()
            }
            val q = ByteArrayOutputStream()
            q.write(id)
            q.write(byteArrayOf(0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))
            q.write(nameLabels(host))
            q.write(byteArrayOf(0x00, 0x01, 0x00, 0x01))
            val inner = q.toByteArray()

            val sock = freeNet.socketFactory.createSocket()
            sock.soTimeout = 4000
            sock.tcpNoDelay = true
            sock.connect(InetSocketAddress(InetAddress.getByName(server), 53), 3000)
            val out = sock.getOutputStream()
            out.write(byteArrayOf((inner.size shr 8).toByte(), inner.size.toByte()))
            out.write(inner); out.flush()
            val ins = sock.getInputStream()
            val lenHi = ins.read(); val lenLo = ins.read()
            if (lenHi < 0 || lenLo < 0) { sock.close(); return null }
            val respLen = (lenHi shl 8) or lenLo
            val buf = ByteArray(respLen)
            var got = 0
            while (got < respLen) {
                val n = ins.read(buf, got, respLen - got)
                if (n < 0) break
                got += n
            }
            sock.close()
            parseA(buf, got, host)
        } catch (_: Exception) {
            null
        }
    }

    /** 组 DNS A 查询包，经 freeNet 发往 server:53，解析首个 A 记录 */
    private fun queryUdp(host: String, server: String, freeNet: android.net.Network): InetAddress? {
        return try {
            val rnd = SecureRandom()
            val id = ByteArray(2).also { rnd.nextBytes(it) }

            fun nameLabels(h: String): ByteArray {
                val out = ByteArrayOutputStream()
                for (part in h.split(".")) {
                    out.write(part.length)
                    out.write(part.toByteArray(Charsets.US_ASCII))
                }
                out.write(0)
                return out.toByteArray()
            }

            // header(4) + qdcount(2) + an/ns/ar(0) + qname + qtype A(1) + qclass IN(1)
            val q = ByteArrayOutputStream()
            q.write(id)
            q.write(byteArrayOf(0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))
            q.write(nameLabels(host))
            q.write(byteArrayOf(0x00, 0x01, 0x00, 0x01))
            val packet = q.toByteArray()

            DatagramSocket().use { sock ->
                sock.soTimeout = 3000
                freeNet.bindSocket(sock)
                sock.send(DatagramPacket(packet, packet.size,
                    InetSocketAddress(InetAddress.getByName(server), 53)))
                val buf = ByteArray(1500)
                val resp = DatagramPacket(buf, buf.size)
                sock.receive(resp)
                parseA(buf, resp.length, host)
            }
        } catch (_: Exception) {
            null
        }
    }

    /** 极简 DNS 响应解析：跳过问题段，找第一条 A(1) 记录 */
    private fun parseA(buf: ByteArray, len: Int, host: String): InetAddress? {
        if (len < 12) return null
        val qd = ((buf[4].toInt() and 0xFF) shl 8) or (buf[5].toInt() and 0xFF)
        val an = ((buf[6].toInt() and 0xFF) shl 8) or (buf[7].toInt() and 0xFF)
        if (an == 0) return null
        var off = 12
        // 跳过 qdcount 个问题段
        repeat(qd) {
            off = skipName(buf, off)
            off += 4   // qtype + qclass
        }
        // 读 an 条
        repeat(an) {
            off = skipName(buf, off)
            if (off + 10 > len) return null
            val type = ((buf[off].toInt() and 0xFF) shl 8) or (buf[off + 1].toInt() and 0xFF)
            val rdlen = ((buf[off + 8].toInt() and 0xFF) shl 8) or (buf[off + 9].toInt() and 0xFF)
            val rdata = off + 10
            if (type == 1 && rdlen == 4 && rdata + 4 <= len) {
                return InetAddress.getByAddress(buf.copyOfRange(rdata, rdata + 4))
            }
            off = rdata + rdlen
        }
        return null
    }

    /** 跳过（可能压缩的）域名字段，返回下一偏移 */
    private fun skipName(buf: ByteArray, start: Int): Int {
        var off = start
        while (off < buf.size) {
            val b = buf[off].toInt() and 0xFF
            if (b == 0) return off + 1
            if (b and 0xC0 == 0xC0) return off + 2   // 压缩指针
            off += 1 + b
        }
        return off
    }
}

/**
 * TLS ClientHello 的 SNI 改写器。
 *
 * 原理：拦截应用发出的 ClientHello，把 SNI 扩展里的域名替换成白名单域名，
 * 并重算三级长度（SNI 扩展 / 扩展区 / 握手消息 / TLS record）。
 * 服务器端普遍不校验 SNI（实测 B站 CDN 用 amap SNI 仍返回 bilibili 证书），
 * 因此应用拿到的证书仍是真域名的，校验通过，全程无感。
 */
object ClientHelloRewriter {

    data class Result(val rewritten: ByteArray, val originalHost: String?, val suffix: ByteArray)

    /**
     * 尝试改写首块数据中的 ClientHello。
     * 不是 TLS / 无法解析 / 无 SNI → 返回 null（调用方走直连重放路径）。
     * 首块里若携带 ClientHello 之后的数据，放入 suffix。
     */
    fun rewrite(first: ByteArray, length: Int, newSni: String): Result? {
        if (length < 10) return null
        if (first[0].toInt() != 0x16) return null            // 非 handshake record
        val recLen = ((first[3].toInt() and 0xFF) shl 8) or (first[4].toInt() and 0xFF)
        if (5 + recLen > length) return null                  // ClientHello 不完整（分片），放弃
        var hs = 5
        if (first[hs].toInt() != 0x01) return null            // 非 ClientHello
        val hsLen = ((first[hs + 1].toInt() and 0xFF) shl 16) or
            ((first[hs + 2].toInt() and 0xFF) shl 8) or (first[hs + 3].toInt() and 0xFF)

        // 定位 SNI 扩展里的域名字段
        var off = hs + 4
        off += 2                       // client_version
        off += 32                      // random
        off += 1 + (first[off].toInt() and 0xFF)                    // session_id
        val csLen = ((first[off].toInt() and 0xFF) shl 8) or (first[off + 1].toInt() and 0xFF)
        off += 2 + csLen
        off += 1 + (first[off].toInt() and 0xFF)                    // compression
        if (off + 2 > hs + 4 + hsLen) return null                   // 无扩展段
        val extTotal = ((first[off].toInt() and 0xFF) shl 8) or (first[off + 1].toInt() and 0xFF)
        off += 2
        val extEnd = off + extTotal

        var sniNameOff = -1
        var sniNameLen = 0
        var sniExtBodyOff = -1
        var sniExtOff = -1
        var p = off
        while (p + 4 <= extEnd) {
            val type = ((first[p].toInt() and 0xFF) shl 8) or (first[p + 1].toInt() and 0xFF)
            val bodyLen = ((first[p + 2].toInt() and 0xFF) shl 8) or (first[p + 3].toInt() and 0xFF)
            if (type == 0x0000) {
                // body: list_len(2) + entry(type1 + len2 + name)
                val eOff = p + 4 + 2 + 1
                sniNameLen = ((first[eOff].toInt() and 0xFF) shl 8) or (first[eOff + 1].toInt() and 0xFF)
                sniNameOff = eOff + 2
                sniExtBodyOff = p + 4
                sniExtOff = p
                break
            }
            p += 4 + bodyLen
        }
        if (sniNameOff < 0 || sniNameLen <= 0) return null
        val host = String(first, sniNameOff, sniNameLen, Charsets.US_ASCII)

        // 只改 4 处长度 + 域名本身，其余字节原样拷贝。
        // delta = 新旧域名长度差，所有外层长度统一 +delta。
        val newName = newSni.toByteArray(Charsets.US_ASCII)
        val delta = newName.size - sniNameLen
        val recEnd = 5 + recLen
        val b = ByteArrayOutputStream(recLen + delta + 5)
        fun u8(v: Int) = b.write(v and 0xFF)
        fun u16(v: Int) { u8(v shr 8); u8(v) }
        fun u24(v: Int) { u8(v shr 16); u8(v shr 8); u8(v) }

        b.write(first, 0, 3)                 // record type + version
        u16(recLen + delta)
        u8(first[5].toInt())                 // handshake type = ClientHello
        u24(hsLen + delta)
        b.write(first, 9, (off - 2) - 9)     // 到扩展总长之前
        u16(extTotal + delta)
        b.write(first, (off - 2) + 2, sniExtOff - ((off - 2) + 2))   // SNI 之前的扩展
        u16(0x0000)                          // 扩展类型 = server_name
        u16(sniNameLen + 5 + delta)          // 扩展体长度 = 2 + 1 + 2 + name
        u16(sniNameLen + 3 + delta)          // server_name_list 长度 = 1 + 2 + name
        u8(first[sniExtOff + 6].toInt())     // name_type = host_name
        u16(sniNameLen + delta)
        b.write(newName)
        b.write(first, sniNameOff + sniNameLen, recEnd - (sniNameOff + sniNameLen))   // SNI 之后到 record 末尾

        val suffix = if (length > recEnd) first.copyOfRange(recEnd, length) else ByteArray(0)
        return Result(b.toByteArray(), host, suffix)
    }
}
