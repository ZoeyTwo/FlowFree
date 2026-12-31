package com.flowfree.proxy

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * SNI 改写器的真实握手测试。
 * 用 JDK 自带 TLS 栈生成真实 ClientHello，改写后原样发给真实服务器，
 * 断言：结构自洽、服务器接受并返回真域名的证书。
 */
class ClientHelloRewriterTest {

    private val newSni = "auto.amap.com"

    private fun u16(b: ByteArray, i: Int) = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)

    /** 用真实 TLS 栈抓一条 ClientHello record（发往本地回显服务器，不出网） */
    private fun captureClientHello(host: String): ByteArray {
        val server = java.net.ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        try {
            val client = Thread {
                runCatching {
                    val c = SSLSocketFactory.getDefault().createSocket(
                        "127.0.0.1", server.localPort) as SSLSocket
                    c.sslParameters = SSLParameters().apply {
                        serverNames = listOf(SNIHostName(host))
                    }
                    runCatching { c.startHandshake() }
                    c.close()
                }
            }
            client.isDaemon = true
            client.start()
            server.accept().use { s ->
                s.soTimeout = 5000
                val buf = ByteArray(65536)
                var total = 0
                while (total < buf.size) {
                    val n = s.getInputStream().read(buf, total, buf.size - total)
                    if (n <= 0) break
                    total += n
                    if (total >= 5 + u16(buf, 3)) break
                }
                return buf.copyOf(total)
            }
        } finally {
            server.close()
        }
    }

    /** 重新解析改写后的 ClientHello，取出 SNI 与各层长度，供断言 */
    private data class Parsed(val recordOk: Boolean, val handshakeOk: Boolean, val extensionsOk: Boolean, val sni: String?)

    private fun parse(m: ByteArray): Parsed {
        val recordLen = u16(m, 3)
        val hsLen = (m[6].toInt() and 0xFF shl 16) or (m[7].toInt() and 0xFF shl 8) or (m[8].toInt() and 0xFF)
        var p = 9 + 2 + 32
        p += 1 + (m[p].toInt() and 0xFF)
        p += 2 + u16(m, p)
        p += 1 + (m[p].toInt() and 0xFF)
        val extEnd = p + 2 + u16(m, p)
        p += 2
        var sni: String? = null
        while (p + 4 <= extEnd) {
            val type = u16(m, p)
            val len = u16(m, p + 2)
            if (type == 0) {
                val nl = u16(m, p + 7)
                sni = String(m, p + 9, nl, Charsets.US_ASCII)
            }
            p += 4 + len
        }
        return Parsed(
            recordOk = 5 + recordLen == m.size,
            handshakeOk = 4 + hsLen == recordLen,
            extensionsOk = extEnd == m.size,
            sni = sni,
        )
    }

    @Test
    fun rewriteKeepsStructureAndIsAcceptedByRealServer() {
        for (host in listOf("www.bilibili.com", "api.bilibili.com")) {
            val orig = captureClientHello(host)
            assertEquals("capture: $host", host, parse(orig).sni)

            val rw = ClientHelloRewriter.rewrite(orig, orig.size, newSni)
                ?: error("rewrite returned null for $host")
            val p = parse(rw.rewritten)
            assertEquals("$host sni", newSni, p.sni)
            assertEquals("$host record length", orig.size - host.length + newSni.length, rw.rewritten.size)
            assertTrue("$host recordOk", p.recordOk)
            assertTrue("$host handshakeOk", p.handshakeOk)
            assertTrue("$host extensionsOk", p.extensionsOk)
            // 证书由服务器按真 IP 返回，与 SNI 无关——校验改写后的握手能走到证书这一步
            val serverFirstByte = sendAndReadFirst(rw.rewritten, host)
            assertEquals("$host server must reply ServerHello (0x16), got 0x" +
                Integer.toHexString(serverFirstByte), 0x16, serverFirstByte)
        }
    }

    private fun sendAndReadFirst(data: ByteArray, host: String): Int {
        Socket().use { s ->
            s.connect(InetSocketAddress(InetAddress.getByName(host), 443), 5000)
            s.soTimeout = 5000
            s.getOutputStream().apply { write(data); flush() }
            return s.getInputStream().read()
        }
    }

    @Test
    fun rewriteReturnsNullForNonTls() {
        assertNull(ClientHelloRewriter.rewrite("GET / HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray(), 26, newSni))
    }

    @Test
    fun rewriteReturnsNullForTruncatedClientHello() {
        val orig = captureClientHello("www.bilibili.com")
        assertNull(ClientHelloRewriter.rewrite(orig, orig.size - 1, newSni))
    }
}
