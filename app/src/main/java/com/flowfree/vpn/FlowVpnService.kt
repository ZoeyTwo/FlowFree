package com.flowfree.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.net.VpnService
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import com.flowfree.FileLog
import com.flowfree.MainActivity
import com.flowfree.proxy.BoundSocks5Server
import com.flowfree.probe.ChannelProber

/**
 * 前台 VPN 服务：
 *  1. per-app VPN 只捕获用户勾选的娱乐 App；
 *  2. TUN 交给 hev-socks5-tunnel，把 IP 流量转成 SOCKS5；
 *  3. SOCKS5 上游全部绑定到「基础流量」通道（探测得到的那条）。
 */
class FlowVpnService : VpnService() {

    companion object {
        const val TAG = "FlowVpnService"
        const val ACTION_START = "com.flowfree.START"
        const val ACTION_STOP = "com.flowfree.STOP"
        const val EXTRA_PACKAGES = "extra_packages"
        const val EXTRA_IFACE = "extra_iface"   // 基础流量通道名
        const val CHANNEL_ID = "flowfree_fg"

        @Volatile var isRunning = false
            private set
        var instance: FlowVpnService? = null
            private set

        fun selectedPackages(context: android.content.Context): Set<String> =
            context.getSharedPreferences("flowfree", 0)
                .getStringSet("packages", emptySet()) ?: emptySet()

        fun savePackages(context: android.content.Context, pkgs: Set<String>) {
            context.getSharedPreferences("flowfree", 0)
                .edit().putStringSet("packages", pkgs).apply()
        }

        fun savedIface(context: android.content.Context): String? =
            context.getSharedPreferences("flowfree", 0).getString("iface", null)

        fun saveIface(context: android.content.Context, iface: String) {
            context.getSharedPreferences("flowfree", 0)
                .edit().putString("iface", iface).apply()
        }
    }

    private var socksServer: BoundSocks5Server? = null
    private var nativeLoaded = false
    private var tunnelThread: Thread? = null
    private var statsThread: Thread? = null
    private var upstreamNetwork: Network? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startVpn(intent)
            ACTION_STOP -> stopVpn()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startVpn(intent: Intent) {
        if (isRunning) return
        val packages = intent.getStringArrayExtra(EXTRA_PACKAGES)?.toSet()
            ?: selectedPackages(this)
        val ifaceName = intent.getStringExtra(EXTRA_IFACE) ?: savedIface(this)

        if (ifaceName.isNullOrEmpty()) {
            FileLog.e(TAG, "no probed iface; run probe first")
            stopSelf()
            return
        }

        // 重新拿到探测时记录的 Network（按 iface 名匹配即可——深蓝计费通道是 ETHERNET VLAN 形态）
        val cm = getSystemService(android.net.ConnectivityManager::class.java)
        val net = cm.allNetworks.firstOrNull { n ->
            cm.getLinkProperties(n)?.interfaceName == ifaceName
        }
        if (net == null) {
            FileLog.e(TAG, "iface $ifaceName not found among networks")
            stopSelf()
            return
        }
        upstreamNetwork = net

        startForeground(1, buildNotification())
        instance = this
        isRunning = true

        // 1) 启动绑定基础通道的 SOCKS5；连接事件实时转给 UI
        socksServer = BoundSocks5Server(this, net, 1080) { line ->
            broadcastLog(line)
        }.also { it.start() }

        // 2) 建 TUN（Java helper：Kotlin 2.3 下 inner-class Builder 构造受限）
        val fd = try {
            TunOpener.open(this, "FlowFree", 8500, "26.26.26.1", "26.26.26.2", net,
                packages.toTypedArray())
        } catch (e: Exception) {
            FileLog.e(TAG, "establish failed", e)
            isRunning = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        // 3) 启动 hev-socks5-tunnel
        if (!nativeLoaded) {
            FileLog.e(TAG, "native lib not loaded; cannot start tunnel")
            isRunning = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        tunnelThread = Thread { runTunnel(fd, packages) }.apply { isDaemon = false; start() }

        FileLog.i(TAG, "VPN started: iface=$ifaceName apps=${packages.size}")
        broadcastLog("代理已启动 → $ifaceName")
        broadcastState(true)

        // 流量统计轮询（1s），广播给 UI 显示本次会话字节量
        statsThread = Thread {
            while (isRunning) {
                try {
                    val s = tunnelStats() ?: break
                    val i = Intent("com.flowfree.STATE").setPackage(packageName)
                        .putExtra("txBytes", s[0]).putExtra("rxBytes", s[1])
                    sendBroadcast(i)
                } catch (_: Exception) {}
                try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
            }
        }.apply { isDaemon = true; start() }
    }

    private fun stopVpn() {
        if (!isRunning) return
        isRunning = false
        // 后台线程做耗时清理，避免主线程 ANR
        Thread {
            runCatching { stopTunnel() }   // 让 hev 主循环退出
            tunnelThread?.join(3000)
            tunnelThread = null
            statsThread?.interrupt()
            statsThread = null
            socksServer?.stop()
            socksServer = null
            upstreamNetwork = null
            instance = null
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            runCatching { stopSelf() }
            broadcastState(false)
            FileLog.i(TAG, "VPN stopped")
        }.start()
    }

    override fun onDestroy() {
        stopVpn()
        super.onDestroy()
    }

    private fun broadcastLog(line: String) {
        val i = Intent("com.flowfree.STATE").setPackage(packageName)
            .putExtra("log", line)
        sendBroadcast(i)
    }

    /** longArray[4] = {txBytes, rxBytes, txPackets, rxPackets}，未加载时返回 null */
    private fun tunnelStats(): LongArray? =
        if (nativeLoaded) try {
            tunnelStatsNative()
        } catch (t: Throwable) {   // Throwable：UnsatisfiedLinkError 等不能杀进程
            FileLog.e(TAG, "tunnelStats failed", t)
            null
        } else null

    private fun broadcastState(running: Boolean) {
        val i = Intent("com.flowfree.STATE").setPackage(packageName)
            .putExtra("running", running)
        sendBroadcast(i)
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "FlowFree 代理", NotificationManager.IMPORTANCE_LOW))
        }
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        val stopPi = PendingIntent.getService(
            this, 1, Intent(this, FlowVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("FlowFree 运行中")
            .setContentText("娱乐流量正借道基础流量通道")
            .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "停止", stopPi).build())
            .setContentIntent(pi)
            .build()
    }

    // ---------- native tunnel ----------

    private fun runTunnel(tunFd: Int, packages: Set<String>) {
        // 键名对齐本仓库 hev-socks5-tunnel conf/main.yml。
        // mapdns：把 TUN 内对 26.26.26.2:53 的 DNS 查询交给 hev 内置假 DNS 处理，
        // A 记录替换为 100.64.0.0/10 池内假 IP；应用连假 IP 时 hev 查回域名，
        // 以「域名」形式发给 SOCKS5 —— 我们的服务端用上游通道自己的 DNS 解析。
        // 这样解决了"假 DNS 地址不可路由导致勾选应用全部断网"的问题。
        val yaml = """
            tunnel:
              mtu: 8500
              ipv4: 26.26.26.1
              ipv6: 'fc00::1'
              icmp: 'off'
            socks5:
              port: 1080
              address: 127.0.0.1
              udp: 'udp'
            mapdns:
              address: 26.26.26.2
              port: 53
              network: 100.64.0.0
              netmask: 255.192.0.0
              cache-size: 10000
            misc:
              log-level: 'warn'
              task-stack-size: 20480
              connect-timeout: 8000
        """.trimIndent()
        FileLog.i(TAG, "hev config:\n$yaml")
        try {
            runHevTunnel(yaml.toByteArray(Charsets.UTF_8), tunFd)
        } catch (e: Throwable) {
            FileLog.e(TAG, "hev tunnel error", e)
        } finally {
            runCatching { android.os.ParcelFileDescriptor.adoptFd(tunFd).close() }
            FileLog.i(TAG, "hev tunnel exited")
        }
    }

    /** native 实现（cpp/native-lib.cpp） */
    private external fun runHevTunnel(configYaml: ByteArray, tunFd: Int): Int
    private external fun stopTunnel()
    private external fun tunnelStatsNative(): LongArray

    override fun onCreate() {
        super.onCreate()
        try {
            System.loadLibrary("hev-socks5-tunnel-jni")
            nativeLoaded = true
            FileLog.i(TAG, "native lib loaded ok")
        } catch (e: Throwable) {
            nativeLoaded = false
            FileLog.e(TAG, "native lib load FAILED", e)
        }
    }
}
