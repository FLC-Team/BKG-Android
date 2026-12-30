# 应用模块

`src/main/baseline-prof.txt` 补充歌曲行、封面、卡片、设置、队列、全屏封面转场与歌词列表的应用侧热点方法。Release 打包时与 Compose 等依赖的基准配置合并。是否以及何时执行预编译由设备决定。

清单声明普通权限 `VIBRATE`，用于支持点击或刻度振动原语的设备。触觉反馈跟随系统与应用开关，其他设备走系统控件反馈。交互设置位于“播放偏好”。

应用更新声明 `REQUEST_INSTALL_PACKAGES`。用户主动确认后复验 APK，必要时打开本应用的安装来源授权页，返回后仍需再次确认。非导出的 `UpdateApkProvider` 通过 `res/xml/update_paths.xml` 仅映射私有缓存的 `updates/verified/`，交给系统安装界面时只授予目标文件的临时读取权。

系统媒体键由播放会话处理。服务已关闭时，清单中的非导出接收器只响应系统分发的播放手势，恢复规则见[播放器](src/main/java/cn/flc/bk/player/player.md)。

`RecentPlaybackService` 单独声明 `android.media.browse.MediaBrowserService`，仅接受持有 `MEDIA_CONTENT_CONTROL` 且通过平台签名、包名和 UID 核验的 SystemUI 的最近播放请求。应用无需申请该权限。实际播放服务及耳机键接收器仍为非导出组件。

`PlaybackTileService` 通过 `android.permission.BIND_QUICK_SETTINGS_TILE` 限制系统绑定。`bk_tile.xml`、`bk_tile_pause.xml` 分别为播放和暂停图标。仅在 SystemUI 监听时订阅状态，磁贴不展示歌曲或账号信息。 Android 15 及以上点击继续播放时，非导出的 `TilePlaybackActivity` 在独立的临时窗口中显示播放状态，不进入最近任务。

`build.gradle.kts` 组织 Android 应用、Kotlin、Compose、KSP、Room、Media3 与 AndroidX WindowManager 1.3.0。窗口姿态由系统提供，不申请设备传感器权限。应用 ID 为 `cn.flc.betterkugou`，源码命名空间为 `cn.flc.bk`。当前支持 API 26 起的 arm64-v8a 和 x86_64，编译及目标 SDK 为 35。原生生成目录仅作为输入，禁止手工编辑生成代码。

Gradle 使用与原生构建相同的 NDK 27.2.12479018，在打包时剥离原生库的静态符号。分架构构建的通用包仅包含具备 Rust 核心库的两种架构。Release 开启 R8 和资源缩减，`proguard-rules.pro` 保留 JNA、UniFFI 动态库接口、回调和结构体字段。排查混淆堆栈时使用该次构建的 `build/outputs/mapping/release/mapping.txt`。

`src` 包含主程序、JVM 测试与 Android 设备测试。主程序的 [Kotlin 入口](src/main/java/cn/flc/bk/bk.md) 配合 AndroidManifest.xml 声明的应用、启动页、媒体播放前台服务和桌面小组件运行。静态图标与布局在资源目录，许可声明从 assets 读取。共享播放、导航、列表图标的轮廓由 `IconBoundsDeviceTest` 在透明画布上检查，按可见像素核对留白、尺寸与居中。另在大字和 RTL 布局中测量页面图案为 18dp，按钮至少为 48dp。

系统媒体权限仅在扫描时请求。系统文件选择器按文件或目录提供读取权限。通过网络状态权限判断是否满足预加载条件，电量状态由系统监听器提供。封面请求复用 Coil 已引入的 OkHttp 版本，独立处理网络策略、尺寸限制与本地缓存。普通悬浮歌词需用户主动开启。禁用明文网络和系统备份，禁止将登录状态、用户媒体和调试样本打入应用。构建和测试见[工程速查](../android.md)。
