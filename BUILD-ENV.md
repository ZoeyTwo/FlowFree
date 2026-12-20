# FlowFree 本机构建环境备忘（Windows）

## 固定路径
| 组件 | 路径 |
|---|---|
| Gradle 9.1.0 | C:\Users\hepburn\.gradle\wrapper\dists\gradle-9.1.0-bin\9agqghryom9wkf8r80qlhnts3\gradle-9.1.0 |
| JDK 17 | C:\Users\hepburn\.gradle\jdks\eclipse_adoptium-17-amd64-windows.2 |
| Android SDK | D:\DevelopmentEnvironment\android-sdk |
| NDK r27c | D:\DevelopmentEnvironment\android-sdk\android-ndk-r27c |
| 离线 m2 | C:\Users\hepburn\.gradle\offline-m2（由 modules-2 缓存镜像而来） |

## 构建
```bash
./gradlew.sh assembleDebug        # APK 输出 app/build/outputs/apk/debug/
./gradlew.sh help                 # 仅验证配置
```

## 依赖情况
- Maven Central (repo.maven.apache.org) 直连可达 —— Kotlin/AGP 工具链靠它补缺。
- Google Maven 被墙；androidx.core 1.18.0 等来自本地缓存镜像 offline-m2。
- GitHub 直连不可达；源码经 gh-proxy.com / api.github.com(Git Blobs) 获取，
  已落盘到 app/src/main/cpp/hev/（含 third-part: yaml/lwip/hev-task-system + src/core）。
- AGP 9.0 内置 Kotlin（无需 org.jetbrains.kotlin.android 插件）。

## 网络（这台机器）
- 可达: repo.maven.apache.org, maven.aliyun.com, api.github.com, gh-proxy.com, mirrors.cloud.tencent.com
- 不可达: github.com(443), dl.google.com, raw.githubusercontent.com, objects.githubusercontent.com
