# FlowFree — 深蓝车机「娱乐流量借道基础流量」

免 root 的 Android App：在深蓝车机上把勾选的娱乐 App（B站 / 抖音 / 红果……）的网络流量
经内置代理从**基础流量通道**送出，不消耗娱乐流量（10G/月）。

> 实测机型：深蓝 S7 车机（Android 11）。蜂窝模组以以太网 VLAN 形态暴露：
> `eth1.21` 是娱乐通道，`eth1.2` / `eth1.23` 是基础流量通道。

> **当前状态（v3.6）：实验性，尚未在车机上验证可用。** 基础通道的防火墙按域名白名单放行。
> 代理会对不在白名单里的连接尝试改写域名，但不少服务器不接受这种方式
> （实测抖音、红果的多个域名以及 B站的视频 CDN 都失败）。详见「已知边界」。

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
基础流量通道（eth1.2 / eth1.23）──▶ 公网
```

核心思路：`Network.bindSocket()` 让 socket 绕过本机 VPN、从指定通道出网。
hev 的 mapdns 把 TUN 内 DNS 查询改写为域名型 SOCKS5 请求，代理再通过基础通道
向公共 DNS（223.5.5.5 等）解析域名。

每条连接的处理方式：

1. 先用真实域名直连。基础通道放行（域名在白名单里）就直接使用。
2. 被拦截时，把 TLS 握手里的域名改成白名单域名 `auto.amap.com` 再试一次。
   部分服务器不校验这个字段，仍会返回真实域名的证书，连接可用；
   校验的服务器会拒绝握手，这条连接失败。

## 使用（车机上，无需电脑）

1. U 盘拷 APK → 车机文件管理器安装（允许未知来源）。
2. 打开 FlowFree，点「选择应用」，勾选要走代理的 App。
3. 点中间的大按钮「启动」→ 同意 VPN 授权。
4. 按钮变成「停止」表示代理已运行，下方数字是本次借用的基础流量。
5. 点右上角「更多」可以切换通道、查看日志、运行白名单测绘，也放有赞助二维码。
6. 到深蓝 App 确认：娱乐流量不涨，基础流量在涨。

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
├── MainActivity.kt              仪表盘 UI：启动开关/流量/应用选择，日志与测绘收在「更多」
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

1. **域名改写只对部分服务器有效。** 在电脑网络上用 `auto.amap.com` 作为握手域名测试：
   `www.bilibili.com`、`api.bilibili.com`、`app.bilibili.com` 握手成功；
   `www.douyin.com`、`reading.snssdk.com`、`v3-web.douyinvod.com`、
   `upos-sz-mirror08c.bilivideo.com`（B站视频 CDN）握手失败。
   因此 B站可能能打开首页但不能播放视频，抖音和红果很可能无法使用。车机网络上的结果未测。
2. 基础通道上公共 DNS 的 UDP 53 / TCP 53 端口是否可用尚未在车机上验证。
   不可用时所有连接都会失败，日志显示「DNS 解析失败」。
3. 系统 / 车控 / TSP 流量不经过代理（只捕获勾选的应用）。

## 赞助

如果这个工具对你有帮助，可以请作者喝杯咖啡：

| 微信 | 支付宝 |
| --- | --- |
| ![微信赞赏码](docs/sponsor-wechat.png) | ![支付宝收款码](docs/sponsor-alipay.jpg) |

## 风险提示

借道基础流量大概率违反运营商/主机厂套餐协议，后果（限速/封停）自负。
仅用于个人设备研究学习，请遵守当地法规与套餐条款。
