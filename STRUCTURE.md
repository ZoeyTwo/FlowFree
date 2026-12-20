# FlowFree 项目结构

```
liuliang/
├── README.md                    ← 先读这个（原理、风险、步骤）
├── settings.gradle.kts
├── build.gradle.kts
├── gradle.properties
├── probe/
│   ├── probe.sh                 ← 纯 adb 探测脚本（不装 App 即可判断可行性）
│   └── adb-cheatsheet.md        ← 车机 ADB 开启方法与验证命令
└── app/
    ├── build.gradle.kts
    └── src/main/
        ├── AndroidManifest.xml
        ├── cpp/
        │   ├── CMakeLists.txt   ← 通过 add_subdirectory 引 hev-socks5-tunnel
        │   ├── native-lib.cpp   ← JNI: runHevTunnel / stopTunnel
        │   └── third_party/     ← git clone hev-socks5-tunnel（构建前）
        ├── java/com/flowfree/
        │   ├── MainActivity.kt          ← 探测/勾选应用/启动 的 UI
        │   ├── probe/ChannelProber.kt   ← 逐通道出公网探测（可行性判定）
        │   ├── proxy/BoundSocks5Server.kt ← SOCKS5(CONNECT+UDP)，上游绑定基础流量 Network
        │   └── vpn/FlowVpnService.kt    ← per-app VPN + TUN → hev-socks5-tunnel
        └── res/values/themes.xml, mipmap-anydpi-v26/ic_launcher.xml
```

## 数据流

```
勾选的娱乐App
   │ (per-app VPN 只捕获勾选应用)
   ▼
TUN (fd) ──▶ hev-socks5-tunnel (native, 把IP流转成SOCKS5)
   │ SOCKS5 → 127.0.0.1:1080
   ▼
BoundSocks5Server
   │ 上游 socket / DatagramSocket 全部
   │ Network.bindSocket(基础流量Network)
   ▼
基础流量通道 (rmnet_dataX) ──▶ 公网   ← 运营商按通道计费 → 走基础流量额度
```

## 三条硬性边界（软件解决不了的）

1. 基础通道若被运营商目的地址白名单锁死 → ChannelProber 探测直接判 ✘，无解。
2. 车机系统若禁用 VpnService → establish() 失败，需要系统签名/root。
3. 系统/车控/TSP 流量绝不经过本代理（per-app 分流保证）。
```
