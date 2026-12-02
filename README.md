# MicGuard · 麦克风守卫

一个极简 Android 应用：按下大按钮即可**独占麦克风**，阻断后台应用偷偷录音；再按一次释放。

## 原理

Android 10 起系统允许多应用并发录音，单靠 `AudioRecord` 或音频焦点抢不到独占。本项目采用系统级硬件静音：

```kotlin
audioManager.isMicrophoneMute = true
```

它作用在麦克风输入层，任何应用（微信语音、通话录音、语音助手）再采集只能读到静音流。

三重保障：

1. **硬件静音** —— 阻断的根本手段
2. **静音看门狗** —— 每 800ms 复核，被其它应用或系统改回就立即重置，防止抢占被绕过
3. **音频焦点 + `MODE_IN_COMMUNICATION` + 常驻 `AudioRecord`** —— 辅助压制

前台服务（`foregroundServiceType=microphone`）+ `PARTIAL_WAKE_LOCK`，切后台、灭屏均保持生效。

## 功能

- 中央大按钮：一次开始（呼吸光环），再次释放
- 「允许电话抢占」开关，默认开启
  - 开启：来电自动解除静音让出，挂断后恢复静音
  - 关闭：通话期间仍保持静音，对方听不到你（严格模式）
- 退出时还原进入前的静音 / 音频模式 / 外放状态
- 通知栏常驻状态与一键释放

## 安装

从 [Releases](https://github.com/menghugroup/micguard/releases/latest) 下载 `MicGuard-v1.1.apk` 安装。需 Android 8.0+（minSdk 26）。

建议在系统设置里授予「后台运行 / 自启动」权限，否则部分 ROM 会杀进程。

校验（可选）：

```
SHA-256 (APK)   847b2f6fc6944d052c966d6f3420ed08d38d615097da2902416e853e03f78c24
证书 SHA-256    63e21ee7e37179766d228510a8d5c93dee3e3802aa269802047827d899ba39da
```

## 构建

```bash
gradle :app:assembleRelease
```

需要 JDK 17 与 Android SDK 35，`local.properties` 指向 SDK。

签名配置见 `app/build.gradle.kts`，仓库内附调试用 keystore（口令均为 `micguard`），正式发布建议替换。

## 说明

不同厂商 ROM 对 `setMicrophoneMute` 的实现差异较大，部分机型可能由自家音频策略接管。若某设备仍能录音，欢迎提 issue 并附机型与系统版本。
