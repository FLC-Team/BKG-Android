//! Public, read-only discovery, hints and comment threads.
use crate::{
    api::{keyword, numeric_id, page_start, write_id},
    model::Result,
    normalize::{
        collection_rows, collections, number, page_roots, page_rows, public_track,
        public_track_page, text, total, valid_collection_id, CollectionKind,
    },
    ApiError, BkClient, CollectionInfo, CollectionPage, Comment, CommentPage, TrackPage,
};
use serde_json::{json, Value};

// Resource type identifier from comment_music.js, shared by song comments and their replies.
const SONG_COMMENTS: &str = "fc4be23b4e972707f36b8a828a93ba8a";
const PLAYLIST_COMMENTS: &str = "ca53b96fe5a1d9c22d71c8f522ef7c4f";
const ALBUM_COMMENTS: &str = "94f1792ced1df89aa68a7939eaf2efca";
pub(crate) const AUDIO_RELATED: &str = "/v3/album_audio/related";
const SEARCH_DEFAULT: &str = "/searchnofocus/v1/search_no_focus_word";
const NEW_ALBUMS: &str = "/musicadservice/v1/mobile_newalbum_sp";

#[uniffi::export(async_runtime = "tokio")]
impl BkClient {
    /// The search box uses the first usable visitor suggestion, independent of the hot list.
    pub async fn search_default(&self) -> Result<String> {
        let (fields, body) = default_search_fields();
        let data = self.call(SEARCH_DEFAULT, None, fields, Some(body)).await?;
        Ok(default_search_word(&data))
    }

    /// Extract just the display words, maintaining service order across tabs.
    pub async fn hot_search(&self) -> Result<Vec<String>> {
        let json = self
            .call(
                "/api/v3/search/hot_tab",
                Some("msearch.kugou.com"),
                json!({"navid":1,"plat":2}),
                None,
            )
            .await?;
        Ok(words(&json))
    }

    /// Return plain search suggestions. The caller owns IME debounce and cancellation.
    pub async fn suggest(&self, query: String) -> Result<Vec<String>> {
        let query = keyword(&query)?;
        let json = self
            .call(
                "/v2/getSearchTip",
                Some("searchtip.kugou.com"),
                json!({
                    "keyword":query,"AlbumTipCount":10,"CorrectTipCount":10,"MVTipCount":10,
                    "MusicTipCount":10,"radiotip":1
                }),
                None,
            )
            .await?;
        Ok(words(&json))
    }

    /// The app supplies the default "0" category, so it is not repeated here.
    pub async fn playlist_tags(&self) -> Result<Vec<CollectionInfo>> {
        let json = self
            .call(
                "/pubsongs/v1/get_tags_by_type",
                None,
                json!({}),
                Some(json!({
                    "tag_type":"collection","tag_id":0,"source":3
                })),
            )
            .await?;
        Ok(tags(&json))
    }

    /// Only public global collection identifiers are accepted by the playlist track API.
    pub async fn top_playlists(
        &self,
        category_id: String,
        page: i32,
        size: i32,
    ) -> Result<CollectionPage> {
        let start = page_start(page, size)?;
        let category = numeric_id(&category_id)?;
        let json = self
            .call(
                "/v2/special_recommend",
                Some("specialrec.service.kugou.com"),
                json!({}),
                Some(json!({
                    "platform":"android","userid":0,"module_id":1,"page":page,"pagesize":size,
                    "req_multi":1,"retrun_min":5,"return_special_falg":1,
                    "special_recommend":{
                        "withtag":1,"withsong":1,"sort":1,"ugc":1,"is_selected":0,"withrecommend":1,
                        "area_code":1,"categoryid":category
                    }
                })),
            )
            .await?;
        collections(&json, start, size, CollectionKind::Playlist)
    }

    /// Follow the PC default region for new albums.
    pub async fn new_albums(&self, page: i32, size: i32) -> Result<CollectionPage> {
        self.new_albums_by_region("chn".into(), page, size).await
    }

    /// All four regions share one public request. Select only the requested response array.
    pub async fn new_albums_by_region(
        &self,
        region: String,
        page: i32,
        size: i32,
    ) -> Result<CollectionPage> {
        let start = page_start(page, size)?;
        let body = new_album_fields(&region, page, size)?;
        let data = self.call(NEW_ALBUMS, None, json!({}), Some(body)).await?;
        new_album_page(&data, &region, start, size)
    }

    /// New releases have a separate endpoint, independent of chart summaries.
    pub async fn new_songs(&self, page: i32, size: i32) -> Result<TrackPage> {
        let start = page_start(page, size)?;
        let json = self
            .call(
                "/musicadservice/container/v1/newsong_publish",
                None,
                json!({}),
                Some(json!({
                    "rank_id":21608,"userid":0,"page":page,"pagesize":size,"tags":[]
                })),
            )
            .await?;
        public_track_page(&json, start, size, false)
    }

    /// The related-recordings service uses a dedicated client version and no gateway defaults.
    pub async fn audio_related(
        &self,
        album_audio_id: String,
        page: i32,
        size: i32,
    ) -> Result<TrackPage> {
        let start = page_start(page, size)?;
        let fields = related_fields(&album_audio_id, page, size)?;
        let data = self.call(AUDIO_RELATED, None, fields, None).await?;
        related_page(&data, start, size)
    }

    /// Keep the original song-only call as a shorthand for an unfiltered discussion.
    pub async fn comments(
        &self,
        album_audio_id: String,
        page: i32,
        size: i32,
    ) -> Result<CommentPage> {
        self.resource_comments(
            "song".into(),
            album_audio_id,
            String::new(),
            String::new(),
            page,
            size,
        )
        .await
    }

    /// Public playlist discussions take a global collection ID. Only songs have filters and replies.
    pub async fn resource_comments(
        &self,
        kind: String,
        id: String,
        category_id: String,
        hot_word: String,
        page: i32,
        size: i32,
    ) -> Result<CommentPage> {
        let start = page_start(page, size)?;
        let (path, fields) = comment_fields(&kind, &id, &category_id, &hot_word, page, size)?;
        let data = self.call(path, None, fields, None).await?;
        comments(&data, start, size, path == "/mcomment/v1/cmtlist")
    }

    /// Thread ID and partition ID are separate. Missing either must not fall back to another thread.
    pub async fn replies(
        &self,
        album_audio_id: String,
        tid: String,
        special_id: String,
        page: i32,
        size: i32,
    ) -> Result<CommentPage> {
        let start = page_start(page, size)?;
        write_id(&album_audio_id)?;
        if !discussion_id(&tid) || !discussion_id(&special_id) {
            return Err(ApiError::InvalidInput);
        }
        let json = self.call("/mcomment/v1/hot_replylist",None,json!({
            "mixsongid":album_audio_id,"tid":tid,"childrenid":special_id,"need_show_image":1,
            "p":page,"pagesize":size,"show_classify":1,"show_hotword_list":1,"code":SONG_COMMENTS
        }),None).await?;
        comments(&json, start, size, false)
    }
}

fn new_album_fields(region: &str, page: i32, size: i32) -> Result<Value> {
    if !matches!(region, "chn" | "eur" | "jpn" | "kor") {
        return Err(ApiError::InvalidInput);
    }
    Ok(json!({"apiver":20,"token":"","page":page,"pagesize":size,"withpriv":1}))
}

/// A missing region is a response failure. A present empty array ends only this region,
/// even when the same envelope contains a list or continuation for other regions.
fn new_album_page(data: &Value, region: &str, start: i32, size: i32) -> Result<CollectionPage> {
    let (root, parent) = page_roots(data)
        .into_iter()
        .find(|(root, _)| root.get(region).is_some())
        .ok_or(ApiError::InvalidResponse)?;
    let raw = root[region].as_array().ok_or(ApiError::InvalidResponse)?;
    let pagination = if raw.is_empty() {
        (start, true)
    } else {
        let (total, estimated, _) =
            library_pagination(&[root, parent, data], start, size, raw.len())?;
        (total, estimated)
    };
    let mut page = collection_rows(raw, pagination, CollectionKind::Album)?;
    // Only canonical album identifiers can be opened by the public detail and track APIs.
    page.items.retain(|item| write_id(&item.id).is_ok());
    if !raw.is_empty() && page.items.is_empty() {
        return Err(ApiError::InvalidResponse);
    }
    Ok(page)
}

fn default_search_fields() -> (Value, Value) {
    (
        json!({"clientver":12329}),
        json!({
            "plat":0, "userid":0, "tags":"{}", "vip_type":65530, "m_type":0, "own_ads":{},
            "ability":"3", "sources":[], "bitmap":2, "mode":"normal"
        }),
    )
}

/// The default can be submitted by an empty search action, so never forward a link as a query.
fn default_search_word(data: &Value) -> String {
    words(data)
        .into_iter()
        .find(|word| valid_word(word) && !word.contains("://") && !word.starts_with("//"))
        .unwrap_or_default()
}

fn related_fields(id: &str, page: i32, size: i32) -> Result<Value> {
    Ok(
        json!({"album_audio_id":write_id(id)?,"appid":1005,"area_code":1,"clientver":12329,
        "page":page,"pagesize":size,"show_input":1,"show_type":0,"sort":1,"type":0,"version":1}),
    )
}

/// Preserve ordering and duplicate recordings. No title-based search or URL lookup is performed.
fn related_page(data: &Value, start: i32, size: i32) -> Result<TrackPage> {
    let page = page_rows(
        data,
        &[
            "items",
            "list",
            "lists",
            "info",
            "songs",
            "songlist",
            "song_list",
        ],
    )?;
    let tracks = page.rows.iter().map(public_track).collect::<Result<_>>()?;
    let (total, estimated, _) = library_pagination(&page.layers, start, size, page.rows.len())?;
    Ok(TrackPage {
        tracks,
        search_captions: Vec::new(),
        confirmed_empty: false,
        total,
        estimated,
    })
}

/// Count aliases and explicit continuation flags used by the desktop library page helper.
fn library_pagination(
    layers: &[&Value],
    start: i32,
    size: i32,
    count: usize,
) -> Result<(i32, bool, Option<bool>)> {
    let first = |keys: &[&str]| {
        layers.iter().find_map(|row| {
            keys.iter()
                .find_map(|key| row.get(key).filter(|v| !v.is_null() && *v != ""))
        })
    };
    let (mut total, estimated) = match (first(&["total", "total_count"]), first(&["comments_num"]))
    {
        (None, Some(value)) => total(&[&json!({"total":value})], start, size, count)?,
        _ => total(layers, start, size, count)?,
    };
    let more = first(&["has_more", "hasMore", "has_next", "more"])
        .map(|flag| {
            if let Some(flag) = flag.as_bool() {
                return Ok(flag);
            }
            match number(flag) {
                Some(1) => Ok(true),
                Some(0) => Ok(false),
                _ => Err(ApiError::InvalidResponse),
            }
        })
        .transpose()?;
    if count == 0 && more == Some(true) {
        return Err(ApiError::InvalidResponse);
    }
    if let (true, Some(more)) = (estimated, more) {
        total = start + count as i32 + i32::from(more);
    }
    Ok((total, estimated, more))
}

fn discussion_id(id: &str) -> bool {
    valid_collection_id(id) && !matches!(id, "null" | "undefined")
}

fn valid_word(word: &str) -> bool {
    !word.trim().is_empty() && word.chars().count() <= 256 && !word.chars().any(char::is_control)
}

/// Song categories use page; all other comment requests use p. Keep the two resource
/// services distinct and never allow an arbitrary code, endpoint or private account ID.
fn comment_fields(
    kind: &str,
    id: &str,
    category: &str,
    word: &str,
    page: i32,
    size: i32,
) -> Result<(&'static str, Value)> {
    if !category.is_empty() && !word.is_empty() {
        return Err(ApiError::InvalidInput);
    }
    let mut fields = json!({"need_show_image":1,"pagesize":size});
    let path = if kind == "song" {
        write_id(id)?;
        fields["mixsongid"] = id.into();
        fields["code"] = SONG_COMMENTS.into();
        fields["extdata"] = "0".into();
        if !category.is_empty() {
            write_id(category)?;
            fields["type_id"] = category.into();
            fields["sort_method"] = 1.into();
            fields["page"] = page.into();
            return Ok(("/mcomment/v1/cmt_classify_list", fields));
        }
        if !word.is_empty() {
            if !valid_word(word) {
                return Err(ApiError::InvalidInput);
            }
            fields["hot_word"] = word.trim().into();
            fields["p"] = page.into();
            return Ok(("/mcomment/v1/get_hot_word", fields));
        }
        fields["ver"] = 6.into();
        "/mcomment/v1/cmtlist"
    } else {
        if !category.is_empty() || !word.is_empty() {
            return Err(ApiError::InvalidInput);
        }
        match kind {
            "album" => {
                write_id(id)?;
                fields["code"] = ALBUM_COMMENTS.into();
            }
            "playlist" if discussion_id(id) => {
                fields["code"] = PLAYLIST_COMMENTS.into();
                fields["content_type"] = 0.into();
                fields["tag"] = 5.into();
            }
            _ => return Err(ApiError::InvalidInput),
        }
        fields["childrenid"] = id.into();
        "/m.comment.service/v1/cmtlist"
    };
    fields["p"] = page.into();
    fields["show_classify"] = 1.into();
    fields["show_hotword_list"] = 1.into();
    Ok((path, fields))
}

/// Traverse only known service containers. Never present an arbitrary message or URL as a hint.
fn words(json: &Value) -> Vec<String> {
    fn visit(v: &Value, out: &mut Vec<String>, depth: usize) {
        if depth > 7 || out.len() >= 20 {
            return;
        }
        match v {
            Value::Array(items) => {
                for item in items {
                    visit(item, out, depth + 1);
                }
            }
            Value::Object(_) => {
                for field in [
                    "keyword",
                    "searchword",
                    "search_word",
                    "word",
                    "HintInfo",
                    "hintinfo",
                    "KeyWord",
                    "show_word",
                    "default_word",
                ] {
                    if v[field].is_string() {
                        visit(&v[field], out, depth + 1);
                        break;
                    }
                }
                for key in [
                    "data",
                    "list",
                    "lists",
                    "info",
                    "items",
                    "hot",
                    "keywords",
                    "hotwords",
                    "hot_list",
                    "hot_keywords",
                    "MusicTip",
                    "AlbumTip",
                    "AuthorTip",
                    "SingerTip",
                    "CorrectTip",
                    "RecordDatas",
                    "Datas",
                    "records",
                    "default",
                    "default_search",
                    "fallback",
                ] {
                    if let Some(child) = v.get(key) {
                        visit(child, out, depth + 1);
                    }
                }
            }
            Value::String(word) => {
                let word = word.trim();
                if !word.is_empty() && word.chars().count() <= 256 && !out.iter().any(|s| s == word)
                {
                    out.push(word.into());
                }
            }
            _ => {}
        }
    }
    let mut result = Vec::new();
    visit(json, &mut result, 0);
    result
}

fn tags(json: &Value) -> Vec<CollectionInfo> {
    fn visit(v: &Value, result: &mut Vec<CollectionInfo>, depth: usize) {
        if depth > 6 || result.len() >= 512 {
            return;
        }
        if let Some(array) = v.as_array() {
            for item in array {
                visit(item, result, depth + 1);
            }
        } else if v.is_object() {
            let id = text(v, &["tag_id", "category_id", "type_id", "id"]);
            let title = text(
                v,
                &["tag_name", "category_name", "type_name", "name", "label"],
            );
            if id.parse::<u64>().is_ok_and(|id| id > 0)
                && !title.is_empty()
                && !result.iter().any(|item| item.id == id)
            {
                result.push(CollectionInfo {
                    id,
                    title,
                    cover: String::new(),
                    ..Default::default()
                });
            }
            for key in [
                "children", "son", "tags", "tag_list", "list", "info", "data",
            ] {
                if let Some(child) = v.get(key) {
                    visit(child, result, depth + 1);
                }
            }
        }
    }
    let mut result = Vec::new();
    visit(json, &mut result, 0);
    result
}

/// Read only the named comment metadata containers. A reply's profile or message must never
/// supply a filter that the app would send back in another request.
fn filters(data: &Value) -> (Vec<CollectionInfo>, Vec<String>) {
    let mut categories = Vec::new();
    let mut hot_words = Vec::new();
    for layer in [&data["data"]["data"], &data["data"], data] {
        if categories.is_empty() {
            if let Some(options) = ["classify_list", "classify", "cmt_classify"]
                .iter()
                .find_map(|key| layer.get(key))
            {
                categories = tags(options);
                categories.retain(|item| write_id(&item.id).is_ok());
            }
        }
        if hot_words.is_empty() {
            if let Some(options) = ["hotword_list", "hot_word_list", "hotwords"]
                .iter()
                .find_map(|key| layer[key].as_array())
            {
                let mut seen = std::collections::HashSet::new();
                for option in options {
                    let word = option.as_str().or_else(|| {
                        ["hot_word", "word", "content", "name"]
                            .iter()
                            .find_map(|key| option[key].as_str())
                    });
                    if let Some(word) = word.filter(|word| valid_word(word)).map(str::trim) {
                        if seen.insert(word) {
                            hot_words.push(word.to_owned());
                        }
                    }
                }
            }
        }
    }
    (categories, hot_words)
}

fn comments(json: &Value, start: i32, size: i32, include_filters: bool) -> Result<CommentPage> {
    let page = page_rows(
        json,
        &[
            "comments",
            "comment_list",
            "commentlist",
            "list",
            "lists",
            "items",
            "replylist",
            "reply_list",
            "info",
        ],
    )?;
    let raw = page.rows;
    let mut fallback = text(
        json,
        &[
            "data.data.special_id",
            "data.data.specialid",
            "data.special_id",
            "data.specialid",
            "special_id",
            "specialid",
        ],
    );
    if !discussion_id(&fallback) {
        fallback.clear();
    }
    if raw.iter().any(|item| !item.is_object()) {
        return Err(ApiError::InvalidResponse);
    }
    let items = raw
        .iter()
        .map(|item| {
            let mut special_id = text(
                item,
                &["special_child_id", "special_id", "childrenid", "specialid"],
            );
            if !discussion_id(&special_id) {
                special_id.clone_from(&fallback);
            }
            let mut tid = text(item, &["tid", "id", "comment_id"]);
            if !discussion_id(&tid) {
                tid.clear();
            }
            let mut author = text(
                item,
                &[
                    "user_name",
                    "username",
                    "nickname",
                    "user.nickname",
                    "userinfo.nickname",
                ],
            );
            if author.is_empty() {
                author = "音乐听众".into();
            }
            Comment {
                tid,
                special_id,
                author,
                content: text(item, &["content", "comment", "text"]),
                time: text(item, &["addtime", "create_time", "time"]),
                reply_count: text(item, &["reply_count", "reply_num", "children_count"])
                    .parse::<i32>()
                    .unwrap_or(0)
                    .max(0),
            }
        })
        .collect();
    let (total, estimated, has_more) = library_pagination(&page.layers, start, size, raw.len())?;
    let (categories, hot_words) = if include_filters {
        filters(json)
    } else {
        Default::default()
    };
    Ok(CommentPage {
        items,
        total,
        estimated,
        categories,
        hot_words,
        special_id: fallback,
        has_more,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn new_album_requests_are_public_and_the_region_stays_local() {
        assert!(!crate::session::Account::uses_session(NEW_ALBUMS));
        for region in ["chn", "eur", "jpn", "kor"] {
            assert_eq!(
                new_album_fields(region, 2, 30).unwrap(),
                json!({"apiver":20,"token":"","page":2,"pagesize":30,"withpriv":1})
            );
        }
        for invalid in ["", "CHN", " chn", "chn ", "all", "data.kor", "list", "0"] {
            assert_eq!(
                new_album_fields(invalid, 1, 30),
                Err(ApiError::InvalidInput)
            );
        }
    }

    #[test]
    fn new_album_regions_use_only_the_selected_array_in_each_supported_envelope() {
        let rows = json!({
            "chn":[{"albumid":1,"albumname":"甲"}],
            "eur":[{"album_id":"2","album_name":"乙","imgurl":"http://img.kgimg.com/f.jpg"}],
            "jpn":[{"AlbumID":3,"AlbumName":"丙"}],
            "kor":[{"id":"4","name":"丁"}],
            "list":[{"albumid":5,"albumname":"其他"}],
            "total_count":8
        });
        for data in [
            json!({"data":rows}),
            json!({"data":{"data":rows}}),
            json!({"result":rows}),
            rows,
        ] {
            for (region, id, name) in [
                ("chn", "1", "甲"),
                ("eur", "2", "乙"),
                ("jpn", "3", "丙"),
                ("kor", "4", "丁"),
            ] {
                let page = new_album_page(&data, region, 0, 30).unwrap();
                assert_eq!((page.total, page.estimated, page.raw_count), (8, false, 1));
                assert_eq!(page.items.len(), 1);
                assert_eq!(page.items[0].id, id);
                assert_eq!(page.items[0].title, name);
                if region == "eur" {
                    assert_eq!(page.items[0].cover, "https://img.kgimg.com/f.jpg");
                }
            }
        }
    }

    #[test]
    fn missing_or_invalid_album_regions_are_not_empty_pages_or_aliases() {
        let album = json!({"albumid":1,"albumname":"样本"});
        let empty = json!({"data":{"jpn":[],"chn":[album],"list":[album],"has_next":1}});
        for start in [0, 30] {
            let page = new_album_page(&empty, "jpn", start, 30).unwrap();
            assert!(page.items.is_empty());
            assert_eq!((page.raw_count, page.total), (0, start));
        }
        for bad in [
            json!({"data":{"chn":[album],"list":[album]}}),
            json!({"data":{"jpn":null,"albums":[album]}}),
            json!({"result":{"jpn":{"list":[album]}}}),
            json!({"data":[album]}),
            json!([album]),
            json!({"jpn":[{"albumid":"02","albumname":"无效"}]}),
            json!({"jpn":[{"albumid":"x","albumname":"无效"}]}),
            json!({"jpn":[{"albumid":1}]}),
        ] {
            assert!(matches!(
                new_album_page(&bad, "jpn", 0, 30),
                Err(ApiError::InvalidResponse)
            ));
        }
    }

    #[test]
    fn album_pagination_counts_only_unfiltered_rows_in_the_requested_region() {
        let data = json!({"data":{
            "chn":[],
            "kor":[{"id":4,"name":"丁"},{"id":0,"name":"无效"},{"id":6,"name":"己"}]
        }});
        let page = new_album_page(&data, "kor", 3, 3).unwrap();
        assert_eq!((page.total, page.estimated, page.raw_count), (7, true, 3));
        assert_eq!(page.items.len(), 2);
        assert_eq!(page.items[0].id, "4");
        assert_eq!(page.items[1].id, "6");
        let short = new_album_page(&data, "kor", 30, 30).unwrap();
        assert_eq!(
            (short.total, short.estimated, short.raw_count),
            (33, true, 3)
        );
    }

    #[test]
    fn search_default_is_the_first_usable_guest_hint() {
        assert!(!crate::session::Account::uses_session(SEARCH_DEFAULT));
        let (fields, body) = default_search_fields();
        assert_eq!(fields, json!({"clientver":12329}));
        assert_eq!(
            body,
            json!({
                "plat":0,"userid":0,"tags":"{}","vip_type":65530,"m_type":0,"own_ads":{},
                "ability":"3","sources":[],"bitmap":2,"mode":"normal"
            })
        );
        let data = json!({"message":"忽略","data":{"default_search":[
            {"show_word":" "},{"url":"https://example.invalid"},{"word":"//example.invalid"},
            {"keyword":"a\nb"},{"show_word":" 关键词 "},{"default_word":"次选"}
        ],"fallback":["备用"]}});
        assert_eq!(default_search_word(&data), "关键词");
        assert_eq!(
            default_search_word(&json!({"data":{"default":{"list":[
            {"search_word":"词","show_word":"标签"}]}}})),
            "词"
        );
        assert_eq!(
            default_search_word(&json!({"data":{"default":[
            {"keyword":"https://example.invalid"},{"word":"长".repeat(257)}
        ],"fallback":"备用"}})),
            "备用"
        );
        assert!(
            default_search_word(&json!({"data":{"ads":[{"word":"广告"}]},"message":"无"}))
                .is_empty()
        );
    }

    #[test]
    fn limit_and_deduplicate_hints_with_known_keys() {
        let data = json!({"data":{"hot":[{"keyword":" 甲 "},{"word":"甲"}],
            "MusicTip":{"RecordDatas":[{"HintInfo":"乙"}]}, "other":"忽略"}});
        assert_eq!(words(&data), vec!["甲", "乙"]);
        let many: Vec<_> = (0..50).map(|n| n.to_string()).collect();
        assert_eq!(words(&json!({"data":many})).len(), 20);
    }

    #[test]
    fn nested_categories_have_distinct_public_ids() {
        let data = json!({"data":[{"id":0,"name":"推荐","children":[
            {"tag_id":8,"tag_name":"乐器"},{"category_id":8,"category_name":"重复"}
        ]}]});
        let result = tags(&data);
        assert_eq!(result.len(), 1);
        assert_eq!(result[0].id, "8");
        let page = json!({"data":{"special_recommend":{"special_list":[{"global_collection_id":"abc","name":"示例"}]}}});
        assert_eq!(
            collections(&page, 0, 30, CollectionKind::Playlist)
                .unwrap()
                .items[0]
                .id,
            "abc"
        );
    }

    #[test]
    fn preserve_thread_and_prefer_child_partition() {
        let data = json!({"data":{"special_id":12,"comments":[
            {"tid":"2","special_child_id":23,"content":"甲","reply_count":"3"},
            {"comment_id":3,"comment":"乙","user":{"nickname":"听众"}}
        ]}});
        let result = comments(&data, 0, 30, true).unwrap();
        assert_eq!(result.items[0].special_id, "23");
        assert_eq!(result.items[0].reply_count, 3);
        assert_eq!(result.items[1].special_id, "12");
        assert_eq!(result.items[1].author, "听众");
        assert_eq!(result.items[1].tid, "3");
    }

    #[test]
    fn related_versions_keep_nested_recordings_badges_and_raw_order() {
        assert_eq!(
            related_fields("42", 2, 30).unwrap(),
            json!({
                "album_audio_id":42,"appid":1005,"area_code":1,"clientver":12329,
                "page":2,"pagesize":30,"show_input":1,"show_type":0,"sort":1,"type":0,"version":1
            })
        );
        assert!(!crate::session::Account::uses_session(AUDIO_RELATED));
        for bad in ["", "0", "012", "1/2", "+4", "NaN", "9007199254740992"] {
            assert_eq!(related_fields(bad, 1, 30), Err(ApiError::InvalidInput));
        }
        let first = json!({"base":{"album_audio_id":23,"songname":"试音 (现场版)","album_name":"样本"},
            "audio_info":{"hash":"ABC","timelength":123456},
            "album_info":{"cover":"//test.kgimg.com/cover.jpg"},"authors":[{"base":{"author_id":7,"author_name":"甲"}}],
            "copyright":{"privilege":10}});
        let second = json!({"album_audio_id":24,"songname":"试音 (伴奏)","hash":"DEF"});
        let page = related_page(
            &json!({"data":{"data":{"items":[first,second,first],"total_count":3}}}),
            0,
            30,
        )
        .unwrap();
        assert_eq!(page.total, 3);
        assert!(!page.estimated);
        assert_eq!(page.tracks[0], page.tracks[2]);
        assert_eq!(page.tracks[1].title, "试音 (伴奏)");
        let track = &page.tracks[0];
        assert_eq!(track.title, "试音 (现场版)");
        assert_eq!(track.hash, "abc");
        assert_eq!(track.album_audio_id, "23");
        assert_eq!(track.artist_credits[0].id, "7");
        assert_eq!(track.artist, "甲");
        assert_eq!(track.cover, "https://test.kgimg.com/cover.jpg");
        assert_eq!(track.duration_ms, 123456);
        assert_eq!(track.privilege, 10);
        assert!(track.vip);
        assert!(related_page(&json!({"data":{"list":[],"total":1}}), 0, 30).is_err());
        assert!(related_page(&json!({"data":{"list":[{"name":"无标识"}]}}), 0, 30).is_err());
    }

    #[test]
    fn song_album_and_public_playlist_discussions_use_distinct_service_fields() {
        let (song, all) = comment_fields("song", "42", "", "", 2, 30).unwrap();
        let (category, filtered) = comment_fields("song", "42", "12", "", 2, 30).unwrap();
        let (hot, word) = comment_fields("song", "42", "", " 现场 ", 2, 30).unwrap();
        let (album, record) = comment_fields("album", "123", "", "", 2, 30).unwrap();
        let (playlist, list) =
            comment_fields("playlist", "collection_public_10", "", "", 2, 30).unwrap();
        for route in [
            song,
            category,
            hot,
            album,
            playlist,
            "/mcomment/v1/hot_replylist",
        ] {
            assert!(!crate::session::Account::uses_session(route));
        }
        assert_eq!(song, "/mcomment/v1/cmtlist");
        assert_eq!(category, "/mcomment/v1/cmt_classify_list");
        assert_eq!(hot, "/mcomment/v1/get_hot_word");
        assert_eq!(album, "/m.comment.service/v1/cmtlist");
        assert_eq!(album, playlist);
        assert_eq!(all["ver"], 6);
        assert_eq!(filtered["page"], 2);
        assert!(filtered.get("p").is_none());
        assert_eq!(filtered["type_id"], "12");
        assert_eq!(word["hot_word"], "现场");
        assert_eq!(word["p"], 2);
        assert_eq!(all["mixsongid"], "42");
        assert_eq!(record["childrenid"], "123");
        assert_eq!(list["childrenid"], "collection_public_10");
        assert_eq!(list["tag"], 5);
        assert_ne!(record["code"], list["code"]);
        assert_ne!(record["code"], all["code"]);
        assert!(list.get("mixsongid").is_none());
        for (kind, id, cat, word) in [
            ("song", "42", "12", "现场"),
            ("album", "123", "1", ""),
            ("playlist", "collection_42", "", "词"),
            ("song", "0", "", ""),
            ("song", "42", "-1", ""),
            ("song", "42", "", "  "),
            ("song", "42", "", "词\n"),
            ("album", "a", "", ""),
            ("playlist", "null", "", ""),
            ("playlist", "../owner", "", ""),
            ("user", "45", "", ""),
        ] {
            assert_eq!(
                comment_fields(kind, id, cat, word, 1, 30),
                Err(ApiError::InvalidInput)
            );
        }
    }

    #[test]
    fn discovery_pagination_does_not_let_a_page_count_hide_the_outer_total() {
        let data =
            json!({"data":{"data":{"items":[{"hash":"sample"}],"count":1}},"total_count":25});
        let songs = related_page(&data, 0, 30).unwrap();
        assert_eq!((songs.total, songs.estimated), (25, false));
        let albums =
            json!({"result":{"chn":[{"albumid":"1","albumname":"示例"}],"count":1},"total":25});
        let page = new_album_page(&albums, "chn", 0, 30).unwrap();
        assert_eq!((page.total, page.estimated), (25, false));
        let replies = json!({"data":{"comments":[{"tid":"1"}],"count":1},"comments_num":25});
        let page = comments(&replies, 0, 30, false).unwrap();
        assert_eq!((page.total, page.estimated), (25, false));
    }

    #[test]
    fn filters_and_replies_preserve_partitions_and_comments_without_ids() {
        let fixture = json!({"data":{"classify_list":[{"children":[{"id":13,"label":"故事"},{"type_id":13,"type_name":"重复"}]}],
            "hot_word_list":[{"content":"现场"},"合唱",{"hot_word":"现场"},{"word":"  "}],
            "comments_num":3,"has_more":0,"special_id":"root",
            "comment_list":[{"tid":"thread","special_child_id":"child","special_id":"parent","content":"甲","reply_count":1},
                {"content":"乙","userid":88},{"content":"丙","tid":"null"}]}});
        let result = comments(&fixture, 0, 30, true).unwrap();
        assert_eq!(
            (result.total, result.estimated, result.has_more),
            (3, false, Some(false))
        );
        assert_eq!(result.categories.len(), 1);
        assert_eq!(result.categories[0].id, "13");
        assert_eq!(result.hot_words, ["现场", "合唱"]);
        assert_eq!(result.special_id, "root");
        assert_eq!(result.items.len(), 3);
        assert_eq!(result.items[0].special_id, "child");
        assert_eq!(result.items[1].special_id, "root");
        assert!(result.items[1].tid.is_empty() && result.items[2].tid.is_empty());
        let no_filters = comments(&fixture, 0, 30, false).unwrap();
        assert!(no_filters.categories.is_empty() && no_filters.hot_words.is_empty());
        let reply = comments(
            &json!({"data":{"replylist":[{"content":"回复","tid":"abc"}],"has_next":1}}),
            0,
            30,
            false,
        )
        .unwrap();
        assert_eq!(
            (reply.total, reply.estimated, reply.has_more),
            (2, true, Some(true))
        );
        let page = comments(&json!({"data":{"list":[{"tid":1},{"tid":2}]}}), 2, 2, false).unwrap();
        assert_eq!((page.total, page.estimated, page.has_more), (5, true, None));
        assert!(comments(&json!({"data":{"list":[],"has_more":true}}), 0, 30, false).is_err());
        assert!(comments(&json!({"data":{"list":[null]}}), 0, 30, false).is_err());
    }
}
