# FlowFree — 深蓝车机「娱乐流量借道基础流量」

免 root 的 Android App：在深蓝车机上把勾选的娱乐 App（网易云 / B站 / 抖音 / 高德……）
的网络流量经内置代理从**基础流量通道**送出，娱乐流量（10G/月）额度零消耗。

> 实测机型：深蓝 S7 车机（Android 11）。蜂窝模组以以太网 VLAN 形态暴露
> （eth1.21 默认通道 / eth1.2 / eth1.23），实测仅 **eth1.21** 能出公网，App 已默认使用。

## 工作原理

```
勾选的娱乐 App
   │  per-app VPN（只捕获勾选应用，系统/车控流量不受影响）
   ▼
TUN ──▶ hev-socks5-tunnel（native，IP 流量 → SOCKS5，含 mapdns 假 DNS）
   │  SOCKS5 → 127.0.0.1:1080
   ▼
BoundSocks5Server（内置 SOCKS5：CONNECT + UDP ASSOCIATE）
   │  上游 socket / DatagramSocket 全部
   │  Network.bindSocket(基础流量通道 Network)
   ▼
基础流量通道（eth1.21）──▶ 公网
```

核心思路：`Network.bindSocket()` 让 socket 绕过本机 VPN、从指定通道出网。
hev 的 mapdns 把 TUN 内 DNS 查询改写为域名型 SOCKS5 请求，上游用基础通道
自己的 DNS 解析——解决"勾选的应用全部断网"问题。

## 使用（车机上，无需电脑）

1. U 盘拷 APK → 车机文件管理器安装（允许未知来源）。
2. 打开 FlowFree，自动探测出网通道（10~30 秒）。
3. 勾选要走代理的娱乐 App（已预勾常见应用，支持显示系统应用）。
4. 点「启动代理」→ 同意 VPN 授权。状态徽章变绿、流量计数开始增长、
   界面实时显示代理日志。
5. 到深蓝 App 确认：娱乐流量不涨，基础流量在涨。

## 构建

依赖 Android SDK + NDK r27c + JDK 17（`BUILD-ENV.md` 有本机固定路径示例）。
hev-socks5-tunnel 全源码已随仓库附带（含 yaml / lwip / hev-task-system 子模块内容），
克隆后无需再拉子模块：

```bash
./gradlew.sh :app:assembleDebug     # 或 ./gradlew.bat，Windows 固定路径版
# 产物: app/build/outputs/apk/debug/app-debug.apk
```

Release 页有已构建好的 APK（arm64-v8a + armeabi-v7a）。

## 目录

```
app/src/main/java/com/flowfree/
├── MainActivity.kt              深色卡片 UI：探测/通道选择/勾选应用/启动/流量/实时日志
├── probe/ChannelProber.kt       逐通道绑 socket 连公共端点，判定可借道目标
├── proxy/BoundSocks5Server.kt   SOCKS5 服务端，上游全部 bindSocket 借道
├── vpn/FlowVpnService.kt        前台 VPN 服务：per-app 分流 + hev 驱动 + 统计广播
├── vpn/TunOpener.java           Java 侧建 TUN（Kotlin 2.3 inner-class 构造限制）
├── FileLog.kt                   双写日志（私有目录必成 + Download 尽力）
app/src/main/cpp/
├── Android.mk                   ndk-build：hev 全源码 + JNI（剔除上游 hev-jni.c）
├── native-lib.cpp               JNI: runHevTunnel / stopTunnel / tunnelStatsNative
└── hev/                         hev-socks5-tunnel 全源码（含 third-part）
```

## 已知边界

1. 若基础通道被运营商目的地址白名单锁死（探测全部失败）→ 软件无解，探测会如实告知。
2. 系统禁止 VpnService → establish 失败，日志写明。
3. 系统 / 车控 / TSP 流量绝不经过代理（per-app 白名单保证）。

## 风险提示

借道基础流量大概率违反运营商/主机厂套餐协议，后果（限速/封停）自负。
仅用于个人设备研究学习，请遵守当地法规与套餐条款。
