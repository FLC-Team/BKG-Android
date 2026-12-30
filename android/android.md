# Android 工程

`OfflineSongsTest`、`OfflineSongsRoomTest` 与 `OfflineSongPolicyTest` 核对身份、来源合并、分页、快照更新、索引撤销和迟到点击。`OfflineSongsDialogDeviceTest` 检查真实弹窗的返回、换页、重新读取和后台取消。`LocalOnlyPlaybackTest` 在本机音源未命中时检查不会调用在线解析，覆盖快照恢复及预加载复用边界。

`OfflineBrowserPlaybackDeviceTest` 需要下述双静音访客模拟器、空本机匹配索引、飞行模式和无活动网络。用例在两份独有的临时快照中放入 10 条合成记录，从“音乐 → 离线歌单 → 查看匹配歌曲”核对 8 首录音及来源，点播首曲并检查本机解码。退出后核对快照、文件、暂停点及空索引。需要查看界面时可添加 `-e inspectOfflineSeconds 10`，选曲前最多停留 15 秒。

```powershell
adb shell am instrument -w -e indexFixture silent-pair -e class cn.flc.bk.OfflineBrowserPlaybackDeviceTest -e playbackFixture silent-pair cn.flc.betterkugou.test/androidx.test.runner.AndroidJUnitRunner
```

`SongQueueMenuDeviceTest` 用底部面板与合成队列检查取消插播、重复录音、过期操作、双击、退场期间的迟到点击和 Esc 关闭。`QualityPanelDeviceTest` 检查窄栏大字音质菜单与详情共用查询。`PlaybackNoticeDeviceTest` 用合成播放状态检查胶囊、队列和几种全屏尺寸的加载文字、选中行、署名、时间与读屏语义。

`LibraryQueuePlaybackDeviceTest` 需要下述双静音访客模拟器、飞行模式、无活动网络。服务会编辑测试队列，检查空队列首项立即播放、准备期间暂停、空闲退出、绑定未解除时复用服务、同曲撤回后重加、移除当前曲、候选阶段与旧进度，结束时还原两首曲目的顺序、选择和暂停点。

```powershell
adb shell am instrument -w -e queueEditFixture silent-pair -e class cn.flc.bk.player.LibraryQueuePlaybackDeviceTest -e playbackFixture silent-pair cn.flc.betterkugou.test/androidx.test.runner.AndroidJUnitRunner
```

`FloatingOptionsDeviceTest` 在独立偏好文件及实际弹窗中检查逐字和换句预览、常用色、节能与模糊联动、无效草稿、重建、失败回滚和导入冲突。`FloatingLineMotionDeviceTest` 覆盖下一句提升、透明绘制、长短句换宽和打断换句。`FloatingLyricTextDeviceTest` 以 Android 实际排版验证 KRC 原始词段、强制逐字时普通和增强 LRC 的整句颜色、跨行、双向文字、译注独立色与长句翻页。`DesktopPreferencesDeviceTest` 在隔离偏好中核对悬浮样式与旧版备份兼容性。

`FloatingClockDeviceTest` 使用下述双静音模拟器，在飞行模式、无活动网络且关闭省电模式时运行。测试在 Activity 中挂载真实浮窗文字控件，播放校验过的静音文件，并以合成时间轴检查帧采样、暂停、寻址和恢复可见。无需系统悬浮授权。

```powershell
adb shell am instrument -w -e floatingFixture silent-pair -e class cn.flc.bk.lyrics.FloatingClockDeviceTest -e playbackFixture silent-pair cn.flc.betterkugou.test/androidx.test.runner.AndroidJUnitRunner
```

`PlayerMenuDeviceTest` 在合成胶囊上检查窄屏、宽屏、同名待播、胶囊和全屏的歌曲资料、分享与添加权限、键鼠及无障碍菜单。`SavedLyricsRoomTest` 用隔离数据库覆盖分页、账号边界和补建索引。

以下两项各自在飞行模式的 x86_64 访客模拟器上运行，要求两首指定的本机静音文件、暂停的列表循环队列且无插播。播放模式用例会短暂播放静音并恢复原位置。歌词目录用例仅创建和清理本次唯一的合成条目。

```powershell
adb shell am instrument -w -e class cn.flc.bk.player.PlaybackModeDeviceTest -e playbackFixture silent-pair cn.flc.betterkugou.test/androidx.test.runner.AndroidJUnitRunner
adb shell am instrument -w -e class cn.flc.bk.LyricDirectoryDeviceTest -e lyricFixture silent-pair -e playbackFixture silent-pair cn.flc.betterkugou.test/androidx.test.runner.AndroidJUnitRunner
```

`StartupNavigationTest` 覆盖延迟登录、手动离开、登录失效和窗口恢复。`StartupPreferenceTest` 与 `BackupTest` 检查旧备份、冲突检测、序列化写入和回滚。`LyricReturnDeviceTest` 使用合成歌词和实际窗口验证取消返回、队列优先、Esc、F 及双栏输入焦点。

`StartupNavigationDeviceTest` 仅在下述双静音文件手机模拟器处于飞行模式、无活动网络、访客暂停且可旋转时运行。测试修改并还原启动偏好，检查新窗口、旋转、重建和返回前台后页面、暂停位置和同一窗口在重建前后的主题快照。`PlaybackOptionsDeviceTest` 使用独立的偏好文件验证损坏键和回滚。

```powershell
adb shell am instrument -w -e startupFixture silent-pair -e class cn.flc.bk.StartupNavigationDeviceTest -e playbackFixture silent-pair cn.flc.betterkugou.test/androidx.test.runner.AndroidJUnitRunner
```

`IdleLyricsDeviceTest` 以合成播放状态和虚拟时钟核对输入重置、前后台、焦点与展开确认。`BrowserInputDeviceTest` 验证硬件输入框离场和多栏选择计数。`ArtworkSettingsDeviceTest` 以独立写入回调检查快速编辑、取消、窗口重建和失败重试。`ArtworkStoragePolicyTest` 在 JVM 临时目录验证授权范围、限额回收和故障恢复。

真实计时用例 `IdleLyricsPlaybackDeviceTest` 仅在专用的 x86_64 手机模拟器中运行。前提是访客的双静音文件、已暂停的循环队列、飞行模式，以及在“我的 → 设置 → 播放页歌词”中启用闲置自动展开（未配置时开启）。运行前同时传入 `-e playbackFixture silent-pair` 和 `-e idleClock true`，保持窗口可见且无输入。测试核对首次展开的歌词页，并恢复原队列位置与暂停状态。

`PlayerPictureDeviceTest` 在隔离偏好中检查共享授权和回滚。`ControlPictureDeviceTest` 用合成图片验证预览、重建、取消和失败重试。`PlayerArtistNavigationDeviceTest`、`QueueArtistLinksDeviceTest` 和 `PlayerSongLabelDeviceTest` 覆盖歌手导航、队列原行、播放轮次、键盘和触摸。

`ArtistPickerDeviceTest` 在访客模拟器中用合成歌单和查找回调检查歌手面板、资料展开、失败重试、同名选择、完整署名和关闭后的迟到结果。加 `-e inspectArtistSeconds 6` 可分别停留在浅色署名列表与深色同名候选页。

`SongFilterCadenceDeviceTest` 在空闲的 x86_64 访客模拟器中对 1,001 和 10,001 行合成曲目各预热一轮、测量三轮。`BKFilter` 记录从设置筛选文字到匹配条数对应的 Compose 绘制结束的微秒数，另行断言提示和原行序号。未设置延迟门槛。`QueueLibraryDeviceTest` 检查队列行收藏、键盘及失效回调。`LyricCaptionsDeviceTest` 用隔离偏好验证翻译和音译预览、回滚与重试。`LibraryMigrationDeviceTest` 以合成第 1 版数据库验证两处升级故障后的回滚、原数据、重试到第 6 版并再次打开。`LibraryReadDeviceTest` 在隔离 Room 中模拟读取异常，核对保留已显示行、点击重试和恢复订阅。`SongFilterDeviceTest` 用短歌单和键盘验证放大镜的展开聚焦、清除与收起、筛选计数和抽屉退出顺序。`LyricPanDeviceTest` 用合成标识的像素变化验证单行正文、译注、视口横移、尺寸变化和回拖。

`PlayerMotionDeviceTest` 核对首曲确认前后胶囊的触摸和读屏操作。`LyricEntranceDeviceTest` 用延迟出现的内容测量换曲方向和减少动态。`PlayerLyricPageDeviceTest` 覆盖点击歌词或空白返回、双击跳转、滚动、换曲与播放设置菜单。`LyricWordClockDeviceTest` 检查关闭逐字时跨短句、跨首句与空行的实测时钟。`LyricMotionDeviceTest` 检查自动与固定字号、当前句与相邻行的实际字重、换句位移、拖动预览与取消、减少动态与跳转。`LyricPositionDeviceTest` 在双栏与单栏、短窗和 RTL 下验证歌词换边及恢复。`LyricStyleDeviceTest` 还检查更换开口、对齐与换句节奏，切换窗口后保留草稿、保存过程中重建与失败回滚。`LyricScriptTest` 在系统 ICU 上检查分词、跨时间标签的星号替换、翻译和音译、长串及 UTF-16 边界。`LyricTimingDeviceTest` 与 `LyricVersionPreviewDeviceTest` 检查播放时预览、当前版本偏移和原文保留。`LyricDirectoryDeviceTest` 分别核对本机文字偏好下的预览和磁盘上的原文。

`LyricWordClockDeviceTest`、`LyricIntervalDeviceTest` 固定播放器公开进度，推进或倒退逐帧读数，核对快速换句、间奏居中和倒计时。`LyricPanDeviceTest` 还检查关闭填色后长句是否跟随快词并在停顿时保持位置。`ListeningRankDeviceTest` 使用合成曲目验证手机和平板宽度下两档排行切换。

`TabletRailDeviceTest` 验证图标栏、悬停、固定、长歌单滚动、上下固定区、选中互斥和访客权限。`SettingsSearchDeviceTest` 覆盖侧栏直达设置、账号、返回我的、重选和重建。`SongFavoriteDeviceTest` 核对宽屏心形按钮、重复条目以及窄屏和多选降级。`ThemeColorChangesDeviceTest` 检查大字号下透明色值、滚动和界面重建。`TrackMotionDeviceTest` 在不同尺寸下采样切歌位移并复核重复录音。

`SongScrollCadenceDeviceTest` 在飞行模式的访客模拟器上，分别以 1001 条合成歌曲和卡片测试快滑。每次帧回调滚动 60 dp，预热 80 次后分三段各采样 180 次。`BKScroll` 输出 UI 帧回调的平均间隔、P95 和超过 12 ms 的次数。比较时固定模拟器显示模式、分辨率与负载，单独启动各用例，区分初段和持续滑动。回调频率不能直接代表实际上屏帧率。`ScrollFrameRateDeviceTest` 在 Android 15 及以上核对高刷请求及恢复。

`SongMotionDeviceTest` 在开启动画时用 1001 条合成记录检查排序、筛选、滚动中止与喜欢反馈。`FullLyricsDeviceTest` 用计数器检查五轮封面与歌词切换、文件复核和离开前台后的读取，并核对纯音乐、普通无匹配和超时提示的重试按钮。

`CoverLyricsCadenceDeviceTest` 在系统动画为 1 倍时，使用合成封面和已加载的 120 行歌词，轮流打开歌曲中段的歌词、返回封面和切换曲目。用 `adb logcat -s BKInkFrames:I` 查看窗口首帧耗时估计、帧间隔和绘制耗时，首次与后续分别比较。加 `-e lyricBlur off` 可对照关闭非当前行模糊时的开销。遗漏的统计回调数与窗口耗时都不能直接换算成屏幕实际帧率。

`PageElementsDeviceTest` 从合成窗口取帧，检查共享标题跨越列表裁剪区、日推封套往返、“我喜欢”方向、旧列表与新页同帧可见及单栏封面水墨消隐。`CoverTapDeviceTest` 检查全屏封面按住不染色、松手打开歌词。`InkCoverDeviceTest` 用纯色封面检查新旧像素共存、快速切换、缩略图与后台清理。`ScrollRevealDeviceTest` 使用两倍密度核对 30 px 位移与透明度、反向打断和横向快滚。`ButtonRippleDeviceTest` 发送真实触摸事件，检查白色涟漪起点、扩散、图标裁剪、命中区尺寸和静态反馈。`PanelDeviceTest` 另检查明暗主题下的队列与抽屉菜单背景，`QueueGestureDeviceTest` 检查右滑取消点播。中间帧验证需要启用系统动画。

`DesktopPreferencesDeviceTest` 在系统 JSON 读取器上核对 PC 偏好、移动备份和损坏文件，`DesktopPreferencesTest` 覆盖平台能力、分组确认与跨窗口写入。`SongSelectionKeysDeviceTest` 在窄栏按住空格开始多选，检查失焦、重复按键和 Esc 以及已选数量的辅助标签。`PlaybackQueueDeviceTest` 还在暂停状态连续按三次前后曲，依赖双静音队列。

`PlaybackScrubDeviceTest` 在双静音队列上操作全屏进度条，检查跨曲尾松手、取消、暂停与显式跳转。`ScrubLyricsDeviceTest` 用合成时间轴检查单句预览的生命周期。`RemoteHistoryDeviceTest` 用合成游标和重复条目检查多选。`SheetSongLinksDeviceTest` 在独立模型中禁用真实请求，检查歌单到歌手、专辑、同名搜索及返回后的筛选和滚动位置。

`ThemeLibraryDeviceTest` 核对同色主题按 ID 和名称筛选、独立切换和移除。`LyricVersionPreviewDeviceTest` 使用本地合成文本和大字号短窗测试预览。`WidgetViewsTest` 在 Android 上测量三种尺寸和操作区，旧系统路径按实例模拟横竖布局。`PlaybackQueueDeviceTest` 还检查暂停淡出时重新选择原曲和移除待播项，需下述双静音样本。

`SearchResultsDeviceTest` 验证搜索网格换列、跨页返回、字号放大、匹配提示与刷新入口。`SearchPagingDeviceTest` 只在启用联网的 x86_64 访客模拟器上读取四类公开搜索的前两页，不请求歌词或音频。`CatalogSongSelectionDeviceTest` 覆盖短屏多选及追加、切区和刷新。`SnapshotRecoveryDeviceTest` 在内存 Room 事务中注入空间不足异常并操作重试按钮。`PlaybackQueueDeviceTest` 的迟到音质写入用例需要独立的双静音文件环境。

`LocalIndexRoomTest` 覆盖旧库升级、按身份替换、链接失效及千首离线列表的匹配交集。`SnapshotRoomTest` 检查重复条目与版本回滚。`LocalFileCheckTest` 和 `LocalFileCheckDeviceTest` 使用合成文件状态验证检查、停止和重选。`SongJumpDeviceTest` 检查固定标题的单击和双击、定位与回顶的滚动过程、悬浮按钮显隐、列表宽度和底部边距。另用 1,001 首合成歌曲验证多选焦点、关闭动画时定位、窄窗末行菜单避让和宽屏 RTL 触控。`LocalMatchListDeviceTest` 在合成列表检查匹配徽章、重复条目、筛选、原序号和全选。`LocalFingerprintDeviceTest` 另测拒绝读取、文件区间、变更和非文件来源，专用静音样本用例需要下述播放参数。

- `CatalogPagesTest` 在联网模式核对公开榜单资料与曲目，若有历史期次也读取对应期次的第一页。`ArtistSinglesDeviceTest` 用合成列表检查最新单曲在当前可见页接近末尾时自动续页、失败重试、切页保留和宽窄栏快捷操作。`ArtistSinglesApiDeviceTest` 需 `-e online true`，用访客接口对比同一歌手热门与最新单曲的有序标识及分页，不访问音频。`LyricWordClockDeviceTest` 用合成样本检查 KRC 原始词段、跨行长音、暂停回拖、离场冻结和普通及增强 LRC 的整句颜色。用 `-DesktopRoot` 配置原生库后，在设备测试命令中传 `-e desktopKrc true`，额外核对与 PC 共用的 KRC1 合成样本、文件摘要、逐段时标及截断文件拒绝。`FloatingBarDeviceTest` 核对浮窗控制与文字布局，测试本身不要求系统悬浮权限。
- `SettingsRowsDeviceTest` 在窄屏大字下检查设置整行开关、禁用状态、操作入口、选项回填与状态换行。
- `AppUpdatesTest` 用可控时钟核对自动任务、手动检查、取消与偏好回滚。`UpdateReleasesTest`、`UpdateApkTest` 离线核对版本和架构选择、官方校验、加速源回退及传输中断。`UpdateSettingsDeviceTest` 在断网模拟器上验证搜索、更新设置、重建和手动安装确认，用模拟回调代替安装器。`UpdateApkDeviceTest` 核对当前 APK 的包信息、签名和文件授权范围。可在隔离测试应用的缓存目录放置已签名的发布包 `signed-update-fixture.apk` 并传入 `-e signedUpdateApk true`，额外核验归档清单和发布证书。
- `SettingsSearchDeviceTest` 与 `LyricStyleDeviceTest` 使用合成分区及临时偏好验证设置分组、蓝牙耳机与突然暂停联合搜索、重复定位、返回原分组及主菜单位置和无播放时的歌词样式编辑。`LyricWheelDeviceTest` 校验长句离开视口后轮盘恢复与换边镜像。`WidgetViewsTest` 在两种布局检查中断按钮与副标题。
- `MainNavigationDeviceTest` 用双入口手机底栏、240dp 窄窗、收窄与固定两种平板侧栏和 1.8 倍字体验证导航焦点、窗口失焦取消、读屏点击语义、从右向左布局及旧页退出。`ControlGestureDeviceTest` 在底栏发送触摸事件，核对上滑、进度横拖、取消和隐藏唤醒。`ThemeBackgroundDeviceTest` 用合成图片检查取色、实际显示像素和重置提示。`SearchInputDeviceTest` 从空结果界面点击刷新，只查询所选分类。
- `HomeFeatureDeviceTest` 与 `HomeSectionsDeviceTest` 在独立界面检查首页的主卡排版、触控及键盘、精选展开、歌手与播放入口和换批失败。后者还用内存 Room 库检查预览条数、去重和账号隔离。`LibraryPanelDeviceTest` 以两个 1,200 首合成列表核对跨页筛选、选择清理及滚动恢复，`TabsDeviceTest` 检查窄屏焦点、按键取消和选中项可见性。四项均不需要登录、媒体地址或真实收藏。
- `DetailPaneDeviceTest` 切换单页、右侧详情、双栏与模拟折叠，检查返回顺序、拖动、搜索草稿和列表位置。`SongPanelDeviceTest` 用合成评论与关联录音检查标签切换、回复、筛选、刷新失败重试和窄屏大字，并验证弹窗随着宿主可用空间缩放。
- `CatalogColumnsDeviceTest` 在 RTL 与大字布局测量搜索和其他版本的署名、时长和操作列，检查缩窄、多选和失效操作。`SongPanelDeviceTest` 核对两栏分别滚动、缩窄后恢复和切换楼层。`LyricCopyDeviceTest` 使用合成文本与内存写入器，检查长按、右键和读屏菜单。
- `PanelDeviceTest` 检查 AndroidX 预测返回进度、取消与确认、手机与侧栏拖动和换边时的歌词会话。主 Activity 允许系统分发预测返回。在不提供进度的设备上，返回键直接关闭当前层。
- `QueuePaneDeviceTest` 在合成的 1,024 行队列中核对重复条目、键盘导航、搜索与定位，以及同一帧重复 Ctrl+F 后输入框与焦点恢复。`QueueTitleSearchDeviceTest` 检查普通行、插播与筛选结果的查找与分享入口，覆盖旧回调和云盘条目，还会在待移除的行持有键盘焦点时用无障碍操作写入筛选词。只记录回调，不请求播放或向外分享。
- `LyricIntervalDeviceTest` 验证间奏进度语义、键盘焦点超时和定位。`LyricTimingDeviceTest` 在 Android 10 及以上通过测试窗口、合成时间文本与临时偏好验证从封面和歌词页经播放设置打开编辑器，以及校准步进、滑杆、取消、重置和保存。

`SongTableDeviceTest` 在应用的列表组件中载入 1,001 条合成记录，检查原序号、双击紧凑标题回顶、版本后缀、合唱歌手筛选与全选。`LyricIntervalDeviceTest` 用测试时间轴核对轮盘、间奏与预览取消。`ThemeGeometryDeviceTest` 在 280dp 窄窗核对页面标题、分组、歌名与版本后缀的实际字重，并检查大字号布局、按钮和主题预览。三项均不需要账号或媒体文件。

- [app](app/app.md) 包含唯一应用模块，业务代码、系统声明、界面资源和两类测试都在其中。
- `gradle/wrapper` 与 `gradlew`、`gradlew.bat` 固定 Gradle 8.9。`settings.gradle.kts` 配置插件与依赖仓库，`build.gradle.kts` 固定插件版本，`gradle.properties` 配置 Kotlin、AndroidX 和并发。
- 先从[根目录](../BKG-Android.md)生成原生库与绑定，再从这里运行 `.\gradlew.bat assembleDebug testDebugUnitTest lintDebug assembleRelease assembleDebugAndroidTest`。应用发布签名独立管理。
- `-PbkSplitApks=true` 在同一次构建中生成 ARM64、x86_64 和双架构三个完整 APK。仅在需要本机开发签名的 Release 构建时传入 `-PbkDevRelease=true`。默认签名与打包方式、完整命令见[根目录](../BKG-Android.md)。常规设备测试使用同次构建的 Debug 应用和测试 APK，精简包需另行验证。

在隔离设备安装 Debug 和测试 APK 后，以下命令可执行访客元数据和授权验证。去掉 `-e online true` 可跳过联网用例。`CatalogPagesTest` 从歌手的公开专辑列表选择一张，读取曲目并核对专辑标识。访客测试核对公开曲库、按录音标识及曲库编号查询的音质明细。`DiscoveryAlbumsDeviceTest` 从访客绑定逐区读取新碟首批元数据。`CatalogueMetadataDeviceTest` 还会抽取公开榜单中的歌曲，检查匿名曲风、移除原图后的封面匹配和缩略图解码。在线播放只验证授权分类和地址格式，不获取音频数据。`RegistrationDeviceTest` 使用隔离的协议客户端、合成回执及临时密钥，不注册设备或登录真实账号。`PlayerMotionDeviceTest`、`LyricGestureDeviceTest`、`FloatingLyricTextDeviceTest` 与 `FloatingBarDeviceTest` 在测试界面验证手势与文字渲染，不申请系统悬浮权限。

```powershell
adb install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -e online true cn.flc.betterkugou.test/androidx.test.runner.AndroidJUnitRunner
```

`TimelineJoinDeviceTest` 在静音的 Media3 播放器中比较两段内存生成的 PCM 及 AudioTrack 事件。受控的下一段解码异常检查原曲进度与暂时失焦，不使用实际歌曲。`IconBoundsDeviceTest` 检查原始轮廓、资源及 Compose 矢量图标在大字、RTL 下的实际尺寸与触控区域。`LyricThemeDeviceTest` 用合成主题检查歌词、全屏控制区与已喜欢和未喜欢状态的实际像素，并验证恢复默认值。`SongSelectionDeviceTest` 在独立的窄、宽窗口布局中用触摸事件检查筛选结果全选、播放回调和取消选择，不触发账号写入。

`KugouLoginDeviceTest` 在安全弹窗中使用合成码，拦截发出的 Intent，核对酷狗音乐标准版包名和确认页，并模拟未安装，检查重建后仍可扫码且不会自动跳转。`LoginScanTest` 覆盖同码返回、过期、后台、连点和迟到操作。

`MobileLoginDeviceTest` 使用无效输入验证本机错误，使用隔离临时文件检查登录替换，Android 10 起检查短信窗口重建后的安全标志。测试不发送短信，不读取账号文件。

`LocalAudioVersionDeviceTest` 使用临时文件和管道核对文件版本、区间与替换。`SnapshotRoomTest` 在内存库检查最近访问、同名账号隔离、内容等量替换和分批筛选。

`TailDecoderDeviceTest` 使用合成 AAC 检查解码边界。`TrailingSilenceDeviceTest` 需 Android 15 或以上、断网访客和 `-e playbackFixture silent-pair`。测试在 MediaStore 中创建仅本应用可用的临时 WAV，检查跳过开关、全静音、拖动暂停、后台交接、单曲循环和无缝衔接，最后恢复原队列并清理样本。

`PlaybackHandoverDeviceTest` 的离线用例用静音样本与测试网络回调检查网络切换、首次断流先于旧网络丢失、网络恢复后焦点延迟归还及等待期间取消。普通取址不可用与收到响应头前快速断开分别核对是否要求新连接。再次断开不得跳过插播或重复取址。在曲终交接期间用系统控制器分别执行播放和定位至零。核对播放命令保留下一首，明确定位保留原曲与后续插播。`PlaybackInterruptionDeviceTest` 还检查后台永久失焦后的显式播放键、恢复接收器直接收到按键时的原会话复用。用系统服务状态区分等待临时焦点归还和手动暂停，前者保留媒体前台服务，后者撤销前台保护。另用同进程的第二个焦点客户端持续持有 GAIN，向后台会话发送耳机键，要求前者收到 LOSS 且原曲继续播放。测试内调用接收器和由 Android 系统选定按键接收方是两种不同的验证。 暂停时通过系统控制器验证快进、快退各 10 秒，核对曲首边界和队列不变。

`ManualGrantDeviceTest` 使用同一离线双静音样本，注入验证过的网络和模拟取址响应。手动点歌或切到插播时模拟连接提前断开，核对原曲继续、一次新连接、重选取消和再失败后不消费插播。等待网络期间暂停，再恢复网络不得自动播放。Android 15 及以上另从暂停的后台会话执行系统下一首，分别核对取址期间的前台服务与短时唤醒请求、确认后的焦点持有与系统播放状态。 等待插播曲时重复播放或先暂停再播放均不能启动旧曲。可在隔离模拟器通过 `mediaButtonFixture=system-sleep` 验证熄屏系统播放键。

`RepeatedHandoverDeviceTest` 使用相同的离线双静音样本。在后台对同一首歌触发两次模拟连接超时，两次之间让同一解码器正常播放至少 22 秒。检查新网络验证前不再取址，验证后继续原进度和插播顺序。第二次恢复后立刻再超时，必须保留手动重试且不再取址。 另测恢复授权发送后连接重置。仅新网络验证后允许在原时限内重发一次。两项重置用例可追加 `-e mediaButtonFixture system-sleep`，由系统耳机键验证熄屏取消。

`StalledHandoverDeviceTest` 使用相同的隔离访客和两份静音样本，借助暂停读取让 Media3 的原曲缓冲耗尽。默认在飞行模式下模拟切换网络，核对仅一次恢复、旧流先恢复、缓冲阶段暂停、等待授权时耳机暂停及主动继续。同一网络上检查连续 15 秒无新缓冲后恢复一次。换网取址失败时检查旧流等待到期、原会话仍能接收耳机播放键且不消耗插播。仅在可丢弃的模拟器上给 `bufferingStreamMovesToTheNewRouteOnce` 单独传 `-e networkFixture mobile-to-wifi` 时，要求移动数据已验证且 Wi-Fi 已关闭。该模式临时启用模拟器 Wi-Fi，直接使用系统回调，结束时关闭 Wi-Fi。两种模式均以合成授权和本机静音样本播放。 两项 `joinedLocalNext` 用例在曲终前排入下一首并消耗原曲剩余缓冲，覆盖原连接先恢复与替换连接成功。可追加 `-e mediaButtonFixture system-sleep`，验证熄屏衔接。

`headsetPlayRetriesOnlyTheFailedRecordingAfterStallDeadline`、`headsetRetriesOrdinaryStreamErrorOnTheOriginalSession` 与 `headsetRetriesAfterQueueEditsOnTheTimedOutSession` 默认向 BK 自己的会话发送耳机键。仅在同一可丢弃的飞行模式模拟器中单独传 `-e mediaButtonFixture system-sleep` 可测试系统分发。要求亮屏启动、仅有 BK 一个会话。测试在缓冲前熄屏，确认读流失败或缓冲超时后系统媒体键接收方仍为 BK，再发送未指定接收方的按键，恢复播放后唤醒模拟器。 后两项分别让真实媒体读取在 6 秒处失败、在缓冲超时后取消再恢复一次插播。超过空闲清理时间后，检查原会话、播放轮次、进度和取址次数，退出后确认会话已关闭。

`ControlPictureDeviceTest` 验证流沙和播放控件跨标签页的预览与取消。`PlayerBackgroundDeviceTest` 用合成图片检查主背景叠加流沙和缺图时的清理。`PlaybackNoticeDeviceTest` 使用合成状态验证当前曲缓冲时的胶囊、普通及窄版全屏、超矮双栏和队列提示，核对恢复与暂停后撤销提示、弹层遮挡时不重复播报，以及超时后的重试入口。

`ResumeRouteDeviceTest` 使用 `-e playbackFixture silent-pair`、访客、完整恢复和无活动网络的飞行模式。暂停一个由测试取址器返回静音 WAV 的曲库条目，模拟移除最近任务，确认服务释放。直接投递系统播放键给恢复接收器。先保持离线，再模拟未验证、验证通过但拥堵的默认网络，核对取址计数、原位置、播放轮次和插播。模拟恢复首取遇到响应前连接重置时，先让故障早于网络丢失回调，再验证替代网络。检查只用一次新连接、暂停撤销、重复失败保留原曲，收到网关响应不追加请求。新连接成功并实际播放后，向解码器注入传输超时，模拟第三条网络验证。核对原进度接续一次，再次超时进入手动重试。使用系统 `MediaController` 在等待中暂停再播放，复核未验证时无取址，验证后能接续和处理一次连接重置。单独发准备命令不应请求在线曲目。 接收器再次收到显式播放不得重启等待。耳机组合键可取消同曲等待，网络恢复后不发声。 网络验证完成后挂起取址，分别送入耳机组合键和播放暂停键，验证取消、迟到结果和明确重试。 队列恢复期间另测重复播放和主动取消，分别经恢复接收器与已连接媒体会话送入耳机组合键或播放暂停键，核对等待结束后仍保留原进度。 两个按键在服务连接前连续到达时，核对接收器实际提交两次前台启动请求。双播放保留同一会话，后一个组合键或播放暂停键撤销恢复。

`PlayerVolumeDeviceTest` 沿用离线访客双静音样本和 `-e playbackFixture silent-pair`。读取 Media3 实际音量、系统媒体音量和静音状态，检查音量曲线、切歌、暂停和恢复。系统音量始终只读。`VolumeControlDeviceTest` 使用内存状态验证窄屏大字下的静音、输入和滑杆。

`LastPlayedDeviceTest` 使用相同的离线访客与双静音样本。在同一主线程回调内切歌后立即暂停，再模拟移除任务并向接收器投递播放键。检查已听原曲和未播放新曲的独立进度、移除原行、在线曲目等待时取消，以及网络验证后一次新连接重试。另在屏幕关闭时回收进程，使用系统分发的耳机键验证磁盘恢复。 活动会话用通知令牌取得系统控制器。检查硬件播放键、耳机组合键、接收器播放键都能恢复已听原曲。显式播放命令继续当前选曲。原曲等待网络时再次暂停，不应启动保留的解码器。

`LastPlayedDeviceTest` 的 `headsetResumesOriginalWhenNextDeckPausesAtZeroGain` 和 `headsetKeepsNextDeckOnceFadeBecomesAudible` 打开平滑切换，在新曲音量仍为零和已大于零时分别暂停。默认向本应用的会话发耳机键。仅在可丢弃的 Android 15 访客模拟器中可追加 `-e mediaButtonFixture peer-sleep`。先让独立的 `cn.flc.bk.peerprobe` 播放静音再暂停，保持亮屏。用例在 BK 退到后台后熄屏，确认只有两个会话、测试播放器已暂停且系统选中 BK，再用系统命令分发未指定接收方的耳机键。检查曲目、进度和另一会话的暂停状态后唤醒。

`RecentPlaybackDeviceTest` 验证系统续播浏览入口的权限、非导出播放组件、静默查询、暂停续播、会话重建和过期命令。在同一访客飞行模式和静音样本条件下，从 Android 11 及以上的系统媒体面板单独检查卡片。用另一个独立播放器接管耳机键，暂停后回收 BK 进程。在快捷设置里选择 BK 的继续播放操作，核对原位置、焦点归属和系统耳机键，主界面应保持在后台。

`PlaybackTileDeviceTest`、`LastPlayedDeviceTest` 分别覆盖快捷设置磁贴的实时命令和上次播放恢复。另在隔离模拟器通过设置页添加磁贴，分别检查服务尚在和进程已被回收的情况。展开面板时另一播放器应继续持有焦点，点磁贴后核对进度、焦点、耳机键目标和主界面可见性。

`RestrictedTrackDeviceTest` 沿用同一静音样本和离线访客环境。模拟普通曲库的单曲受限与一般拒绝，检查后台曲终后接续、剩余插播、手动点播和失败保留。 额外在 B 等待授权时让独立的焦点请求临时独占，随后返回单曲受限。验证归还后只接续 C 一次并保留后续插播，等待时主动暂停则不恢复。 另测插播顺序为 B、原曲 A、C 或只有 B、A 时，B 被明确限制后从头播放 A 并保留后续插播。

`PlaybackQueueDeviceTest`、`PlaybackInterruptionDeviceTest`、`PlaybackCadenceDeviceTest` 和 `SilentImportDeviceTest` 的专用静音用例默认跳过。队列验证覆盖曲终自动交接时暂停或恢复后回拖原曲，也包括将无效文档插到静音样本后，令其自然续播和显式重试均失败，回拖后检查不会自动播放。只在专用的 x86_64 ranchu 模拟器访客环境执行。设置完整恢复及点歌时加入整个歌单，队列仅含 BK-Silence 和 BK-Second 两个本地文件，列表循环、没有插播、停止播放服务。两份文件均为标准 44 字节 WAV 头及 90 秒 16 kHz 单声道 16 位静音，哈希见测试源码。在上述测试命令的运行器名称前增加 `-e playbackFixture silent-pair`。`SilentImportDeviceTest` 还要求系统扫描已授权，媒体库只有这两份样本且已分别持有系统文件选择器的长期读取权限。用内存 Room 库检查重复导入、重扫和重选预览。预加载开关分别覆盖自然续播。短通知允许压低音量时继续播放，临时独占时检查等待恢复和取消操作。播放测试会操作播放服务和测试队列，运行前核对文件摘要，用模拟的离线日推验证原列表起点，检查重复点选保持进度、焦点中断时点选、尾段重播、暂停、正常前后曲、反向切回原位置、插播保留和连续衔接。中断用例通过通知令牌取得系统控制器，检查短暂音频焦点丢失、媒体键和无障碍取消恢复，检查耳机双击等待期间的手动暂停及跨曲旧跳转。`ControlGestureDeviceTest` 使用合成进度、歌词和读屏操作检查重播。暂停时从系统和应用定位，核对同位置重复定位的序号以及停止时不误发定位。`PlaybackCadenceDeviceTest` 记录播放确认时间和确认后第一次进度增长，恢复出来的非零位置本身不计为增长。结束时退出播放。

`LocalMatchPlaybackDeviceTest` 仅在上述模拟器飞行模式且无活动网络时运行。本地列表必须正好包含队列里的两份样本，游客匹配表须为空。它重建索引，在合成曲库队列中离线播放，检查本机点播失败后重试、重选待播行、重启和索引清除后的播放限制，核对自动续播等候网络的 10 秒内不重播旧匹配，再核对普通点播，随后还原静音队列、清空测试索引并退出播放。

两个 `strictMatch` 衔接用例分别验证预先准备的独立解码器与共享时间线。设备保持离线，只在测试中将预加载预算设为非计费网络，计数取址器拦截在线调用。无索引的歌曲和时长不符的候选都不允许提前取址。追加 `-e mediaButtonFixture system-sleep` 可验证只有 BK 会话时，熄屏在切歌前后由系统分发耳机键。`peer-sleep` 要求 `cn.flc.bk.peerprobe` 先播放静音并暂停且保留会话。`SilentPair` 每次发键前检查电源状态、系统选定的接收方和会话数量。

`LocalStreamRecoveryDeviceTest` 沿用同一离线访客、空索引和静音双曲前置。测试中只模拟已确认音源的在线标记和传输故障。真实服务复核授权文件、启动替换解码器并保留进度。后台验证恢复、主动暂停、另选歌曲、索引变化和本机文件失败，测试后恢复原队列与空索引。 另测本机副本起播后临时失焦并发生读取错误，网络先恢复，焦点归还才再次取址。等待时主动暂停则不取址。

`UpcomingLocalRecoveryDeviceTest` 也要求 `-e playbackFixture silent-pair -e indexFixture silent-pair`、访客空索引、飞行模式和无活动网络。合成预加载在前曲结束后才收到取址错误。核对新建索引能否在后台接上下一首，确认实际本机解码、播放进度、后续插播和诊断记录。测试结束后恢复原队列和索引。

```powershell
adb shell am instrument -w -e class cn.flc.bk.LocalMatchPlaybackDeviceTest -e indexFixture silent-pair -e playbackFixture silent-pair cn.flc.betterkugou.test/androidx.test.runner.AndroidJUnitRunner
```

`PlaybackHandoverDeviceTest` 仅供上述双静音样本的可丢弃模拟器使用。离线用例在飞行模式下传 `-e playbackFixture silent-pair`，向服务内注入网络状态，验证焦点和换网交错、暂停撤销及单曲循环，不改系统网络。真实切网用例启动时要求关闭 Wi-Fi、移动数据已验证，传 `-e playbackFixture silent-pair -e networkFixture mobile-to-wifi`。测试在应用退到后台后关闭移动数据，模拟自动续播取址超时，再开启 Wi-Fi。验证等待期间保留插播、恢复后仅重试一次并推进静音样本的进度。结束时恢复测试队列、解析器及网络设置。取址使用合成结果，不访问在线音频。

`PlaybackCadenceDeviceTest` 用同一首静音 WAV 比较可见与后台各 3.4 秒内的进度更新数、位置和进程所属 UID 收发字节，另测重新可见与后台尾段续播。`BKCadence` 仅记录毫秒、计数和字节数。使用 `adb logcat -d -s BKCadence:I` 查看。首个播放状态和进度变化均与实际扬声器出声有区别。

`FloatingBarDeviceTest` 用独立 Android 控件检查透明纯文字、空内容隐藏、字号与第二行、词标记范围和偏好读写。 `FloatingLyricTextDeviceTest` 检查逐字填色及描边、阴影的像素边界。`FloatingOptionsDeviceTest` 核对设置预览和保存。`PlayerTitleSearchDeviceTest` 检查不同宽度下的查找入口。

`PlayerSearchNavigationDeviceTest` 只在上述 API 29 及以上的隔离访客模拟器中用两首静音样本运行。要求飞行模式、无活动网络、未绑定播放服务的暂停队列、搜索历史少于 20 条且不含两首样本的标题。启动主界面，分别从胶囊、全屏、队列非当前行的读屏操作、按标题后缀筛选后的行菜单进入单曲搜索并返回，核对暂停队列和历史。仅在确认新增记录与其余历史均符合预期后移除该条测试记录。追加 `-e titleKeyboard true` 可核对键盘焦点。

```powershell
adb shell am instrument -w -e titleFixture silent-pair -e playbackFixture silent-pair -e class cn.flc.bk.PlayerSearchNavigationDeviceTest cn.flc.betterkugou.test/androidx.test.runner.AndroidJUnitRunner
```

`PowerMonitorDeviceTest` 在主线程注册和撤销观察器，将合成电池状态直接交给测试内的接收器。`BackgroundVisibilityDeviceTest`、`FloatingLyricTextDeviceTest` 和 `LyricIntervalDeviceTest` 检查窗口裁切、浮窗文本可见性、离场静止与恢复，不需要系统悬浮权限。
