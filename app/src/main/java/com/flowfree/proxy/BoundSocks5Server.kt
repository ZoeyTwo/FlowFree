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
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 内置 SOCKS5 服务端（CONNECT + UDP ASSOCIATE）。
 *
 * 核心：所有上游 socket / DatagramSocket 都绑定到 [upstream]（基础流量的 Network）。
 * 绑定 Network 的 socket：
 *  1. 绕过本机 VPN（不会形成回环）
 *  2. 从该 Network 对应的蜂窝通道出网 —— 这就是“借道基础流量”的落点
 *
 * 协议实现为最小可用子集：无认证(0x00)、CONNECT、UDP ASSOCIATE。
 */
class BoundSocks5Server(
    private val context: android.content.Context,
    private val upstream: Network,
    private val listenPort: Int = 1080,
    private val onEvent: ((String) -> Unit)? = null,
) {
    private val TAG = "BoundSocks5"
    private val running = AtomicBoolean(false)
    private val pool = Executors.newCachedThreadPool()
    private var server: ServerSocket? = null
    private val connections = AtomicLong(0)

    private fun ifaceOf(): String =
        context.getSystemService(android.net.ConnectivityManager::class.java)
            .getLinkProperties(upstream)?.interfaceName ?: "?"

    val stats: Long get() = connections.get()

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
                ev("SOCKS5 已监听 127.0.0.1:$listenPort → ${ifaceOf()}")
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

            // 1) 方法协商：只接受无认证
            val buf = ByteArray(256)
            if (!readFully(ins, buf, 2)) return
            val nmethods = buf[1].toInt() and 0xFF
            if (!readFully(ins, buf, nmethods)) return
            val supportsNoAuth = (0 until nmethods).any { buf[it].toInt() == 0x00 }
            if (!supportsNoAuth) {
                out.write(byteArrayOf(0x05, 0xFF.toByte())); out.flush(); return
            }
            out.write(byteArrayOf(0x05, 0x00)); out.flush()

            // 2) 请求
            if (!readFully(ins, buf, 4)) return
            val cmd = buf[1].toInt()
            val atyp = buf[3].toInt()
            val host: String
            when (atyp) {
                0x01 -> { // IPv4
                    if (!readFully(ins, buf, 4)) return
                    host = buf.take(4).joinToString(".") { (it.toInt() and 0xFF).toString() }
                }
                0x03 -> { // domain
                    if (!readFully(ins, buf, 1)) return
                    val len = buf[0].toInt() and 0xFF
                    if (!readFully(ins, buf, len)) return
                    host = String(buf, 0, len, Charsets.US_ASCII)
                }
                0x04 -> { // IPv6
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

    // ---------- CONNECT ----------

    private fun handleConnect(client: Socket, out: OutputStream, host: String, port: Int) {
        val remote: Socket
        try {
            // ★ 借道核心：绑定到基础流量通道
            remote = upstream.socketFactory.createSocket()
            remote.tcpNoDelay = true
            val addr = upstream.getAllByName(host)  // 用该通道自己的 DNS 解析
            remote.connect(InetSocketAddress(addr.firstOrNull() ?: throw java.net.UnknownHostException(host), port), 8000)
        } catch (e: Exception) {
            ev("✘ $host:$port 连接失败: ${e.message}")
            reply(out, 0x05)
            runCatching { client.close() }
            return
        }
        ev("→ $host:$port 已连上")
        reply(out, 0x00)
        relay(client, remote)
    }

    // ---------- UDP ASSOCIATE ----------
    //
    // 双 socket 结构，避免回包/封装包在同一 socket 上串扰：
    //   localUdp  : 127.0.0.1，与 tun2socks 通信（收 SOCKS5 UDP 封装包 / 发封装回包）
    //   relayUdp  : 绑定基础流量 Network，负责与公网目标收发原始 UDP
    // 流向: tun2socks → localUdp(解封装) → relayUdp(借道发出) → 公网
    //       公网 → relayUdp(收) → localUdp(封装) → tun2socks

    private fun handleUdpAssociate(client: Socket, out: OutputStream, clientPort: Int) {
        val localUdp: DatagramSocket
        val relayUdp: DatagramSocket
        try {
            localUdp = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
            relayUdp = DatagramSocket(0)
            // ★ 借道核心：绑定基础流量通道
            upstream.bindSocket(relayUdp)
        } catch (e: Exception) {
            ev("UDP 会话建立失败: ${e.message}")
            reply(out, 0x01); runCatching { client.close() }
            return
        }

        val localPort = localUdp.localPort
        reply(out, 0x00, "127.0.0.1", localPort)
        ev("UDP 会话建立 → ${ifaceOf()}")

        // 控制连接关闭（tun2socks 断开）即结束整个 UDP 会话
        val controlThread = Thread {
            try { client.getInputStream().read(ByteArray(64)) } catch (_: Exception) {}
            runCatching { localUdp.close() }
            runCatching { relayUdp.close() }
        }.apply { isDaemon = true; start() }

        // 回程泵：公网回包 → 封装 → tun2socks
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

        // 去程泵：tun2socks 封装包 → 解析 → 借道发出
        try {
            val rbuf = ByteArray(65536)
            val pkt = DatagramPacket(rbuf, rbuf.size)
            while (!localUdp.isClosed) {
                localUdp.receive(pkt)
                socksUdpClientPort = pkt.port  // 记住 tun2socks 的回包端口
                // 解析 SOCKS5 UDP 封装头: RSV(2) FRAG(1) ATYP(1) ADDR PORT
                if (pkt.length < 4) continue
                if (rbuf[2].toInt() != 0) continue // 不支持分片，丢弃 FRAG>0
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
                relayUdp.send(send) // 从基础通道出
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
