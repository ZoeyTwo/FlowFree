package com.flowfree.proxy

import android.net.Network
import com.flowfree.FileLog
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 双通道 SOCKS5 服务端（CONNECT + UDP ASSOCIATE）。
 *
 * 免流策略（v3.0）：
 *  - DNS 一律用 [paidNet] 解析（免费通道的 DNS 被掐，实测无 DNS 服务器）
 *  - TCP 上游：先试 [freeNet]（基础流量，白名单按 SNI 放行），
 *    连接被 RST/超时则自动回落 [paidNet]（娱乐流量，全开放）——保证不断网
 *  - UDP：免费通道 UDP 443 全拦，直接绑 [paidNet]
 */
class BoundSocks5Server(
    private val context: android.content.Context,
    private val freeNet: Network,
    private val paidNet: Network,
    private val listenPort: Int = 1080,
    private val onEvent: ((String) -> Unit)? = null,
) {
    private val TAG = "BoundSocks5"
    private val running = AtomicBoolean(false)
    private val pool = Executors.newCachedThreadPool()
    private var server: ServerSocket? = null
    private val connections = AtomicLong(0)
    private val freeBytes = AtomicLong(0)
    private val paidBytes = AtomicLong(0)

    private fun ifaceOf(net: Network): String =
        context.getSystemService(android.net.ConnectivityManager::class.java)
            .getLinkProperties(net)?.interfaceName ?: "?"

    val stats: Long get() = connections.get()
    val freeTraffic: Long get() = freeBytes.get()
    val paidTraffic: Long get() = paidBytes.get()

    private fun ev(line: String) {
        onEvent?.invoke(line)
        FileLog.i(TAG, line)
    }

    fun start() {
        check(running.compareAndSet(false, true)) { "already running" }
        pool.execute {
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress("127.0.0.1", listenPort))
                server = ss
                ev("SOCKS5 已监听 127.0.0.1:$listenPort → 免费:${ifaceOf(freeNet)} 兜底:${ifaceOf(paidNet)}")
                while (running.get()) {
                    val client = ss.accept()
                    connections.incrementAndGet()
                    pool.execute { handleClient(client) }
                }
            } catch (e: Exception) {
                if (running.get()) FileLog.e(TAG, "accept loop died", e)
            }
        }
    }

    fun stop() {
        running.set(false)
        runCatching { server?.close() }
        pool.shutdownNow()
    }

    // ---------- SOCKS5 handshake ----------

    private fun handleClient(client: Socket) {
        try {
            client.tcpNoDelay = true
            val ins = client.getInputStream()
            val out = client.getOutputStream()

            val buf = ByteArray(256)
            if (!readFully(ins, buf, 2)) return
            val nmethods = buf[1].toInt() and 0xFF
            if (!readFully(ins, buf, nmethods)) return
            val supportsNoAuth = (0 until nmethods).any { buf[it].toInt() == 0x00 }
            if (!supportsNoAuth) {
                out.write(byteArrayOf(0x05, 0xFF.toByte())); out.flush(); return
            }
            out.write(byteArrayOf(0x05, 0x00)); out.flush()

            if (!readFully(ins, buf, 4)) return
            val cmd = buf[1].toInt()
            val atyp = buf[3].toInt()
            val host: String
            when (atyp) {
                0x01 -> {
                    if (!readFully(ins, buf, 4)) return
                    host = buf.take(4).joinToString(".") { (it.toInt() and 0xFF).toString() }
                }
                0x03 -> {
                    if (!readFully(ins, buf, 1)) return
                    val len = buf[0].toInt() and 0xFF
                    if (!readFully(ins, buf, len)) return
                    host = String(buf, 0, len, Charsets.US_ASCII)
                }
                0x04 -> {
                    if (!readFully(ins, buf, 16)) return
                    host = InetAddress.getByAddress(buf.copyOf(16)).hostAddress!!
                }
                else -> { reply(out, 0x08); return }
            }
            if (!readFully(ins, buf, 2)) return
            val port = ((buf[0].toInt() and 0xFF) shl 8) or (buf[1].toInt() and 0xFF)

            when (cmd) {
                0x01 -> handleConnect(client, out, host, port)
                0x03 -> handleUdpAssociate(client, out, port)
                else -> reply(out, 0x07)
            }
        } catch (e: Exception) {
            ev("客户端断开: ${e.message}")
            runCatching { client.close() }
        }
    }

    private fun reply(out: OutputStream, code: Int, bindHost: String = "0.0.0.0", bindPort: Int = 0) {
        val h = InetAddress.getByName(bindHost).address
        out.write(byteArrayOf(0x05, code.toByte(), 0x00, 0x01) + h + byteArrayOf(
            ((bindPort shr 8) and 0xFF).toByte(), (bindPort and 0xFF).toByte()))
        out.flush()
    }

    // ---------- CONNECT（v3.5） ----------
    //
    // 顺序是关键：hev 作为 SOCKS5 客户端，在收到成功回复之前不会转发任何应用数据
    // （hev-socks5-session.c: handshake 完成后才 splice）。所以必须先回复成功，
    // 再读应用首块（ClientHello）。旧版本先读后回，双方互相死等 4 秒后超时。

    private fun handleConnect(client: Socket, out: OutputStream, host: String, port: Int) {
        val ip = FreeDns.resolve(host, freeNet, paidNet)
        if (ip == null) {
            ev("✘ $host DNS 解析失败")
            reply(out, 0x04); runCatching { client.close() }
            return
        }
        reply(out, 0x00)

        // 读应用首块（TLS ClientHello / HTTP 请求头）
        client.soTimeout = 8000
        val first = ByteArray(16384)
        var firstLen = -1
        try {
            firstLen = client.getInputStream().read(first)
        } catch (_: Exception) {}
        if (firstLen > 0 && looksIncompleteClientHello(first, firstLen)) {
            try {
                client.soTimeout = 1500
                val n = client.getInputStream().read(first, firstLen, first.size - firstLen)
                if (n > 0) firstLen += n
            } catch (_: Exception) {}
        }
        client.soTimeout = 0
        if (firstLen <= 0) {
            ev("✘ $host 应用未发送数据")
            runCatching { client.close() }
            return
        }

        val rewritten = ClientHelloRewriter.rewrite(first, firstLen, SPOOF_SNI)
        // 按域名记住策略：true=真 SNI 可直连；false=需要 SNI 改写
        val directOk = sniCache[host]
        var remote: Socket? = null
        var probeByte = -1
        var via = ""

        if (directOk != false) {
            val r = dialAndSend(ip, port, first, firstLen)
            if (r != null) {
                remote = r.first; probeByte = r.second; via = "直连"
                if (directOk == null) { sniCache[host] = true; ev("☑ $host 直连放行") }
            } else if (directOk == true) {
                sniCache.remove(host)   // 环境变了，下次重新探测
            }
        }
        if (remote == null && rewritten != null) {
            val data = rewritten.rewritten + rewritten.suffix
            val r = dialAndSend(ip, port, data, data.size)
            if (r != null) {
                remote = r.first; probeByte = r.second; via = "SNI改写"
                if (directOk == null) ev("◈ $host 直连被拦，SNI 改写穿透")
                sniCache[host] = false
            }
        }
        if (remote == null) {
            ev("✘ $host 直连与 SNI 改写均失败")
            runCatching { client.close() }
            return
        }

        freeBytes.incrementAndGet()
        ev("→ $host:$port [$via] 已连上")
        val r = remote
        try {
            if (probeByte >= 0) out.write(probeByte)
            out.flush()
        } catch (e: Exception) {
            runCatching { r.close() }; runCatching { client.close() }
            return
        }
        relay(client, r)
    }

    /** 免费通道建连并发出首块，等待第一个回包字节；失败返回 null */
    private fun dialAndSend(ip: InetAddress, port: Int, data: ByteArray, len: Int): Pair<Socket, Int>? {
        var s: Socket? = null
        return try {
            s = freeNet.socketFactory.createSocket()
            s.tcpNoDelay = true
            s.soTimeout = 3000
            s.connect(InetSocketAddress(ip, port), 3000)
            s.getOutputStream().apply { write(data, 0, len); flush() }
            val b = s.getInputStream().read()
            if (b < 0) { s.close(); null } else { s.soTimeout = 0; s to b }
        } catch (e: Exception) {
            runCatching { s?.close() }
            null
        }
    }

    /** 判断首块是否像"不完整的 ClientHello"（record 头声称的长度大于已收到的） */
    private fun looksIncompleteClientHello(buf: ByteArray, len: Int): Boolean {
        if (len < 5) return true
        if (buf[0].toInt() != 0x16) return false   // 非 TLS handshake，不用等
        val recLen = ((buf[3].toInt() and 0xFF) shl 8) or (buf[4].toInt() and 0xFF)
        return 5 + recLen > len
    }

    // ---------- UDP ASSOCIATE（走娱乐通道） ----------

    private fun handleUdpAssociate(client: Socket, out: OutputStream, clientPort: Int) {
        val localUdp: DatagramSocket
        val relayUdp: DatagramSocket
        try {
            localUdp = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
            relayUdp = DatagramSocket(0)
            // v3.2：优先免费通道（纯免流模式）；失败退娱乐通道
            try {
                freeNet.bindSocket(relayUdp)
            } catch (_: Exception) {
                paidNet.bindSocket(relayUdp)
            }
        } catch (e: Exception) {
            ev("UDP 会话建立失败: ${e.message}")
            reply(out, 0x01); runCatching { client.close() }
            return
        }

        val localPort = localUdp.localPort
        reply(out, 0x00, "127.0.0.1", localPort)
        ev("UDP 会话建立 → ${ifaceOf(paidNet)}")

        val controlThread = Thread {
            try { client.getInputStream().read(ByteArray(64)) } catch (_: Exception) {}
            runCatching { localUdp.close() }
            runCatching { relayUdp.close() }
        }.apply { isDaemon = true; start() }

        val backThread = Thread {
            val rbuf = ByteArray(65536)
            val pkt = DatagramPacket(rbuf, rbuf.size)
            try {
                while (!relayUdp.isClosed && !localUdp.isClosed) {
                    relayUdp.receive(pkt)
                    val src = pkt.address.address
                    val head = byteArrayOf(0, 0, 0, 1, *src,
                        ((pkt.port shr 8) and 0xFF).toByte(), (pkt.port and 0xFF).toByte())
                    val reply = DatagramPacket(head + pkt.data.copyOfRange(0, pkt.length),
                        head.size + pkt.length, InetAddress.getByName("127.0.0.1"), socksUdpClientPort)
                    localUdp.send(reply)
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        try {
            val rbuf = ByteArray(65536)
            val pkt = DatagramPacket(rbuf, rbuf.size)
            while (!localUdp.isClosed) {
                localUdp.receive(pkt)
                socksUdpClientPort = pkt.port
                if (pkt.length < 4) continue
                if (rbuf[2].toInt() != 0) continue
                val atyp = rbuf[3].toInt()
                var off: Int
                val dest: InetAddress
                when (atyp) {
                    0x01 -> { dest = InetAddress.getByAddress(rbuf.copyOfRange(4, 8)); off = 8 }
                    0x04 -> { dest = InetAddress.getByAddress(rbuf.copyOfRange(4, 20)); off = 20 }
                    0x03 -> {
                        val len = rbuf[4].toInt() and 0xFF
                        dest = InetAddress.getByName(String(rbuf, 5, len, Charsets.US_ASCII))
                        off = 5 + len
                    }
                    else -> continue
                }
                val dport = ((rbuf[off].toInt() and 0xFF) shl 8) or (rbuf[off + 1].toInt() and 0xFF)
                off += 2
                val payloadLen = pkt.length - off
                if (payloadLen <= 0) continue
                val send = DatagramPacket(rbuf, off, payloadLen, dest, dport)
                relayUdp.send(send)
            }
        } catch (_: Exception) {
        } finally {
            runCatching { localUdp.close() }
            runCatching { relayUdp.close() }
            backThread.interrupt()
            controlThread.interrupt()
            runCatching { client.close() }
        }
    }

    @Volatile
    private var socksUdpClientPort: Int = 0

    /** 域名 → 免费通道是否放行（replay-probe 结果缓存；true=直连可用，false=需SNI改写） */
    private val sniCache = ConcurrentHashMap<String, Boolean>()

    companion object {
        /** SNI 改写用的白名单域名（实测防墙只看它，服务器不校验） */
        const val SPOOF_SNI = "auto.amap.com"
    }

    // ---------- relay ----------

    private fun relay(a: Socket, b: Socket) {
        val t1 = Thread { pump(a.getInputStream(), b.getOutputStream(), a, b) }.apply { isDaemon = true; start() }
        val t2 = Thread { pump(b.getInputStream(), a.getOutputStream(), b, a) }.apply { isDaemon = true; start() }
        try { t1.join() } catch (_: InterruptedException) {}
        runCatching { a.close() }
        runCatching { b.close() }
        t2.interrupt()
        runCatching { t2.join(1000) }
    }

    private fun pump(ins: InputStream, out: OutputStream, a: Socket, b: Socket) {
        val buf = ByteArray(16384)
        try {
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                out.flush()
            }
        } catch (_: Exception) {
        } finally {
            runCatching { a.close() }
            runCatching { b.close() }
        }
    }

    private fun readFully(ins: InputStream, buf: ByteArray, len: Int): Boolean {
        var off = 0
        while (off < len) {
            val n = ins.read(buf, off, len - off)
            if (n < 0) return false
            off += n
        }
        return true
    }
}
