<div align="center">
  <img src="docs/icon.png" alt="QingLu" width="112" height="112">
  <h1>轻录 · QingLu</h1>
  <p><strong>安静地录下值得留下的画面。</strong></p>
  <p>
    <strong>约 276 KiB 安装包 · 零第三方运行 SDK · 无联网权限</strong><br>
    <strong>面向 Android 7.0–17 · 液态玻璃动效 · 微透悬浮计时胶囊</strong>
  </p>
  <p>
    <img alt="Android 7.0–17" src="https://img.shields.io/badge/Android-7.0%E2%80%9317-18864B?logo=android&amp;logoColor=white">
    <img alt="Zero Dependencies" src="https://img.shields.io/badge/Zero%20Dependencies-Android%20API-525B73">
    <img alt="No Internet Permission" src="https://img.shields.io/badge/No%20Internet%20Permission-Offline-5066BF">
    <a href="LICENSE"><img alt="MIT license" src="https://img.shields.io/badge/License-MIT-9172E6"></a>
    <a href="https://github.com/jiusi1-cpu/QingLu/releases/latest"><img alt="Latest Release" src="https://img.shields.io/github/v/release/jiusi1-cpu/QingLu?label=Latest%20Release"></a>
  </p>
  <p>
    <a href="https://github.com/jiusi1-cpu/QingLu/releases/latest/download/QingLu.apk"><strong>下载 APK</strong></a> ·
    <a href="https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22com.silkrec.app%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fjiusi1-cpu%2FQingLu%22%2C%22author%22%3A%22jiusi1-cpu%22%2C%22name%22%3A%22QingLu%22%7D">用 Obtainium 追踪更新</a> ·
    <a href="README.md">English</a>
  </p>
</div>

轻录是面向手机和平板的离线安卓录屏工具。贴边悬浮球随手开录，高光时刻一键打点，录完的视频留在本机。

## 功能

- **液态玻璃界面。** 午夜极光背景，手机竖屏和平板横屏都有紧凑的控制区。
- **1.2 签名 APK 约 276 KiB。** 原生 Android 界面和媒体 API，零第三方运行 SDK。
- **离线可用。** 应用没有联网权限，无广告、统计追踪和账号要求。
- **1080P / 1440P / 原画。** 新配置默认 1080P，主界面支持 60、90、120 FPS 和 15、25、40 Mbps 预设。编码档位不可用时，可尝试硬件 H.264 或降低分辨率、帧率。
- **贴边计时胶囊。** 录制中每秒更新一次。点一下唤出停止键，三秒内再点一次结束录制。
- **高光打点。** 录制结束后生成时间轴文本，便于剪辑定位。文件按保存方式放在视频同目录或下载目录。

[1.2 完整更新说明](docs/releases/v1.2.0.md) · [测速与内存采样](docs/benchmark.md)

## 界面展示

| 手机竖屏 | 平板横屏 | 游戏内悬浮计时胶囊 |
| --- | --- | --- |
| 手机竖屏截图待补 | 平板横屏截图待补 | 游戏内演示待补 |

<!-- 素材入库后可单独替换对应格子。三项齐全时，可用下面这行替换占位行。
| ![轻录手机竖屏主界面](docs/screenshots/home_phone.png) | ![轻录平板横屏主界面](docs/screenshots/home_tablet.png) | ![游戏内悬浮计时胶囊](docs/screenshots/floating_timer.gif) |
-->

## 下载和更新

从最新发布页下载 `QingLu.apk`。同一页面提供 `QingLu.apk.sha256` 校验文件。[下载 APK](https://github.com/jiusi1-cpu/QingLu/releases/latest/download/QingLu.apk) · [全部版本](https://github.com/jiusi1-cpu/QingLu/releases)

手机安装 Obtainium 后，点追踪链接并确认导入即可。也可在 Obtainium 的「添加应用」中粘贴仓库地址 `https://github.com/jiusi1-cpu/QingLu`。[追踪轻录](https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22com.silkrec.app%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fjiusi1-cpu%2FQingLu%22%2C%22author%22%3A%22jiusi1-cpu%22%2C%22name%22%3A%22QingLu%22%7D) · [下载 Obtainium](https://github.com/ImranR98/Obtainium/releases/latest)

将 APK 和校验文件放在同一目录，可用 `sha256sum -c QingLu.apk.sha256` 校验。Windows 可执行 `Get-FileHash .\QingLu.apk -Algorithm SHA256`，再与校验文件中的值比对。

## 机型和权限

- 兼容目标为 **Android 7.0–17（API 24–37）**，发布包使用 API 36 构建。实际分辨率、帧率和码率取决于设备、编码器与录制内容。[全版本兼容核查矩阵](docs/android-compatibility.md)
- 开始录屏时需要通过 Android 系统授权。系统可以结束录制，受保护的窗口可能在画面中显示为空白。[Android 屏幕采集说明](https://developer.android.com/media/grow/media-projection)
- **内录**需要 Android 10 或以上、录音权限，并且声音来源应用允许被采集。Android 7–9 提供麦克风和静音模式。[Android 播放音频采集说明](https://developer.android.com/media/platform/av-capture)
- **悬浮球**按需启用，需要「显示在其他应用上层」权限。录制整个屏幕时可能拍到胶囊。
- **11 种界面语言。** Android 13+ 可在系统设置中单独切换应用语言，Android 7–12 跟随系统语言。[Android 应用语言说明](https://developer.android.com/guide/topics/resources/app-languages)

## 从源码构建

使用 JDK 17、Android SDK Platform 36 和 Build Tools 35.0.0。设置 `ANDROID_HOME`，或用 Android Studio 生成本机 SDK 配置。

```sh
bash ./gradlew :app:assembleDebug :app:lintDebug
```

Windows 运行 `.\gradlew.bat :app:assembleDebug :app:lintDebug`。调试 APK 在 `app/build/outputs/apk/debug/`。

应用商店审核方可用以下命令独立构建未签名的 Release APK。

```sh
bash ./gradlew :app:assembleRelease -PqingluUnsignedRelease=true
```

构建产物在 `app/build/outputs/apk/release/`。[Fastlane 元数据](fastlane/metadata/android)包含商店简介、截图和各版本更新日志。

## 签名和发布

在 GitHub 仓库的 **Settings → Secrets and variables → Actions** 中添加以下 Secrets。

| Secret | 值 |
| --- | --- |
| `LITEREC_RELEASE_KEYSTORE_BASE64` | 发布密钥库文件的单行 Base64 |
| `LITEREC_RELEASE_STORE_PASSWORD` | 密钥库密码 |
| `LITEREC_RELEASE_KEY_ALIAS` | 签名密钥别名 |
| `LITEREC_RELEASE_KEY_PASSWORD` | 签名密钥密码 |

为已经安装 `com.silkrec.app` 的用户提供更新时，使用轻录现有发布签名，后续每次发布递增 `versionCode`。可在仓库 Variables 中配置 `QINGLU_SIGNER_SHA256`，让 CI 对比旧版 APK 的签名指纹。用 `apksigner verify --print-certs QingLu.apk` 可读取指纹。

配置签名 Secrets 并将源码推到 GitHub 后，推送版本标签。

```sh
git tag -a v1.0.0 -m "QingLu 1.0"
git push origin v1.0.0
```

[发布流程](.github/workflows/release.yml)会检查项目、构建并验证签名 APK，然后把安装包及 SHA-256 文件上传到 GitHub Release。

## 协议与致谢

轻录采用 [MIT 协议](LICENSE)。感谢 geethut-stack 和 [LiteRec](https://github.com/geethut-stack/LiteRec) 提供录屏基础，原始署名见 [NOTICE](NOTICE)。请在获得许可的范围内录制和分享内容。
