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
        const val ACTION_QUERY = "com.flowfree.QUERY"   // UI 进程询问运行状态
        const val EXTRA_PACKAGES = "extra_packages"
        const val EXTRA_IFACE = "extra_iface"   // 基础流量通道名
        const val CHANNEL_ID = "flowfree_fg"

        @Volatile var isRunning = false
            private set
        @Volatile var isStopping = false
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
            ACTION_START -> {
                // startForegroundService 必须立刻 startForeground，否则 5 秒超时直接杀进程
                //（这就是"第一次正常、之后再点必闪退"的原因：isRunning 早退路径漏了它）
                startForeground(1, buildNotification())
                if (isRunning) broadcastState(true) else startVpn(intent)
            }
            ACTION_STOP -> {
                if (isRunning) {
                    stopVpn()
                } else {
                    runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                    stopSelf()
                }
            }
            ACTION_QUERY -> {
                // UI 进程问状态（跨进程，静态变量不可见，只能广播回来）
                broadcastState(isRunning)
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startVpn(intent: Intent) {
        // 上一次的 hev 原生引擎若还没退干净，再进 main_from_str 会 SIGSEGV 杀进程。
        // 停止中 → 拒绝本次启动（startForeground 已在 onStartCommand 调过，安全返回）
        if (isStopping) {
            broadcastLog("上一次会话还在清理中，请等 2~3 秒再启动")
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
            return
        }
        if (isRunning) return
        val packages = intent.getStringArrayExtra(EXTRA_PACKAGES)?.toSet()
            ?: selectedPackages(this)
        val freeIface = intent.getStringExtra(EXTRA_IFACE) ?: savedIface(this) ?: "eth1.2"

        val cm = getSystemService(android.net.ConnectivityManager::class.java)
        // 免费通道：用户选择（默认 eth1.2，基础流量）
        val freeNet = cm.allNetworks.firstOrNull {
            cm.getLinkProperties(it)?.interfaceName == freeIface
        }
        if (freeNet == null) {
            FileLog.e(TAG, "free iface $freeIface not found among networks")
            stopSelf()
            return
        }
        // 娱乐通道（DNS/兜底）：eth1.21，找不到就用当前默认网络
        val paidNet = cm.allNetworks.firstOrNull {
            cm.getLinkProperties(it)?.interfaceName == "eth1.21"
        } ?: cm.activeNetwork
        if (paidNet == null) {
            FileLog.e(TAG, "no paid network (eth1.21) found")
            stopSelf()
            return
        }
        upstreamNetwork = paidNet
        instance = this
        isRunning = true

        // 1) 双通道 SOCKS5：免费优先、娱乐兜底、DNS走娱乐
        socksServer = BoundSocks5Server(this, freeNet, paidNet, 1080) { line ->
            broadcastLog(line)
        }.also { it.start() }

        // 2) 建 TUN（Java helper：Kotlin 2.3 下 inner-class Builder 构造受限）
        // v3.4 关键修正：underlying 网络传「免费通道」——娱乐通道流量耗尽后
        // 运营商把它整个关闭，Android 会因 underlying 不可用而判定 VPN 无效，
        // 应用根本不把流量交给 VPN（表现为：代理零日志、应用全部直连失败）。
        // SOCKS5 上游 socket 都是自己 bindSocket 指定通道的，TUN underlying
        // 传哪个都不影响出网方向，只影响系统对该 VPN 的可用性判定。
        val fd = try {
            val f = TunOpener.open(this, "FlowFree", 8500, "26.26.26.1", "26.26.26.2", freeNet,
                packages.toTypedArray())
            broadcastLog(TunOpener.lastReport)
            f
        } catch (e: Exception) {
            FileLog.e(TAG, "establish failed", e)
            broadcastLog("✘ TUN 建立失败: ${e.message}")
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

        FileLog.i(TAG, "VPN started: free=$freeIface paid=eth1.21 apps=${packages.size}")
        broadcastLog("免流代理已启动 → 免费通道 $freeIface（TUN underlying）")
        broadcastLog("捕获应用(${packages.size}): ${packages.take(5).joinToString(", ")}" +
            if (packages.size > 5) " 等" else "")
        broadcastState(true)

        // TUN 吞吐探针：hev 统计 10 秒零变化则给出明确诊断日志
        var lastTunTotal = 0L
        var idleTicks = 0

        // 流量统计轮询（1s）：hev 隧道总字节 + SOCKS5 免/计分流字节；每10条出一次心跳日志
        statsThread = Thread {
            var tick = 0
            while (isRunning) {
                try {
                    val s = tunnelStats()
                    val socks = socksServer
                    val i = Intent("com.flowfree.STATE").setPackage(packageName)
                        .putExtra("txBytes", s?.get(0) ?: 0).putExtra("rxBytes", s?.get(1) ?: 0)
                        .putExtra("freeBytes", socks?.freeTraffic ?: 0)
                        .putExtra("paidBytes", socks?.paidTraffic ?: 0)
                    sendBroadcast(i)
                    // TUN 吞吐探针：应用流量没进 VPN 时用户能立刻看到诊断而不是死寂
                    val tunTotal = (s?.get(0) ?: 0) + (s?.get(1) ?: 0)
                    if (tunTotal == lastTunTotal) {
                        if (++idleTicks == 10) broadcastLog(
                            "⚠ TUN 已 10 秒零流量：应用流量没有进入 VPN。" +
                            "请确认勾选了应用（点「选择走代理的应用」全选）")
                    } else {
                        idleTicks = 0
                        lastTunTotal = tunTotal
                    }
                    if (++tick % 10 == 1 && socks != null) {
                        broadcastLog("心跳: 累计连接=${socks.stats} " +
                            "免费↓${socks.freeTraffic / 1024}KB hev↑${(s?.get(0) ?: 0) / 1024}KB " +
                            "↓${(s?.get(1) ?: 0) / 1024}KB")
                    }
                } catch (_: Exception) {}
                try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
            }
        }.apply { isDaemon = true; start() }
    }

    private fun stopVpn() {
        if (!isRunning || isStopping) return
        isStopping = true
        isRunning = false
        // 立刻广播（UI 马上更新按钮状态），清理放后台
        broadcastState(false)
        FileLog.i(TAG, "stop requested")
        Thread {
            runCatching { stopTunnel() }   // 让 hev 主循环退出
            // 等 hev 原生线程真正退出（上限 5s）
            tunnelThread?.let { t ->
                var waited = 0
                while (t.isAlive && waited < 5_000) {
                    t.join(100); waited += 100
                }
            }
            tunnelThread = null
            statsThread?.interrupt()
            statsThread = null
            socksServer?.stop()
            socksServer = null
            upstreamNetwork = null
            instance = null
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            runCatching { stopSelf() }
            isStopping = false
            FileLog.i(TAG, "VPN stopped cleanly, killing tunnel process")
            // 结构性防闪退：杀掉 :tunnel 进程保证下次启动零残留。
            // 必须在最后一步（stopSelf 之后），进程消失前广播已发出。
            Thread.sleep(300)   // 给广播留出投递时间
            android.os.Process.killProcess(android.os.Process.myPid())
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
