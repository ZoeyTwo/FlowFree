# 深蓝车机 ADB 操作速查（配合 FlowFree 使用）

## 前置：开启车机 ADB
深蓝 SL03/S7/S05/S07/G318 各年款入口不同，常见路径：
- 设置 → 关于车辆/软件信息 → 连按版本号 7 次开开发者模式 → 打开 ADB 调试
- 或工程菜单：拨打 `/*,*,*` 类工程代码 / 长按某图标（搜"深蓝 工程模式 ADB"）

## 安装与运行
```bash
adb devices
./probe.sh                      # 先探测可行性（不用装App）
./gradlew :app:assembleDebug    # 构建
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## 日志
```bash
adb logcat -s FlowVpnService ChannelProber BoundSocks5
```

## 验证流量走向
启动代理后在车机上刷视频 5 分钟：
```bash
adb shell cat /proc/net/xt_qtaguid/stats 2>/dev/null || adb shell dumpsys netstats detail | grep -A5 iface
```
看娱乐 App 对应 uid 的 rx_bytes 是否落在基础通道 iface 上。

## 卸载
```bash
adb uninstall com.flowfree
```
