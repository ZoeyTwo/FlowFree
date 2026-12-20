package com.flowfree

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.VpnService
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import com.flowfree.probe.ChannelProber
import com.flowfree.vpn.FlowVpnService
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : Activity() {

    // ---- UI 组件 ----
    private lateinit var statusBadge: TextView
    private lateinit var verdictView: TextView
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button
    private lateinit var channelSpinner: Spinner
    private lateinit var statsView: TextView
    private lateinit var proxyLogView: TextView
    private lateinit var appListContainer: LinearLayout
    private lateinit var btnSelectAll: Button
    private lateinit var btnClearAll: Button
    private lateinit var btnShowSystem: Button

    // ---- 状态 ----
    private var lastResult: ChannelProber.Result? = null
    private var probing = false
    private var showSystemApps = false
    private var appInfos: List<Pair<String, String>> = emptyList()
    private val knownChannels = mutableListOf<String>()
    private val proxyLogLines = ArrayDeque<String>()

    private val defaultPick = listOf(
        "com.highmodemand", "com.autonavi.amap", "com.netease.cloudmusic",
        "com.tencent.qqmusic", "com.kugou.android", "cn.kuwo.player",
        "com.ximalaya.cloudmusic", "fm.ximalaya.tingcar", "tv.danmaku.bili",
        "com.ss.android.ugc.aweme", "com.tencent.qqlive", "com.youku.phone",
        "com.baidu.BaiduMap", "com.sdu.didi.psnger", "com.tencent.mm",
        "com.eg.android.AlipayGphone",
    )

    /** eth1.21 实测可用，探测后自动置顶 */
    private val preferredChannel = "eth1.21"

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            intent ?: return
            runOnUiThread {
                when {
                    intent.hasExtra("log") -> appendProxyLog(intent.getStringExtra("log") ?: "")
                    intent.hasExtra("txBytes") -> {
                        val tx = intent.getLongExtra("txBytes", 0)
                        val rx = intent.getLongExtra("rxBytes", 0)
                        statsView.text = "↑ ${fmtBytes(tx)}   ↓ ${fmtBytes(rx)}"
                    }
                    intent.hasExtra("running") -> {
                        val running = intent.getBooleanExtra("running", false)
                        setRunningUi(running)
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FileLog.sessionStart(this)
        FileLog.installCrashHook()
        FileLog.i("Main", "App started, sdk=${android.os.Build.VERSION.SDK_INT}")

        setContentView(buildUi())
        registerReceiver(stateReceiver, IntentFilter("com.flowfree.STATE"))
        loadAppList()
        startProbe()
    }

    // ---------- UI 构建 ----------

    private fun buildUi(): android.view.View {
        val root = ScrollView(this).apply { setBackgroundColor(0xFF0D1117.toInt()) }
        val pad = (resources.displayMetrics.density * 14).toInt()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }
        root.addView(content)

        // 标题
        content.addView(text("FlowFree", 26f, bold = true, color = 0xFF58A6FF.toInt()))
        content.addView(text("娱乐流量借道基础流量通道", 13f, color = 0xFF8B949E.toInt()))
        content.addView(spacer(16))

        // 状态卡片
        val statusCard = card()
        statusBadge = TextView(this).apply {
            text = "探测中…"
            textSize = 13f
            setPadding(18, 6, 18, 6)
            setTextColor(0xFFE3B341.toInt())
            background = pill(0x33E3B341.toInt())
            setTypeface(null, Typeface.BOLD)
        }
        statusCard.addView(statusBadge)
        verdictView = text("", 14f, color = 0xFFC9D1D9.toInt())
        statusCard.addView(spacer(8))
        statusCard.addView(verdictView)
        content.addView(statusCard)
        content.addView(spacer(12))

        // 按钮行
        btnStart = button("启动代理", accent = true)
        btnStop = button("停止", accent = false).apply { isEnabled = false }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(btnStart, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            setMargins(0, 0, 8, 0) })
        row.addView(btnStop, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            setMargins(8, 0, 0, 0) })
        content.addView(row)
        content.addView(spacer(8))
        content.addView(button("重新探测", accent = false).apply {
            setOnClickListener { startProbe() }
        })
        content.addView(spacer(16))

        // 通道卡片
        val chCard = card()
        chCard.addView(text("借道通道", 15f, bold = true, color = 0xFFE6EDF3.toInt()))
        chCard.addView(spacer(8))
        channelSpinner = Spinner(this).apply {
            background = pill(0x33000000, stroke = 0xFF30363D.toInt())
            setPadding(14, 10, 14, 10)
        }
        chCard.addView(channelSpinner)
        chCard.addView(spacer(6))
        chCard.addView(text("实测可用: eth1.21（默认通道）", 12f, color = 0xFF8B949E.toInt()))
        content.addView(chCard)
        content.addView(spacer(16))

        // 运行状态卡片（流量 + 代理日志）
        val runCard = card()
        runCard.addView(text("本次会话", 15f, bold = true, color = 0xFFE6EDF3.toInt()))
        statsView = text("↑ 0 B   ↓ 0 B", 22f, bold = true, color = 0xFF3FB950.toInt())
            .apply { setTypeface(Typeface.MONOSPACE, Typeface.BOLD) }
        runCard.addView(spacer(6))
        runCard.addView(statsView)
        runCard.addView(spacer(10))
        runCard.addView(text("代理日志", 13f, bold = true, color = 0xFF8B949E.toInt()))
        proxyLogView = TextView(this).apply {
            textSize = 11f
            setTextColor(0xFF7EE787.toInt())
            typeface = Typeface.MONOSPACE
        }
        runCard.addView(spacer(4))
        runCard.addView(proxyLogView)
        content.addView(runCard)
        content.addView(spacer(16))

        // 应用选择卡片
        val appCard = card()
        appCard.addView(text("走代理的应用", 15f, bold = true, color = 0xFFE6EDF3.toInt()))
        appCard.addView(spacer(8))
        val selRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnSelectAll = button("全选", small = true)
        btnClearAll = button("清空", small = true)
        btnShowSystem = button("显示系统应用", small = true)
        listOf(btnSelectAll, btnClearAll, btnShowSystem).forEachIndexed { i, b ->
            selRow.addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(if (i == 0) 0 else 6, 0, 0, 0) })
        }
        appCard.addView(selRow)
        appCard.addView(spacer(8))
        appListContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        appCard.addView(appListContainer)
        content.addView(appCard)

        btnStart.setOnClickListener { requestVpnAndStart() }
        btnStop.setOnClickListener {
            startService(Intent(this, FlowVpnService::class.java).setAction(FlowVpnService.ACTION_STOP))
        }
        btnSelectAll.setOnClickListener { setAllChecked(true) }
        btnClearAll.setOnClickListener { setAllChecked(false) }
        btnShowSystem.setOnClickListener {
            showSystemApps = !showSystemApps
            btnShowSystem.text = if (showSystemApps) "隐藏系统应用" else "显示系统应用"
            renderAppList()
        }
        return root
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(20, 18, 20, 18)
        background = GradientDrawable().apply {
            cornerRadius = 16f * resources.displayMetrics.density
            setColor(0xFF161B22.toInt())
            setStroke(1, 0xFF30363D.toInt())
        }
    }

    private fun pill(bg: Int, stroke: Int = 0) = GradientDrawable().apply {
        cornerRadius = 999f
        setColor(bg)
        if (stroke != 0) setStroke(1, stroke)
    }

    private fun text(s: String, size: Float, bold: Boolean = false, color: Int = 0xFFC9D1D9.toInt()) =
        TextView(this).apply {
            text = s; textSize = size; setTextColor(color)
            if (bold) setTypeface(null, Typeface.BOLD)
        }

    private fun button(label: String, accent: Boolean = false, small: Boolean = false) =
        Button(this).apply {
            text = label
            textSize = if (small) 13f else 15f
            isAllCaps = false
            setTextColor(if (accent) 0xFFFFFFFF.toInt() else 0xFFC9D1D9.toInt())
            background = GradientDrawable().apply {
                cornerRadius = 12f * resources.displayMetrics.density
                setColor(if (accent) 0xFF238636.toInt() else 0xFF21262D.toInt())
                setStroke(1, 0xFF30363D.toInt())
            }
            setPadding(0, 14, 0, 14)
        }

    private fun spacer(h: Int) = android.view.View(this).apply {
        layoutParams = LinearLayout.LayoutParams(0, h * resources.displayMetrics.density.toInt())
    }

    private fun setRunningUi(running: Boolean) {
        btnStart.isEnabled = !running
        btnStop.isEnabled = running
        statusBadge.text = if (running) "● 运行中" else "已停止"
        statusBadge.setTextColor(if (running) 0xFF3FB950.toInt() else 0xFF8B949E.toInt())
        statusBadge.background = pill(if (running) 0x333FB950.toInt() else 0x338B949E.toInt())
        if (!running) statsView.text = "↑ 0 B   ↓ 0 B"
    }

    private fun appendProxyLog(line: String) {
        proxyLogLines.addLast("${hhmmss()}  $line")
        while (proxyLogLines.size > 30) proxyLogLines.removeFirst()
        proxyLogView.text = proxyLogLines.joinToString("\n")
    }

    private fun hhmmss(): String =
        String.format(Locale.US, "%tT", java.util.Date())

    private fun fmtBytes(b: Long): String {
        if (b < 1024) return "$b B"
        val kb = b / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.2f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }

    // ---------- 业务逻辑 ----------

    private fun startProbe() {
        if (probing) return
        probing = true
        btnStart.isEnabled = false
        statusBadge.text = "探测中…"
        statusBadge.setTextColor(0xFFE3B341.toInt())
        statusBadge.background = pill(0x33E3B341.toInt())
        verdictView.text = ""
        FileLog.i("Main", "probe begin")
        thread {
            val result = try {
                ChannelProber.probe(this) { FileLog.i("Probe", it) }
            } catch (e: Exception) {
                FileLog.e("Probe", "probe crashed", e)
                null
            }
            runOnUiThread {
                probing = false
                if (result == null) {
                    verdictView.text = "✘ 探测异常，日志见 files/flowfree_log.txt"
                    return@runOnUiThread
                }
                lastResult = result
                verdictView.text = result.verdict
                FileLog.i("Probe", "VERDICT: ${result.verdict}")
                result.probes.forEach {
                    FileLog.i("Probe", "iface=${it.iface} def=${it.isDefault} " +
                        "pub=${it.canReachPublic} ${it.detail}")
                }

                knownChannels.clear()
                val reachable = result.probes.filter { it.canReachPublic }.map { it.iface }
                knownChannels.addAll(reachable)
                // eth1.21 置顶（实测唯一可用）
                if (knownChannels.contains(preferredChannel)) {
                    knownChannels.remove(preferredChannel)
                    knownChannels.add(0, preferredChannel)
                }
                if (knownChannels.isNotEmpty()) {
                    channelSpinner.adapter = ArrayAdapter(this,
                        android.R.layout.simple_spinner_dropdown_item, knownChannels)
                    // 实测 eth1.21（默认通道）可用 → 有它就选它，否则选探测推荐，再否则选第一个
                    val idx = when {
                        knownChannels.contains(preferredChannel) -> 0
                        else -> knownChannels.indexOf(result.bestChannel?.iface)
                            .takeIf { it >= 0 } ?: 0
                    }
                    channelSpinner.setSelection(idx, false)
                    FlowVpnService.saveIface(this, knownChannels[idx])
                }

                if (result.feasible || knownChannels.isNotEmpty()) {
                    btnStart.isEnabled = true
                    if (!result.feasible && knownChannels.contains(preferredChannel)) {
                        // 探测推荐了别的通道，但用户实测 eth1.21 可用 → 强制可用
                        FlowVpnService.saveIface(this, preferredChannel)
                        verdictView.text = "✔ 可行（使用实测通道 $preferredChannel）\n勾选应用后点「启动代理」"
                    }
                } else {
                    btnStart.isEnabled = false
                }
            }
        }
    }

    private fun requestVpnAndStart() {
        val selected = FlowVpnService.selectedPackages(this)
        if (selected.isEmpty()) {
            verdictView.text = "请先勾选至少一个应用"
            return
        }
        FileLog.i("Main", "request vpn consent, apps=$selected")
        try {
            val intent: Intent? = VpnService.prepare(this)
            if (intent == null) {
                launchVpnService()
            } else {
                startActivityForResult(intent, 100)
            }
        } catch (e: Exception) {
            FileLog.e("Main", "prepare() threw", e)
            verdictView.text = "✘ 无法请求 VPN 权限：${e.message}"
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 100 && resultCode == RESULT_OK) {
            launchVpnService()
        } else if (requestCode == 100) {
            FileLog.i("Main", "VPN consent denied")
            verdictView.text = "✘ VPN 授权被拒绝"
        }
    }

    private fun launchVpnService() {
        if (FlowVpnService.isRunning) return
        proxyLogLines.clear()
        appendProxyLog("正在启动…")
        val intent = Intent(this, FlowVpnService::class.java)
            .setAction(FlowVpnService.ACTION_START)
            .putExtra(FlowVpnService.EXTRA_IFACE, FlowVpnService.savedIface(this))
        startForegroundService(intent)
    }

    private fun setAllChecked(check: Boolean) {
        val cur = FlowVpnService.selectedPackages(this).toMutableSet()
        if (check) cur.addAll(appInfos.map { it.first }) else cur.clear()
        FlowVpnService.savePackages(this, cur)
        renderAppList()
    }

    private fun loadAppList() {
        thread {
            val pm = packageManager
            val apps = try {
                pm.getInstalledApplications(0)
                    .filter { it.packageName != packageName }
                    .map { Pair(it.packageName, pm.getApplicationLabel(it).toString()) }
                    .sortedBy { it.second.lowercase() }
            } catch (e: Exception) {
                FileLog.e("Main", "list apps failed", e)
                emptyList()
            }
            runOnUiThread {
                appInfos = apps
                val selected = FlowVpnService.selectedPackages(this).toMutableSet()
                if (selected.isEmpty()) {
                    val pkgs = apps.map { it.first }.toSet()
                    selected.addAll(defaultPick.filter { it in pkgs })
                    FlowVpnService.savePackages(this, selected)
                }
                renderAppList()
            }
        }
    }

    private fun renderAppList() {
        appListContainer.removeAllViews()
        val selected = FlowVpnService.selectedPackages(this)
        val launchable = try {
            packageManager.queryIntentActivities(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                .map { it.activityInfo.packageName }.toSet()
        } catch (e: Exception) { emptySet<String>() }

        for ((pkg, label) in appInfos) {
            val isSystem = pkg !in launchable
            if (isSystem && !showSystemApps) continue
            val cb = CheckBox(this).apply {
                text = (if (isSystem) "★ " else "") + label
                textSize = 13f
                setTextColor(0xFFC9D1D9.toInt())
                isChecked = pkg in selected
                setOnCheckedChangeListener { _, checked ->
                    val cur = FlowVpnService.selectedPackages(this@MainActivity).toMutableSet()
                    if (checked) cur.add(pkg) else cur.remove(pkg)
                    FlowVpnService.savePackages(this@MainActivity, cur)
                }
            }
            appListContainer.addView(cb, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    override fun onDestroy() {
        unregisterReceiver(stateReceiver)
        ChannelProber.cancel()
        FileLog.flush()
        super.onDestroy()
    }
}
