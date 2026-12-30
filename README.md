<p align="center">
  <img src="android/app/src/main/res/drawable-nodpi/logo.webp" width="96" alt="BetterKuGou Android">
</p>

# BetterKuGou Android

[![GitHub Release](https://img.shields.io/github/v/release/FLC-Team/BKG-Android?include_prereleases&label=Release)](https://github.com/FLC-Team/BKG-Android/releases)
[![GitHub Stars](https://img.shields.io/github/stars/FLC-Team/BKG-Android)](https://github.com/FLC-Team/BKG-Android/stargazers)
[![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-3DDC84)](#下载安装)
[![License MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

面向 Android 手机和平板的第三方酷狗音乐客户端。可以登录酷狗账号听歌，也可以直接播放设备里的音乐。安装后独立运行，无需连接电脑或另行部署服务。

**[下载 Android 版](https://github.com/FLC-Team/BKG-Android/releases) · [更新日志](docs/releases/) · [BetterKuGou 桌面版](https://github.com/FLC-Team/BetterKuGou) · [反馈问题](https://github.com/FLC-Team/BKG-Android/issues)**

## 软件特点

- **手机和平板布局**　手机单手操作播放栏和底部菜单。平板可展开或固定侧栏，直接打开常用歌单。
- **播放与队列**　支持滑动切歌、插播、拖动排序和定时关闭。按住上一首或下一首可以快退、快进。
- **全屏与悬浮歌词**　支持逐字高亮、翻译与音译、歌词版本切换和时间校准。长句会跟随演唱进度横向滚动。
- **本地音乐与在线歌单**　导入本地歌曲，浏览收藏与最近播放，也可以从离线歌单中找出本机已有的歌曲。
- **主题与动效**　可跟随系统切换明暗主题，从封面取色，自选背景，调整字体、歌词间距和配色。
- **系统播放控制**　支持锁屏、通知栏、蓝牙耳机、桌面小组件和快捷设置磁贴。

## 更新日志

[查看全部版本](https://github.com/FLC-Team/BKG-Android/releases) · [v0.90.1-pre2](docs/releases/v0.90.1-pre2.md) · [v0.90.1-pre1](docs/releases/v0.90.1-pre1.md)

## 快速开始

### 下载安装

在 [Releases](https://github.com/FLC-Team/BKG-Android/releases) 打开目标版本，展开 **Assets**，按下表选一个 APK。需要 Android 8.0 或更高版本和 64 位系统。

| 设备 | APK 文件名结尾 |
| --- | --- |
| 大多数 Android 手机、平板 | `arm64-v8a.apk` |
| x86_64 模拟器或设备 | `x86_64.apk` |
| 不确定设备架构，或希望在两类设备间共用安装包 | `universal.apk` |

通用包包含以上两种架构，不支持 32 位系统。下载后打开 APK，按系统提示安装。每个版本的 `SHA256SUMS.txt` 列出了该版本三个 APK 的校验值。

**从 pre1 升级**　请在发布页手动下载新版 APK，直接覆盖安装即可。遇到签名冲突时请先保留原应用和数据，开发签名包与发布签名包不能互相覆盖。

### 播放第一首歌

- **听本地音乐**　手机打开「我的 → 我的音乐」，平板从侧栏进入「我的音乐」。在「本地」页点「选择文件」导入歌曲，或点「扫描音乐」并授予媒体读取权限。
- **听在线音乐**　从首页搜索歌曲、歌手或歌单。登录时可使用酷狗扫码或短信验证码，也可在二维码页面点「打开酷狗音乐」，按提示在本机确认。可播放的曲目和音质取决于账号权限与服务可用性。
- **离线听歌**　在「我的音乐 → 本地 → 本机匹配」点「开始匹配」。有匹配结果后，打开「离线歌单 → 查看匹配歌曲」即可播放本机已有的音频。保存歌单快照只记录曲目列表，不会下载整张歌单的音频。

### 歌词与播放手势

点击底部播放栏进入全屏。手机上点封面切换到歌词，再点歌词区域返回封面。长按播放键可以设置定时关闭。横滑切歌请在底部播放栏操作。

在「设置 → 播放页歌词」调整歌词样式，或从全屏播放器的设置菜单切换版本、校准时间。逐字高亮需要带有效时间标记的 KRC 歌词。普通 LRC 按整句高亮，翻译和音译取决于歌词源。

切到其他应用时也想看歌词，可以在「设置 → 桌面与歌词」中开启悬浮歌词，并按系统提示授予悬浮窗权限。桌面小组件和快捷磁贴也在这里设置。

### 检查与下载更新

从 **v0.90.1-pre2** 起，打开「我的 → 设置 → 关于 → 检查更新」，或在设置里搜索「检查更新」。

| 渠道 | 可收到的更新 |
| --- | --- |
| 正式版（默认） | 高于当前版本的正式版 |
| 测试版 | 高于当前版本的正式版和预发布版 |

想继续接收 `pre` 版本，请切换到「测试版」。自动检查默认开启，在启动约 10 秒后检查，应用持续运行期间每 24 小时检查一次。自动下载默认关闭。

下载时优先选择与设备架构匹配的 APK。应用会核对 GitHub 发布信息、SHA-256、包名、版本和签名。下载完成后需点「安装更新」并确认，系统才会打开安装界面。如果系统要求允许此来源安装应用，授权后请返回再次确认。

### 自定义与 PC 偏好迁移

- 在「设置 → 外观与主题」调整配色和背景，或导入、导出 `.bk-theme.json` 主题包。
- 在「设置 → 播放偏好」调整音质、预加载、播放淡化、手势和触觉反馈。
- 在桌面版「设置 → 更新与备份」导出设置，将 JSON 文件传到手机，再到「设置 → 备份与诊断 → 导入偏好」预览并选择要迁移的项目。登录状态不会随偏好迁移。

## 源码运行

使用 PowerShell 7.2+、JDK 17、Rust、Android SDK 35、Build Tools 35.0.0 和 NDK 27.2.12479018。将 `ANDROID_HOME` 指向 Android SDK，确保 `adb` 在 PATH 中。Windows 还需 Visual Studio C++ x64 工具、Windows SDK 和 Rust MSVC 工具链。

以下命令在 Windows PowerShell 7 中执行，示例将两个项目放在同级目录。已下载桌面源码时可直接使用现有目录。

```powershell
git clone https://github.com/FLC-Team/BKG-Android.git
git clone https://github.com/FLC-Team/BetterKuGou.git BK
cd BKG-Android
rustup target add aarch64-linux-android x86_64-linux-android
.\build-native.ps1 -DesktopRoot ..\BK
cd android
.\gradlew.bat assembleDebug testDebugUnitTest
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n cn.flc.betterkugou/cn.flc.bk.MainActivity
```

原生脚本只读取桌面项目中的静态协议参数。仅需本地播放时可以省略 `-DesktopRoot ..\BK`。执行 Gradle `clean` 或修改 Rust 接口后，请重新生成原生库和 Kotlin 绑定。建议用独立模拟器运行 Debug 包，避免与已安装的发布版签名冲突。

## 项目架构

| 目录 | 职责 |
| --- | --- |
| [android/app](android/app/app.md) | Kotlin 与 Jetpack Compose 界面，Media3 播放和系统媒体会话，Room 本地存储 |
| [core](core/core.md) | Rust 实现设备端音乐 API，通过 UniFFI 与 Kotlin 交互 |
| [docs](docs/docs.md) | 功能支持表、接口对照、页面验收和版本说明 |

构建、测试和签名流程见[项目速查](BKG-Android.md)。自动构建配置见 [GitHub Actions](.github/workflows/android-prerelease.yml)。

## 常见问题

**为什么安装了预发布版，检查更新时却看不到下一版？**

安装预发布包不会自动切换更新渠道。请在「设置 → 关于」中选择「测试版」。若提示无法确认更新，可到 [GitHub 发布页](https://github.com/FLC-Team/BKG-Android/releases) 手动核对版本。

**为什么有的歌曲只有整句高亮，或没有翻译？**

打开全屏歌词的版本选择，尝试其他歌词来源。只有来源提供逐字时间、译文或音译时，才能显示对应内容。

**切换到后台后播放中断怎么办？**

先在「设置 → 播放偏好 → 后台播放」查看引导，检查系统对应用的后台运行限制。若仍能复现，可在「设置 → 备份与诊断」导出诊断信息。

## 贡献与反馈

欢迎通过 [Issues](https://github.com/FLC-Team/BKG-Android/issues) 反馈问题。请附上设备型号、Android 版本、应用版本、安装包架构和复现步骤，提交前请遮挡账号和私人信息。提交代码请从独立分支发起 Pull Request，并说明测试范围。

## 许可证与致谢

项目采用 [MIT License](LICENSE)。本项目为第三方客户端，请仅访问和使用已获授权的服务与媒体。

感谢 [BetterKuGou 桌面版](https://github.com/FLC-Team/BetterKuGou)、[MakcRe/KuGouMusicApi](https://github.com/MakcRe/KuGouMusicApi) 和 [Ionicons](https://github.com/ionic-team/ionicons) 的开源贡献。随应用分发的声明见[第三方许可目录](android/app/src/main/assets/notices/)。
