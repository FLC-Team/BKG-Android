# 公开接口联调

`guest.rs` 包含显式启用的访客测试。它们只查询元数据，检查授权分类与字段形态，不跟随媒体链接，不取歌词，不输出用户内容，也不登录。结果依赖上游响应，和默认离线单测分开记录。

| 用例 | 检查范围 |
| --- | --- |
| guest_search_and_authorization | 搜索、选择一条无会员标识记录并检查完整、试听或拒绝结果，查询榜单及实际榜内曲目 |
| public_collections | 歌手、专辑和歌单搜索，逐类打开公开曲目列表 |
| public_rank_period_metadata | 读取榜单期次、期次内的曲目和按 hash 查询的公开资料，不执行授权取址 |
| discovery_pages | 热搜、提示词、分类、推荐歌单、新歌、新碟及评论返回结构 |
| new_album_regions | 分别读取华语、欧美、日本和韩国新碟首页，校验目标分区和可打开的专辑编号，仅输出地区与条数，允许实际空数组 |

联调时需将专用测试安装 UUID 提供给 `BK_TEST_INSTALLATION_ID`。构建测试二进制时需配置公开访问所用的 `BK_ANDROID_SALT`、`BK_TRACK_SALT` 和 `BK_PARAMS_SALT`。协议参数只从参考项目读取，不使用用户凭证。默认测试和格式检查见[上级速查](../core.md)。
