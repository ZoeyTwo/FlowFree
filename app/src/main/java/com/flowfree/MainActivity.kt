package com.flowfree

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.VpnService
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import com.flowfree.survey.SurveyTester
import com.flowfree.vpn.FlowVpnService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * v3.6 仪表盘界面：首屏只有启动开关、流量数字和当前通道。
 * 应用选择、日志、测绘、赞助收在「更多」里。代理/测绘/日志逻辑与 v3.5 相同。
 */
class MainActivity : Activity() {

    companion object {
        private const val BG = 0xFF000000.toInt()
        private const val TEXT = 0xFFF2F2F3.toInt()
        private const val MUTED = 0xFF9A9A9E.toInt()
        private const val OK = 0xFF5FC39C.toInt()
    }

    private lateinit var tester: SurveyTester
    private lateinit var logView: TextView
    private lateinit var scrollView: ScrollView
    private lateinit var spinner: Spinner
    private lateinit var btnTest: Button
    private lateinit var btnMonitor: Button
    private lateinit var btnQuick: Button
    private lateinit var btnApps: Button
    private lateinit var bigToggle: TextView
    private lateinit var statusText: TextView
    private lateinit var channelText: TextView
    private lateinit var morePanel: LinearLayout
    private lateinit var logCard: ScrollView
    private lateinit var statsView: TextView

    private var appInfos: List<Pair<String, String>> = emptyList()

    private var ifaces: List<Pair<String, android.net.Network>> = emptyList()
    private var monitorThread: Thread? = null
    private var testing = false
    private var nearBottom = true
    private var lastFree = 0L
    private var lastPaid = 0L
    private var lastStats: Map<String, LongArray> = emptyMap()
    private val ts = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            intent ?: return
            runOnUiThread {
                when {
                    intent.hasExtra("log") -> logLine("[代理] ${plain(intent.getStringExtra("log") ?: "")}")
                    intent.hasExtra("txBytes") -> {
                        lastFree = intent.getLongExtra("freeBytes", 0)
                        lastPaid = intent.getLongExtra("paidBytes", 0)
                        renderStats()
                    }
                    intent.hasExtra("running") -> setRunningUi(intent.getBooleanExtra("running", false))
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FileLog.sessionStart(this)
        installCrashForensics()
        tester = SurveyTester { logLine(it) }

        setContentView(buildUi())
        registerReceiver(stateReceiver, IntentFilter("com.flowfree.STATE"))
        setRunningUi(false)   // 运行状态以广播为准（服务在独立 :tunnel 进程）
        // 向服务进程询问当前运行状态（启动/停止后 UI 会收到 running 广播）
        startService(Intent(this, FlowVpnService::class.java)
            .setAction(FlowVpnService.ACTION_QUERY))
        logLine("FlowFree v3.6 免流代理")
        // 上次崩溃取证：堆栈头 20 行直接显示（SIGSEGV 等原生崩溃拿不到，
        // 但 Java 崩溃——比如 UnsatisfiedLinkError/IllegalState——都能抓到）
        val lastCrash = getSharedPreferences("flowfree", 0).getString("last_crash", null)
        if (lastCrash != null) {
            // 日志默认收起；崩溃记录看完即删，所以必须先把它展开
            morePanel.visibility = View.VISIBLE
            logCard.visibility = View.VISIBLE
            logLine("══ 上次崩溃堆栈（前20行）══")
            lastCrash.lineSequence().take(20).forEach { logLine("  $it") }
            logLine("══ 把以上内容发回电脑分析 ══")
            getSharedPreferences("flowfree", 0).edit().remove("last_crash").apply()
        } else {
            logLine("（无上次崩溃记录）")
        }
        thread {
            val cm = getSystemService(ConnectivityManager::class.java)
            val list = try {
                tester.listIfaces(cm)
            } catch (e: Exception) {
                logLine("枚举网口失败: ${e.message}")
                emptyList()
            }
            runOnUiThread {
                ifaces = list
                fillSpinner()
                logLine("发现网口: ${list.joinToString("、") { it.first }}")
            }
        }
    }

    // ---------- UI ----------

    private fun buildUi(): android.view.View {
        val dp = resources.displayMetrics.density
        val root = ScrollView(this).apply { setBackgroundColor(BG); isFillViewport = true }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((24 * dp).toInt(), (16 * dp).toInt(), (24 * dp).toInt(), (24 * dp).toInt())
        }
        root.addView(content)
        // 车机横屏：内容限宽，开关不会被拉成一条细带
        if (resources.configuration.screenWidthDp >= 600) {
            content.layoutParams = ViewGroup.LayoutParams((560 * dp).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        // ── 顶栏：名字 + 更多 ──
        val topRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        topRow.addView(text("FlowFree", 20f, bold = true, color = TEXT), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val btnMore = button("更多")
        topRow.addView(btnMore)
        content.addView(topRow)
        content.addView(spacer(24))

        // ── 大开关：整块可点，启动/停止 ──
        bigToggle = TextView(this).apply {
            textSize = 30f
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            setOnClickListener {
                if (isProxyRunning) startService(Intent(this@MainActivity, FlowVpnService::class.java)
                    .setAction(FlowVpnService.ACTION_STOP)) else requestVpnAndStart()
            }
        }
        content.addView(bigToggle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (132 * dp).toInt()))
        content.addView(spacer(16))

        statusText = text("", 17f, color = TEXT)
        content.addView(statusText)
        content.addView(spacer(4))
        channelText = text("", 13f, color = MUTED)
        content.addView(channelText)
        content.addView(spacer(16))

        // ── 流量数字 ──
        content.addView(text("本次借用的基础流量", 13f, color = MUTED))
        content.addView(spacer(4))
        statsView = TextView(this).apply {
            textSize = 40f
            setTextColor(TEXT)
            typeface = Typeface.MONOSPACE
        }
        content.addView(statsView)
        content.addView(spacer(24))

        // ── 应用 ──
        content.addView(text("走代理的应用", 13f, color = MUTED))
        content.addView(spacer(6))
        btnApps = button("选择应用")
        content.addView(btnApps)
        content.addView(spacer(16))

        // ── 更多：通道 / 日志 / 测绘 / 赞助（默认收起）──
        morePanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        morePanel.addView(text("借用哪条通道的基础流量", 13f, color = MUTED))
        morePanel.addView(spacer(6))
        spinner = Spinner(this).apply {
            background = rounded(0xFF1C1C1E.toInt(), 8f * dp)
            setPadding((12 * dp).toInt(), 0, (12 * dp).toInt(), 0)
        }
        morePanel.addView(spinner, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (48 * dp).toInt()))
        morePanel.addView(spacer(16))
        // ── 日志区（默认收起，从「更多 → 查看日志」打开）──
        logCard = ScrollView(this).apply {
            background = rounded(0xFF1C1C1E.toInt(), 8f * dp)
            setPadding((10 * dp).toInt(), (8 * dp).toInt(), (10 * dp).toInt(), (8 * dp).toInt())
            visibility = View.GONE
            setOnScrollChangeListener { v, _, _, _, _ -> nearBottom = !v.canScrollVertically(1) }
        }
        scrollView = logCard
        logView = TextView(this).apply {
            textSize = 12f
            setTextColor(MUTED)
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        logCard.addView(logView)
        morePanel.addView(logCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (300 * dp).toInt()))

        morePanel.addView(button("查看日志").apply {
            setOnClickListener { logCard.visibility = if (logCard.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
        })
        morePanel.addView(spacer(6))
        btnTest = button("开始测绘")
        btnMonitor = button("流量监控")
        btnQuick = button("补测：分片 / 证书 / 80 端口")
        morePanel.addView(btnTest)
        morePanel.addView(spacer(6))
        morePanel.addView(btnMonitor)
        morePanel.addView(spacer(6))
        morePanel.addView(btnQuick)
        morePanel.addView(spacer(6))
        morePanel.addView(button("清空日志").apply { setOnClickListener { logView.text = "" } })
        morePanel.addView(spacer(16))

        // 赞助：两张收款码并排，点开看大图
        morePanel.addView(text("觉得有用，可以请作者喝杯咖啡", 13f, color = MUTED))
        morePanel.addView(spacer(6))
        val qrRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (res in listOf(R.drawable.sponsor_alipay, R.drawable.sponsor_wechat)) {
            qrRow.addView(ImageView(this).apply {
                setImageResource(res)
                scaleType = ImageView.ScaleType.FIT_CENTER
                background = rounded(Color.WHITE, 8f * dp)
                setPadding((6 * dp).toInt(), (6 * dp).toInt(), (6 * dp).toInt(), (6 * dp).toInt())
                setOnClickListener { showQr(res) }
            }, LinearLayout.LayoutParams(0, (150 * dp).toInt(), 1f).apply {
                setMargins((4 * dp).toInt(), 0, (4 * dp).toInt(), 0) })
        }
        morePanel.addView(qrRow)
        content.addView(morePanel)
        btnMore.setOnClickListener {
            morePanel.visibility = if (morePanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        content.addView(spacer(16))

        btnApps.setOnClickListener { showAppPicker() }
        btnTest.setOnClickListener { startTest() }
        btnMonitor.setOnClickListener { toggleMonitor() }
        btnQuick.setOnClickListener { startQuickTest() }
        loadApps()
        return root
    }

    /** 后台加载可启动应用列表，按钮上显示已选数量 */
    private fun loadApps() {
        thread {
            val pm = packageManager
            val apps = try {
                pm.getInstalledApplications(0)
                    .filter {
                        it.packageName != packageName &&
                            pm.getLaunchIntentForPackage(it.packageName) != null
                    }
                    .map { it.packageName to pm.getApplicationLabel(it).toString() }
                    .sortedBy { it.second.lowercase() }
            } catch (e: Exception) {
                emptyList()
            }
            runOnUiThread {
                appInfos = apps
                updateAppsButton()
            }
        }
    }

    private fun updateAppsButton() {
        val n = FlowVpnService.selectedPackages(this).size
        btnApps.text = if (n == 0) "选择应用（还没选）" else "选择应用（已选 $n 个）"
    }

    private fun showAppPicker() {
        if (appInfos.isEmpty()) {
            logLine("应用列表还没加载完，稍后再点")
            return
        }
        val selected = FlowVpnService.selectedPackages(this).toMutableSet()
        // 首次打开默认预勾常见娱乐应用
        if (selected.isEmpty()) {
            val pkgs = appInfos.map { it.first }.toSet()
            selected.addAll(listOf(
                "com.highmodemand", "com.autonavi.amap", "com.netease.cloudmusic",
                "com.tencent.qqmusic", "com.kugou.android", "cn.kuwo.player",
                "com.ximalaya.cloudmusic", "fm.ximalaya.tingcar", "tv.danmaku.bili",
                "com.ss.android.ugc.aweme", "com.baidu.BaiduMap",
            ).filter { it in pkgs })
        }
        val labels = appInfos.map { it.second }
        val pkgs = appInfos.map { it.first }
        val checked = pkgs.map { it in selected }.toBooleanArray()
        val dlg = android.app.AlertDialog.Builder(this)
            .setTitle("勾选要走免流代理的应用")
            .setMultiChoiceItems(labels.toTypedArray(), checked) { _, which, isChecked ->
                if (isChecked) selected.add(pkgs[which]) else selected.remove(pkgs[which])
            }
            .setPositiveButton("确定") { d, _ ->
                // 以列表框最终勾选状态为准（全选按钮直接改 listView，不经 selected）
                val lv = (d as android.app.AlertDialog).listView
                val finalSel = mutableSetOf<String>()
                for (i in 0 until pkgs.size) {
                    if (lv.isItemChecked(i)) finalSel.add(pkgs[i])
                }
                FlowVpnService.savePackages(this, finalSel)
                updateAppsButton()
                logLine("已选 ${finalSel.size} 个应用走代理: " +
                    finalSel.take(8).joinToString("、") { p ->
                        appInfos.find { it.first == p }?.second ?: p })
            }
            .setNegativeButton("取消", null)
            .create()
        dlg.setOnShowListener {
            val btn = dlg.getButton(android.app.AlertDialog.BUTTON_NEUTRAL)
            btn?.text = "全选 / 取消全选"
            btn?.setOnClickListener {
                var all = true
                for (i in 0 until pkgs.size) if (!dlg.listView.isItemChecked(i)) { all = false; break }
                for (i in 0 until pkgs.size) dlg.listView.setItemChecked(i, !all)
            }
        }
        dlg.show()
    }

    private fun rounded(color: Int, radius: Float, stroke: Int = 0) = GradientDrawable().apply {
        cornerRadius = radius
        setColor(color)
        if (stroke != 0) setStroke((resources.displayMetrics.density).toInt().coerceAtLeast(1), stroke)
    }

    /** 收款码全屏查看 */
    private fun showQr(res: Int) {
        val iv = ImageView(this).apply {
            setImageResource(res); scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.WHITE)
        }
        android.app.AlertDialog.Builder(this).setView(iv).setPositiveButton("关闭", null).show()
    }

    private fun renderStats() {
        val n = lastFree + lastPaid
        statsView.text = if (n == 0L) "0 B" else fmtBytes(n)
        // v3.6 的代理只走免费通道，所以全部流量都记作借用基础流量
    }

    /** 崩溃取证：堆栈存 SharedPreferences，下次启动在日志区显示 */
    private fun installCrashForensics() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching {
                val sw = java.io.StringWriter()
                e.printStackTrace(java.io.PrintWriter(sw))
                getSharedPreferences("flowfree", 0).edit()
                    .putString("last_crash", "Thread: ${t.name}\n$sw").apply()
            }
            prev?.uncaughtException(t, e)
        }
    }

    private fun fillSpinner() {
        val names = ifaces.map { it.first }.filter { it.startsWith("eth1.") }
        val items = mutableListOf<String>().apply {
            addAll(names)
            // eth1.2 置顶为默认免流通道
            val i2 = indexOf("eth1.2")
            if (i2 > 0) { removeAt(i2); add(0, "eth1.2") }
        }
        spinner.adapter = android.widget.ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, items)
    }

    private fun setRunningUi(running: Boolean) {
        isProxyRunning = running
        bigToggle.text = if (running) "停止" else "启动"
        bigToggle.setTextColor(if (running) TEXT else Color.BLACK)
        bigToggle.background = rounded(if (running) 0xFF2C2C2E.toInt() else Color.WHITE, 14f * resources.displayMetrics.density)
        statusText.text = if (running) "代理运行中，勾选的应用走基础流量" else "代理未启动"
        statusText.setTextColor(if (running) OK else MUTED)
    }

    private fun text(s: String, size: Float, bold: Boolean = false, color: Int = TEXT) =
        TextView(this).apply {
            text = s; textSize = size; setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

    private fun button(label: String) = Button(this).apply {
        text = label
        textSize = 14f
        isAllCaps = false
        setTextColor(TEXT)
        background = rounded(0xFF2C2C2E.toInt(), 8f * resources.displayMetrics.density)
        minHeight = (48 * resources.displayMetrics.density).toInt()
        minimumHeight = minHeight
    }

    private fun spacer(h: Int) = android.view.View(this).apply {
        layoutParams = LinearLayout.LayoutParams(0, (h * resources.displayMetrics.density).toInt())
    }

    // ---------- 代理 ----------

    private fun requestVpnAndStart() {
        val selected = FlowVpnService.selectedPackages(this)
        if (selected.isEmpty()) {
            logLine("✘ 请先点「选择走代理的应用」勾选至少一个应用")
            return
        }
        val freeIface = spinner.selectedItem as? String ?: "eth1.2"
        FlowVpnService.saveIface(this, freeIface)
        logLine("请求 VPN 授权…（免流通道=$freeIface）")
        try {
            val prep: Intent? = VpnService.prepare(this)
            if (prep == null) launchVpnService(freeIface)
            else startActivityForResult(prep, 100)
        } catch (e: Exception) {
            logLine("✘ VPN 授权请求失败: ${e.message}")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 100 && resultCode == RESULT_OK) {
            launchVpnService(spinner.selectedItem as? String ?: "eth1.2")
        } else if (requestCode == 100) {
            logLine("✘ VPN 授权被拒绝")
        }
    }

    private fun launchVpnService(freeIface: String) {
        if (isProxyRunning) {
            logLine("代理已在运行中（如需重启请先停止）")
            return
        }
        val intent = Intent(this, FlowVpnService::class.java)
            .setAction(FlowVpnService.ACTION_START)
            .putExtra(FlowVpnService.EXTRA_IFACE, freeIface)
        startForegroundService(intent)
    }

    @Volatile private var isProxyRunning = false

    // ---------- 测绘 ----------

    private fun logLine(line: String) {
        runOnUiThread {
            logView.append("${ts.format(Date())}  $line\n")
            if (logView.text.length > 500_000) {
                val t = logView.text
                logView.text = t.subSequence(t.length - 300_000, t.length)
                logView.append("\n…（更早日志已截断）\n")
            }
            // 只在用户本来就在底部时才跟随；直接 scrollTo 日志区自身，
            // 不用 fullScroll（它会移动焦点、连带滚动外层页面，导致阅读位置被打断）
            if (nearBottom) scrollView.post {
                val child = scrollView.getChildAt(0)
                scrollView.scrollTo(0, (child.height - scrollView.height).coerceAtLeast(0))
            }
        }
    }

    /** 车机字体不一定有这些符号，换成文字 */
    private fun plain(l: String) = l.replace("✔", "[成功]").replace("✘", "[失败]")
        .replace("⚠", "[注意]").replace("◈", "[改写]").replace("☑", "[直连]")

    private fun fmtBytes(b: Long): String {
        if (b < 1024) return "$b B"
        val kb = b / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.2f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }

    private fun startTest() {
        if (testing) return
        val sel = spinner.selectedItem as? String ?: return
        testing = true
        btnTest.isEnabled = false
        nearBottom = true
        thread {
            try {
                val targets = ifaces.filter { it.first == sel } +
                    ifaces.filter { it.first == "eth1.21" }
                val resolver = ifaces.firstOrNull { it.first == "eth1.21" }?.second
                val cm = getSystemService(ConnectivityManager::class.java)
                if (targets.isEmpty() || resolver == null) {
                    logLine("缺网口（需要 $sel 与 eth1.21）")
                } else {
                    logLine("═══ 开始测绘 $sel + eth1.21 基准 ═══")
                    for ((name, net) in targets.distinctBy { it.first }) {
                        logLine("── $name 连通性: 223.5.5.5:443 ${tester.quickReach(net)}")
                        tester.deepTest(name, net, resolver, cm)
                    }
                    logLine("═══ 测绘全部完成 ✔ ═══")
                }
            } catch (e: Exception) {
                logLine("测试异常: ${e.message}")
                FileLog.e("Survey", "test crashed", e)
            } finally {
                runOnUiThread {
                    testing = false
                    btnTest.isEnabled = true
                }
            }
        }
    }

    private fun startQuickTest() {
        if (testing) return
        testing = true
        btnQuick.isEnabled = false
        nearBottom = true
        thread {
            try {
                val net = ifaces.firstOrNull { it.first == "eth1.2" }?.second
                    ?: ifaces.firstOrNull { it.first == "eth1.23" }?.second
                val resolver = ifaces.firstOrNull { it.first == "eth1.21" }?.second
                if (net == null || resolver == null) {
                    logLine("缺网口（需要 eth1.2 或 eth1.23，以及 eth1.21）")
                } else {
                    tester.decisiveTest("eth1.2", net, resolver)
                    logLine("═══ 补测完成 ✔ ═══")
                }
            } catch (e: Exception) {
                logLine("补测异常: ${e.message}")
                FileLog.e("Survey", "quick crashed", e)
            } finally {
                runOnUiThread {
                    testing = false
                    btnQuick.isEnabled = true
                }
            }
        }
    }

    private fun toggleMonitor() {
        val t = monitorThread
        if (t != null) {
            t.interrupt()
            monitorThread = null
            btnMonitor.text = "流量监控"
            logLine("── 流量监控已停止 ──")
            return
        }
        logLine("── 流量监控开始（1秒采样，只显示有流量的网口）──")
        btnMonitor.text = "停止流量监控"
        monitorThread = thread {
            try {
                var sysAvailable = true
                while (!Thread.currentThread().isInterrupted) {
                    val now = if (sysAvailable) tester.ifaceStats().ifEmpty {
                        sysAvailable = false
                        logLine("（/sys/class/net 读不到，退回 /proc/net/dev）")
                        tester.procNetDev()
                    } else tester.procNetDev()
                    if (now.isEmpty()) {
                        logLine("（/proc/net/dev 也读不到，流量监控不可用。）")
                        break
                    }
                    for ((name, cur) in now) {
                        val prev = lastStats[name] ?: continue
                        val dr = cur[0] - prev[0]
                        val dt = cur[1] - prev[1]
                        if (dr > 1024 || dt > 1024) {
                            logLine("流量 $name  ↓ ${fmtBytes(dr)}/s  ↑ ${fmtBytes(dt)}/s")
                        }
                    }
                    lastStats = now
                    Thread.sleep(1000)
                }
            } catch (_: InterruptedException) {
            } catch (e: Exception) {
                logLine("监控异常: ${e.message}")
            }
            runOnUiThread {
                monitorThread = null
                btnMonitor.text = "流量监控"
            }
        }
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(stateReceiver) }
        super.onDestroy()
    }
}

