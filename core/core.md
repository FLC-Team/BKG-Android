# 设备端音乐 API

## 歌词匹配

推荐与完整列表均无可靠匹配，或已核验的 LRC 正文为空时，按录音核对曲库语种。仅当语种明确为纯音乐时返回 `Instrumental`。只有曲库编号时复用补齐 hash 时的详情，其他情况最多补查一次公开资料。已有歌词优先，缺少证据时保留 `NoLyrics`。

普通曲目按录音 hash 和曲库编号先查服务推荐的歌词版本，只有编号时先核对曲库详情。推荐查询成功但没有匹配时，再查多份候选。两次筛选都以一致的录音标识为先，同时核对版本、合唱署名及可用时长。没有可比较标识时，要求歌名和歌手一致，最优版本仍有歧义时返回无匹配。按录音推荐的唯一无标识候选若完整歌名与署名一致，通用 `duration` 不参与排除，明确的毫秒时长仍须吻合。返回选中版本、`exactMatch` 及 UTF-8 正文。可从 `decodeContent`、`content` 或 `data.content` 选用可读正文，优先带真实逐字时间的 KRC，其次是增强 LRC。使用 `-DesktopRoot` 构建的库支持 KRC1 容器，手动导入与在线正文使用同一个 `readKrcDocument` 读取器。仅当 KRC 请求成功而正文无法解析或缺少逐字时标时，才回退到同版本 LRC。首个请求失败时直接返回错误，不再请求其他格式或补查曲库语种。已取得同版可读行时，备用 LRC 为空、缺少时标或发生网络故障仍显示已有内容。如果同一响应含有效的 `language`，在文末附加翻译与音译元数据。回退时仅在两份可读正文的行时间、顺序、原文及偏移一致时补入缺失的语言标记。原始正文保持不变，附加后超过 1 MiB 时舍弃附加块。

本模块将 [接口对照](../docs/接口对照.md) 中的公开曲库、取址、歌词、扫码与短信登录、账号和歌单管理封装为 Rust 函数。应用通过 UniFFI 在进程内调用，不在手机上启动服务器。

| 入口 | 维护范围 |
| --- | --- |
| [src](src/src.md) | 协议、设备、会话、响应转换、绑定及合成单测 |
| [tests](tests/tests.md) | 可选的公开元数据联调，默认不联网 |
| Cargo.toml / Cargo.lock | 构建 cdylib 和 rlib，锁定依赖。仅宿主机启用 cli 生成绑定 |
| uniffi.toml | Kotlin 绑定启用 Android 模式，由宿主机生成适配 Android 的资源释放逻辑 |

## 调用约定

- 每次安装用一个稳定 UUID 构造常驻访客 `BkClient`。同一 ID 派生相同设备字段，未启用可选注册时 dfid 用协议默认值 `-`。移动端不访问桌面用户数据。
- 公开路由不附加账号，即使从账号客户端调用。用户主动登录并确认后，由 Kotlin 将会话交给 Keystore 保护的存储。`withSession` 返回新的实例，账号切换时由 Kotlin 取消旧任务、隔离缓存和放弃迟到结果。
- 异步调用返回有类型的结果或 `ApiException`。业务层根据异常子类提供提示，取消沿协程传播。首次 20017 触发同会话只读复核，只有再次明确失效后才返回 `SessionExpired`。
- 每个 `BkClient` 实例独立处理 HTTP 429。访客和派生的登录客户端互不阻塞。等待时间按 `Retry-After` 的秒数或 HTTP 日期计算，不设两分钟上限。冷却期间新请求立即返回 `RateLimited`，客户端不排队、不自动重发。曲库与云盘取址分别保留携带 `Retry-After` 的 408、502、503、504 等待期。普通曲库取址在发送后不足 3 秒、收到响应头前遭遇明确的连接重置或超时，返回 `PlaybackConnectionInterrupted`。其他取址连接重置或无等待要求的 502、503 仍返回 `PlaybackUnavailable`。是否重试由播放器决定。`resolveFresh` 只为普通曲库授权请求新建连接池，登录实例、会话检查、冷却和播放权限与 `resolve` 相同。
- `Track` 按根部、`song`、`info`、`base` 和包装内的 `base` 逐层检查正时长，先核对毫秒字段再转换秒字段。单位为毫秒，未知填 0。会员标识不代表当前账号有权播放。`resolve` 只给完整授权返回 HTTPS 地址。临时地址不写入队列、日志或数据库。此接口不授予缓存或下载权限。
- `resolve` 与 `resolveCloud` 同时检查响应根部和 `data`。优先处理安全挑战与会话复核。根部必须有成功的 `status`，任一层明确失败的 `status`、`success` 或业务 `code` 均返回 `Denied`，即使同时提供地址或试听标志。根部状态缺失、`success` 或 `code` 格式无效时返回 `InvalidResponse`。
- 通过上述检查后，明确的试听标志或有效试听区间返回 `access = "preview"` 和空地址。一般权限拒绝、标志冲突或区间与否认试听的标志矛盾时返回 `Denied`。字段无法解析、区间残缺或成功响应缺少可用的地址字段时返回 `InvalidResponse`。明确指向不安全位置的地址仍按 `Denied` 处理。
- 仅普通曲库在明确单曲受限时可返回 `access = "restricted"`，地址和音质均为空。根 `priv_status` 必须是整数 0，`url` 必须是空数组或空字符串，并且没有试听、其他拒绝、未知字段或相互冲突的证据。前后切歌和自动续播仅能把 `preview` 与 `restricted` 两类授权结果当作单曲问题。
- `Track.title` 保留版本名与题名内部连字符，只移除匹配的歌手前缀以及文件字段中的音频扩展名。缺少独立歌手信息时可从历史文件名推断署名。`Track.artist` 保留显示署名，`artistCredits` 给出有序的 `ArtistCredit(name, id)`。同名不同 ID 分开显示，缺 ID 时只能按名称查找。曲目 ID 和听众账号 ID 不可作为歌手 ID。`vip` 表示歌曲徽标，原始 `privilege` 单独保留，两者都不参与授权判定。
- `Track.fileId` 保存上游原始条目标识，缺失时为空。云盘用单独的 `CloudTrack` 保留账号、原始文件名和独立的音频 ID。云盘页或歌曲中明确的来源账号必须与当前登录一致，任意一条冲突都会拒绝整页。未给出归属时沿用发起云盘请求的账号。`resolveCloud` 在请求授权前再次核对当前账号。切换账号后不能复用旧云盘地址。
- `rankPeriods` 和 `rankPeriod` 按榜单与期次读取公开曲目。`listeningRank` 给出最近一周或全部时间的听歌排行，`followedArtists` 仅保留能确定歌手 ID 的关注记录。
- `TrackPage`、`CollectionPage`、`CloudPage` 的 `estimated` 表示服务端未给总数，`total` 由当前页推算。满页时推算值多计一条以提示继续读取，下一页为空即可正常结束。
- 列表总数沿实际响应包装层核对。`total` 和 `total_count` 优先于 `count`，避免把当页条数当作整单总数。明确总数相互矛盾时返回 `InvalidResponse`，调用方保留上一次完整快照。
- `CollectionPage.rawCount` 为当页过滤前的记录数，浏览分页可据此累计已接收数量。旧构造函数默认传 -1，此时取 `items.size`。曲目页仍逐条严格校验，完整歌单不得因记录缺失而截短保存。
- 构建时由 [build-native.ps1](../build-native.ps1) 注入与参考端一致的静态参数。不提供相应配置时在线操作返回 `Unconfigured`。不要把协议参数或本机路径写入仓库。

## 匿名曲风与封面资料

- `shuffleGenres(ids)` 只接收公开曲库的 `albumAudioId`。跳过无效编号和重复值，查询前 50 个有效编号。只有查到标签的歌曲才返回 `GenreInfo(albumAudioId, names)`，按输入顺序排列。每首最多 8 个不重复的曲风和情绪标签。播放器在本机处理收听偏好和跳过记录。
- `trackCovers(tracks)` 每次最多 50 首，仅传缺图的普通公开歌曲。保留原始 hash、专辑 ID 与曲库 ID，缺失的字段传空串。结果是与输入等长、同序的字符串列表。空串表示保留占位图，调用方不可移除对应曲目或覆盖已有封面。本地音乐、云盘文件和私有来源不能使用这个入口。
- 两个入口即使由登录实例调用也不附加账号凭证。封面查询每批至多三次元数据请求，按曲库、专辑、hash 图片索引的顺序补查，跳过已有结果和缺少查询条件的步骤。只返回核对身份后的稳定 HTTPS 图片地址，不获取图片本身。网络错误会停止后续请求，已有可靠结果可部分返回。限流和验证挑战继续上抛。

## 普通歌曲的音质资料

- `qualityInfo(track)` 按 `128`、`320`、`flac`、`high` 固定顺序返回四个 `QualityInfo`。仅传普通曲库歌曲，最低需要原曲 hash 或曲库 ID。不要传本地文件、云盘歌曲或屏蔽项。访客匿名请求，登录后使用当前账号并参与失效复核。切换账号或曲目时丢弃迟到结果。
- `state` 为 `OFFERED` 表示上游列出该档、状态正常且权限值为零。明确不可用、权限值大于零或明确失败码对应 `RESTRICTED`。仅当存在可辨认的非空档位列表且没有该档时才是 `MISSING`。无列表、缺少必要标记等情况用 `UNKNOWN`。读取异常由 `ApiException` 表达。
- `format` 是允许展示的小写格式，未知为空。`sizeBytes` 是字节数，`bitrate` 的单位是 kbps。`privilege`、`status`、`payType`、`failProcess` 是该档的上游数值，未知数值统一为 -1。接口不提供地址、文件 hash、登录信息或原始服务端消息。
- 以上资料不能证明当前账号拥有播放、缓存或下载权限，也不能代替实际播放音质。仍须由 `resolve` 独立请求原曲授权。只有 hash 且补查到其他专辑时，保留原 hash 和原专辑，不拼接其他专辑的曲库 ID。缺 hash 时按精确曲库 ID 补查，回传的专辑与请求明确冲突则拒绝。

## 可选的安装注册

- 仅在未登录的用户主动确认后调用访客的 `registerDevice()`。调用只发一次请求，不自动重试。扫码、短信窗口与注册过程应互斥。应用启动、恢复账号或取址都不会触发注册。
- 注册使用已有安装 UUID 的派生值、客户端协议字段和请求时间。不读取真实硬件编号、传感器、机型、电量、存储或个人文件，也不填入桌面端的示例设备数据。服务是否接受这种最小请求尚未实测。
- 返回值为不透明的 `ByteArray`，收到结果不会立即启用。先由 Android 进行私有加密、认证并可靠保存，再调用同一访客的同步方法 `useRegistration(record)`。冷启动先恢复注册，再调用 `withSession`。记录不可写入日志、用户备份或分享内容。保存失败时重试本机保存，避免重新注册。
- 注册生效后，访客及其后续派生的登录客户端共享 dfid。重复恢复同一记录是幂等操作。错误安装、异常格式返回 `InvalidInput`，已登录、并发操作或试图覆盖另一条生效记录返回 `WriteRejected`。明确拒绝、验证挑战、限流及不确定结果分别处理。注册失败保留原状态，不保证改变任何服务权限。

## 登录与会话

- 短信试用只接受访客客户端。`sendMobileCode(phone)` 和 `loginByMobile(phone, code)` 分开提交，均用固定 HTTPS 主机，不重试。前者成功仅表示服务确认请求。后者返回不透明会话，沿用扫码的本机身份、注册绑定和存储约束。不可记录输入或响应原文。
- `CodeInvalid`、`CodeExpired`、`MultipleAccounts` 分别表示验证码不正确、已过期或手机号关联多个账号。需要额外验证时返回 `Challenge`，限流返回 `RateLimited`。服务端兼容性尚待获授权验证。

- 只在用户发起登录后调用 `qrCode()`。应用按返回的官方地址在本机生成二维码，使用同次返回的临时值调用 `qrCheck(key)`。一次调用只轮询一次，取消时不再后台继续。
- 状态 0 表示过期，1 等待扫码，2 等待手机确认。仅状态 4 且账号、挑战与确认信息一致时返回非空会话。过期与网络超时、设备验证、无效响应分开处理。会话只能在原安装身份下恢复。
- 已注册后两种登录方式生成的会话还绑定确认时使用的注册标识。恢复时如原回执缺失、损坏或被替换，`withSession` 返回 `SessionUnconfirmed`，不创建账号客户端。保留登录密文，重新读取并激活原回执后可再次尝试本地恢复。旧版及未注册登录仍按原安装身份校验。
- 账号请求与独立复核在根层、`data`、`data.data` 和 `result` 检查错误和验证要求，不进入列表记录。验证挑战优先于 20017。同一账号实例复核期间，尚未发送的账号请求等待同一次复核。只有确认有效才放行这批等待请求，首次失败的操作不重发。验证挑战、超时、取消或身份冲突保留登录，不阻止之后独立发起的访问。明确二次失效后停止本实例的账号请求。访客、登录请求和其他账号实例独立运行。

## 搜索与公开歌单

- 五类搜索在同一响应对象中按 `lists`、`list`、`info` 顺序取数组。空数组有效，格式错误或业务拒绝时返回错误，不能拿发现页的推荐歌单替代搜索结果。分页总数只从选定数组所在对象及其上层读取。
- `CollectionPage.searchCaptions` 与 `TrackPage.searchCaptions` 仅用于搜索。专辑优先取结构化歌手，歌手和歌单没有简介时可显示服务返回的作品数量。歌词搜索只读 `Lyric` 命中提示。没有说明的页面可返回空数组，有说明时按过滤后的可见行逐条对应，缺项填空串。`rawCount` 仍是过滤前条数，不可据此索引说明。

- `searchDefault()` 返回首个可用的访客默认搜索词，无可用词时返回空串。仅有广告位也视为无默认词，禁止把推广标题或跳转参数当成查询。它与热搜 `hotSearch()`、联想 `suggest(query)` 独立请求。
- `playlistDetail(id)` 返回公开歌单的 `CatalogDetail`，含全局 ID、标题、封面和简介。响应须明确指向请求的歌单。该入口与收藏前的 `playlistSource(id)` 复用公开详情请求。详情、相似推荐和曲目可独立加载。
- `similarPlaylists(id)` 一次返回有序的 `List<CollectionInfo>`。仅采用推荐分组内明确公开的全局 ID，跳过原歌单、重复项、隐私标记或身份冲突的条目。创建者的歌单编号只用于来源核对。
- 以上两个歌单入口只接受公开歌单卡片的 `id`。数字本身无法判定所属资源，调用方不得把账号歌单的 `listId` 或创建者的 `sourceListId` 传入。
- 仅 `playlist(id, page, size)` 保留服务端明确屏蔽的条目。此时 `Track.unavailable` 为真，只有本歌单 `fileId` 可用于定位，曲目身份和显示信息均为空。该项占一个分页位置，不可播放、补查、编辑或分享，不得移除后再把其余项当成完整快照。其他异常记录仍导致整页失败。
- `TrackPage.confirmedEmpty` 默认假。仅公开歌单首批返回明确成功、曲目数组为空、同一分页链提供显式零总数且无冲突或限制时为真。清空公开歌单旧快照必须同时检查该标记和空列表。仅有 `count=0`、估算结果或后续页结束均不足以确认清空。账号歌单和其他路由继续使用各自的完整性规则。

## 歌手、专辑和榜单资料

- 发现页调用 `newAlbumsByRegion(region, page, size)` 获取分区新碟，地区值为 `chn` 华语、`eur` 欧美、`jpn` 日本、`kor` 韩国。旧入口 `newAlbums(page, size)` 默认华语。地区按小写精确匹配，其他值返回 `InvalidInput`。分区为明确空数组时结束当前地区分页，缺失或形态错误返回 `InvalidResponse`。各区独立记录页码和 `rawCount`。
- `artistDetail(id)`、`albumDetail(id)`、`rankInfo(id, periodId)` 返回公开的 `CatalogDetail`。标题、封面和简介由服务端提供。可选文本缺失时为空串，歌手的 `fans` 未知时为 -1，实际为零时保留 0。
- `artist(id, page, size)` 读取歌手热门曲目，`artistSingles(id, page, size)` 读取最新单曲。均按歌手 ID 请求公开的 `TrackPage`，分别由服务端按热度和发行顺序分页，保留原顺序、版本和合作者。页码为 1 至 10000，每页 1 至 100 条。调用方需分别管理页码及快照。即使列表含有效曲目，外层未确认成功或响应内层明确失败时也拒绝整页，避免覆盖已有快照。
- `artistAlbums(id, page, size, hot)` 返回 `CollectionPage`。页码从 1 开始，`hot = false` 按最新排序，`true` 按最热排序。只对当页缺封面的专辑批量补查一次，按专辑 ID 匹配。
- 专辑曲目通过 `album(id, page, size)` 单独读取。页级专辑编号必须与请求一致。合集中的曲目可保留原始专辑编号，仅在曲目未注明时补入请求编号。若同一曲目内各字段指向不同专辑，或响应明确失败，整页拒绝。专辑的 `publishDate` 和 `language` 保留原始发行信息。`artist` 是署名，`artists` 只包含有明确歌手 ID 和姓名的跳转目标。
- `rankInfo` 的最新期次传空字符串，更新频率见 `updateFrequency`。榜单曲目通过 `rank` 读取当前期，或向 `rankPeriod` 传入 `rankPeriods` 返回的历史期次 ID。详情和曲目分别核对响应身份，曲目页出现明确的错榜、错期或失败状态时整页拒绝，调用方保留旧快照。未提供期号时仍可读取，当前期允许返回实际期号。
- `audioRelated(albumAudioId, page, size)` 按正整数曲库 ID 读取其他版本，PC 端每页 30 条。返回 `TrackPage`，保留原顺序和重复录音。该接口仅查询公开曲目资料。

## 只读评论

- `resourceComments(kind, id, categoryId, hotWord, page, size)` 按资源分别读取评论。`song` 用曲库 ID，`album` 用专辑 ID，`playlist` 仅传公开全局歌单 ID，禁止传账号歌单的私有编号。
- 两个筛选参数传空字符串表示全部。只有歌曲允许指定一个分类 ID 或热词。未筛选的歌曲评论页返回 `categories` 和 `hotWords`。原 `comments(albumAudioId, page, size)` 保留为全部歌曲评论入口。
- `CommentPage.total` 表示总数，`estimated` 为真时由页长推算。`hasMore` 非空表示接口明确给出了续页标记。无 `tid` 的评论仍可显示。
- `replies` 只读取歌曲楼层，必须提供原歌曲的曲库 ID、评论 `tid` 和分区 `specialId`。分区优先取该条评论的子分区，缺失时使用同一歌曲的页面分区。专辑和歌单不开放楼层回复。

## 账号资料与关注

- `profile()` 始终是登录确认时的本机快照。主动读取 `userProfile()` 获得当前账号的 `userId`、昵称、签名、性别和生日。若 `signatureKnown` 或 `birthdayKnown` 为假，缺失或异常的对应字段不能用来确认已清空。
- `updateProfile(nickname, signature, sex, birthday)` 只传有变化的字段。传 null 表示省略，签名和生日传空字符串表示清空。昵称去掉两端空白后为 1 至 50 个 UTF-16 单元，签名最多 200 个，保留空格。性别传字符串 0（女）、1（男）、2（保密）。生日为有效公历日期 `yyyy-MM-dd`。
- 修改资料只向 `update.user.kugou.com` 的 HTTPS 端点提交请求体，禁止跟随重定向或回退明文。桌面模块使用 HTTP，Android 的 HTTPS 可用性需获授权后实测。
- `setArtistFollow(id, follow)` 只接收明确的歌手 ID，true 关注，false 取消。使用 `followedArtists()` 回读结果。该列表先核对原始记录数和续页标记，再排除普通用户并合并重复歌手。遇到不完整或冲突的响应时不可据此判定取消成功。
- 资料、关注与歌单共用本会话的写入锁。服务明确拒绝或正在写入时返回 `WriteRejected`。丢失响应、缺少确认、回执身份不一致等情况返回 `WriteUnknown`。写入和取消后均不自动重发。界面保留草稿，按原账号回读核对，切换会话后丢弃迟到结果。

## 账号推荐和播放历史

- `dailyHistory()` 返回服务下发的日期和期次名，`dailyIssue(issue)` 按原始配对查询。相同日期可能有不同期次，切换账号后应丢弃旧列表。期次名只在内存中传递。
- `forYou(albumAudioIds)` 接受当前账号最近喜欢记录中 1 至 10 个有效曲库 ID。取 `albumAudioId`，不传 hash 或云盘音频 ID。没有可用记录时不请求。
- `followedReleases(lastAlbumId)` 按时间返回关注歌手的新专辑，使用 `items` 中的 `id` 打开专辑，`nextAlbumId` 续页。每次请求 30 张。
- `recentPlays(cursor)` 读取账号历史，`tracks` 保留重复播放，`nextCursor` 续页。读取过程中仅补充曲库资料，不触发上报。
- 两种游标首次传空串，后续返回空串即结束。游标由当前账号持有，不写入日志和跨账号缓存。分页页面应拦截重复页及过期请求。
- `uploadPlayHistory(albumAudioId, time)` 只上报一条已确认的播放。传正整数曲库 ID 和达到上报条件时的 Unix 秒数，不能用 hash、云盘音频 ID、毫秒或播放进度。播放器负责检查同步开关、账号、有效听歌时长及实例去重。核心拒绝并发上报和本会话最近一条相同 ID、时间的再次提交。无自动补传。

## 账号歌单

- `userPlaylists` 保留原有分页浏览能力。编辑前调用 `playlistDirectory(boundFavoriteId)` 加载完整目录。参数为该账号已确认的“我喜欢”候选 ID，无绑定传空串。切换账号须切换客户端和绑定。
- 账号目录与曲目都要求根部 `status = 1`。响应包装层明确失败或状态异常时拒绝整页，即使列表为空也不能据此清空收藏、移除本机快照或确认删除成功。
- `AccountPlaylist.kind` 取 `favorite`、`created`、`collected` 或 `unknown`。所有账号目录条目均通过 `userPlaylist(listId, page, size)` 读取。收藏的他人歌单使用本账号的 `listId`，`globalId` 仅用于匹配来源。界面依据 `canEdit` 和 `canDelete` 显示曲目管理、删除或取消收藏入口。
- 有多个“我喜欢”候选时，请用户从 `favoriteCandidate` 中选择。再用选择的 ID 读取目录，确认其为 `favorite` 后按账号保存。云端喜欢通过对应歌单增删，取消喜欢需传该歌曲在该歌单内的所有 `fileId`。
- `createPlaylist` 和 `collectPlaylist` 返回服务端提供的账号歌单 ID，可能为空。收藏会请求 `playlistSource` 核实公开详情。创建者 `ownerId`、来源歌单 `sourceListId` 和 `sourceGid` 不作为当前账号的编辑目标。`addCollectedSongs` 在写锁内重新核对本账号独立副本、来源和目录，限追加来源缺曲。普通编辑不放开收藏歌单，结果以回读为准。
- `addPlaylistSongs` 和 `removePlaylistSongs` 每次提交 1 至 1000 项。删除条目仅接受歌单内的正整数 `fileId`。`deletePlaylist` 仅删除可管理的自建歌单或取消收藏，系统歌单及候选不可删除。
- 每次写入只发一次。服务明确拒绝或目标权限变化返回 `WriteRejected`。响应丢失、缺少确认、无法解析或外层确认与内层状态矛盾时返回 `WriteUnknown`。调用方保留待核对记录并重新读取受影响资源，切勿自动补发。手动取消已发出的请求也需回读核实。

## 维护

在具备宿主 Rust 和系统链接工具的环境中进入本目录。已缓存依赖时可使用以下命令，Cargo 缓存目录应与根构建脚本一致。

```powershell
cargo fmt --check
cargo test --offline --locked
cargo clippy --offline --locked --all-targets -- -D warnings
```

修改 UniFFI 导出的结构、错误或函数后，重新生成 Kotlin 和两个 Android 架构的库，再构建 APK。绑定生成器和动态库使用同一版本的 UniFFI。
