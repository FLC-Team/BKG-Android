# 系统播放界面

`TileSettings.kt` 在“我的 → 设置 → 桌面与歌词 → 快捷设置磁贴”提供 BetterKuGou 播放磁贴入口。Android 13 及以上仅在用户点击“添加磁贴”后调用 `StatusBarManager.requestAddTileService` 请求系统确认。旧版本或系统不支持时，提示下拉展开快捷设置，在“编辑”中手动添加。添加后可从面板播放、暂停、取消等待或取消自动恢复。

等待确认时禁用重复点击，区分添加成功、已添加、未添加和系统仍在处理。每次请求单独接收结果，65 秒未收到回复时提示核对面板。离开页面或窗口停止时取消等待，迟到的回调不影响下一次请求。添加状态不写入偏好。`SettingsSearchTest` 检查磁贴和小组件的独立定位，`TileSettingsTest` 覆盖系统回复、重复回调、超时和取消。

`WidgetDisplay.kt` 按登录实例和桌面实例管理显示状态。移除最后一个小组件时撤销控制、取消封面读取并丢弃旧结果。没有桌面实例时不启动图片读取。

`PlaybackWidget.kt` 包含桌面小组件的接收器、RemoteViews 更新和 `PlaybackSurfaces` 生命周期管理。应用清单注册私有接收器，`res/xml/playback_widget_info.xml` 声明默认尺寸和可调整范围。

播放服务建立后创建 `PlaybackSurfaces`，销毁前调用 `close()`。组件通过 `Playback.state` 的已确认曲目和播放意图驱动。只在曲目、播放意图、中断状态、桌面实例或封面变化时更新，播放进度不传给桌面。已安装小组件时按登录实例读取共用的有界在线封面缓存，登录实例变化时丢弃旧缩略图，本地音频通过 [LocalArtwork.kt](../LocalArtwork.kt) 优先读取内嵌图片，缺失时尝试系统专辑图。桌面缩略图最长边 160 像素。切歌、切换账号和重新扫描后，迟到的封面请求不能覆盖当前图片。

`WidgetSettings.kt` 在“我的 → 设置 → 桌面与歌词”请求桌面确认添加。桌面不支持直接添加时引导用户从小组件列表选择。`WidgetSize.kt` 定义 168 × 96dp 窄版、234 × 96dp 紧凑版和 270 × 152dp 大版，分别对应 `res/layout/playback_widget_narrow.xml`、`playback_widget.xml` 和 `playback_widget_large.xml`。窄版与紧凑版复用 `playback_widget_controls.xml`。三种布局都将播放、暂停和切歌图标按固有尺寸居中。大字体时隐藏次要文字，保留三个至少 48dp 的按键。

Android 12 起由桌面按分配空间自行选择布局。Android 8–11 按每个实例报告的宽高范围生成横竖屏布局，宽度未知时使用窄版。桌面调整大小只重绘该实例，封面必须与当前会话、曲目和扫描版本匹配，缩放不会发起额外读取。

点击标题或空闲组件打开应用。控制指令通过显式不可变 PendingIntent 发送。`WidgetControls.kt` 仅在内存中关联随机视图 ID、账号实例、曲目、播放意图和中断状态。临时失焦时副标题提示将自动恢复，暂停键的读屏动作改为取消自动恢复。焦点变化撤销旧按键，不重复请求同一封面。旧指令只刷新桌面，不控制新会话。发送到桌面的字段经过 `publicMediaLabel` 过滤，不传私有文件地址、授权地址或队列。

退出播放会取消图片任务、移除悬浮歌词并清空桌面曲目信息。若系统强杀进程，桌面可能保留旧画面至下次冷启动或桌面请求更新。账号变更时若没有播放服务，`Catalog` 主动复位桌面。`WidgetSizeTest`、`WidgetDisplayTest` 覆盖尺寸回退、封面生命周期和账号隔离。设备测试 `WidgetViewsTest` 通过 Android RemoteViews 检查三种尺寸的按钮区域、横竖屏、空闲、大字体和标签回退。
