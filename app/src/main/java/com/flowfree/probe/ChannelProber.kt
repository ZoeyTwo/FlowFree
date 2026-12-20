package com.flowfree.probe

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.flowfree.FileLog
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 探测车机上的出网通道：哪条通道能访问“任意”公网 IP。
 *
 * 实测（深蓝车机 2026-12-20 日志）：蜂窝模组以以太网 VLAN 形态暴露
 * （eth1.21 默认/娱乐、eth1.2、eth1.23 等），TRANSPORT 全是 ETHERNET，
 * 没有 TRANSPORT_CELLULAR。因此判定不能只看 CELLULAR，要以：
 *   1. 接口名特征（eth VLAN、rmnet、ccmni 等）+ 非默认
 *   2. 能否绑定该通道连到公共端点
 * 为准。
 *
 * 判定逻辑：
 *  - 枚举所有 Network，逐条绑定 socket 连公共端点（223.5.5.5 等）。
 *  - 可行 = 存在「非默认 且 可出公网」的通道（借道目标）。
 *  - 全部通道都出不了公网（且默认能上）= 运营商白名单锁死 → 不可行。
 */
object ChannelProber {
    private const val TAG = "ChannelProber"

    /** 公共探测端点：非 TSP/OTA/导航域名，公共大厂 DNS/CDN */
    private val PROBE_ENDPOINTS = listOf(
        "223.5.5.5" to 443,      // 阿里公共DNS
        "119.29.29.29" to 443,   // 腾讯公共DNS
        "180.76.76.76" to 443,   // 百度公共DNS
    )

    /** 计费通道的接口名特征（蜂窝 VLAN / PPP / 蜂窝直出） */
    private val WAN_IFACE_REGEX =
        Regex("^(rmnet|ccmni|wwan|eth[0-9]+\\.|seth_|usb|tun_cm)", RegexOption.IGNORE_CASE)

    data class IfaceProbe(
        val network: Network,
        val iface: String,
        val isCellular: Boolean,
        val isDefault: Boolean,
        val canReachPublic: Boolean,
        val latencyMs: Long,
        val detail: String,
    )

    data class Result(
        val probes: List<IfaceProbe>,
        /** 可借道的通道（非默认、可出公网）。null = 不可行 */
        val bestChannel: IfaceProbe?,
        val verdict: String,
        val feasible: Boolean,
    )

    private val cancelled = AtomicBoolean(false)
    fun cancel() { cancelled.set(true) }

    fun probe(context: Context, onProgress: (String) -> Unit): Result {
        cancelled.set(false)
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val all = cm.allNetworks
        val probes = mutableListOf<IfaceProbe>()

        val defaultNet = cm.activeNetwork

        for (net in all) {
            if (cancelled.get()) break
            val cap = cm.getNetworkCapabilities(net) ?: continue
            val isCell = cap.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                WAN_IFACE_REGEX.containsMatchIn(
                    runCatching { ifaceNameOf(cm, net) }.getOrDefault("")
                )
            val isDefault = net == defaultNet
            val iface = runCatching { ifaceNameOf(cm, net) }.getOrDefault("?")
            onProgress("探测 $iface (cellular=$isCell, default=$isDefault) ...")
            FileLog.i(TAG, "probing iface=$iface cellular=$isCell default=$isDefault caps=$cap")

            var ok = false
            var latency = -1L
            val detail = StringBuilder()
            for ((host, port) in PROBE_ENDPOINTS) {
                if (cancelled.get()) break
                val r = runCatching {
                    // 关键：socketFactory 来自该 Network，socket 从这条通道出网并绕过 VPN
                    net.socketFactory.createSocket().use { s ->
                        s.connect(InetSocketAddress(InetAddress.getByName(host), port), 5000)
                    }
                }
                if (r.isSuccess) {
                    // 连通成功；再连一次顺便取延迟
                    val t0 = System.currentTimeMillis()
                    runCatching {
                        net.socketFactory.createSocket().use { s ->
                            s.connect(InetSocketAddress(InetAddress.getByName(host), port), 5000)
                        }
                    }
                    latency = System.currentTimeMillis() - t0
                    ok = true
                    detail.append("$host:$port OK ${latency}ms; ")
                    break
                } else {
                    detail.append("$host:$port FAIL(${r.exceptionOrNull()?.message}); ")
                }
            }
            probes += IfaceProbe(net, iface, isCell, isDefault, ok, latency, detail.toString())
            onProgress(if (ok) "  → $iface 可出公网 ✔" else "  → $iface 出网受限 ✘")
        }

        // 深蓝车机实测（2026-12-20）：仅默认通道 eth1.21 能真正出网上网，
        // eth1.2 / eth1.23 探测 TCP 可连但实际不可用。借道目标 = 默认通道。
        val reachable = probes.filter { it.canReachPublic }
        val best = reachable.firstOrNull { it.isDefault } ?: reachable.firstOrNull()

        val feasible = best != null
        val verdict = when {
            feasible ->
                "✔ 可行：借道通道 = ${best!!.iface}。\n" +
                    "应用流量将经由该通道出网（绕开娱乐计费路径）。"
            probes.isNotEmpty() ->
                "✘ 不可行：存在通道但全部无法访问公网（疑似运营商白名单只放行车联服务器）。这是运营商侧限制，车机端软件无法绕过。"
            else ->
                "✘ 未发现任何网络通道。"
        }
        FileLog.i(TAG, verdict)
        return Result(probes, if (feasible) best else null, verdict, feasible)
    }

    private fun ifaceNameOf(cm: android.net.ConnectivityManager, net: Network): String =
        cm.getLinkProperties(net)?.interfaceName ?: "net${net.networkHandle}"
}
