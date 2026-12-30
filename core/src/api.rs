use crate::{
    client::{CATALOGUE_GRANT, CLIENT_VERSION},
    lyric_language::{self, Timing},
    model::Result,
    normalize::{self, CollectionKind, RecordingDetail},
    ApiError, BkClient, CollectionInfo, CollectionPage, Lyrics, Playback, Track, TrackPage,
};
use serde_json::{json, Value};

pub(crate) const ARTIST_TRACKS: &str = "/openapi/kmr/v2/audio_group/author";
pub(crate) const ALBUM_TRACKS: &str = "/v1/album_audio/lite";
pub(crate) const PLAYLIST_TRACKS: &str = "/pubsongs/v2/get_other_list_file_nofilt";
pub(crate) const SEARCH_SONG: &str = "/v2/search/song";
pub(crate) const SEARCH_PLAYLIST: &str = "/v1/search/special";
pub(crate) const SEARCH_ARTIST: &str = "/v1/search/author";
pub(crate) const SEARCH_ALBUM: &str = "/v1/search/album";
pub(crate) const SEARCH_LYRIC: &str = "/v1/search/lyric";

pub(crate) fn page_start(page: i32, size: i32) -> Result<i32> {
    if !(1..=10000).contains(&page) || !(1..=100).contains(&size) {
        return Err(ApiError::InvalidInput);
    }
    Ok((page - 1) * size)
}

pub(crate) fn keyword(query: &str) -> Result<&str> {
    let query = query.trim();
    if query.is_empty() || query.chars().count() > 256 {
        return Err(ApiError::InvalidInput);
    }
    Ok(query)
}

pub(crate) fn validate_hash(hash: &str) -> Result<()> {
    if hash.len() == 32 && hash.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Ok(());
    }
    Err(ApiError::InvalidInput)
}

pub(crate) fn numeric_id(id: &str) -> Result<u64> {
    if id.is_empty() {
        return Ok(0);
    }
    id.parse().map_err(|_| ApiError::InvalidInput)
}

/// Match positive integer identifiers accepted by the desktop client, without lossy coercion.
pub(crate) fn safe_id(value: &str) -> Result<u64> {
    if !value.is_empty() && value.bytes().all(|b| b.is_ascii_digit()) {
        if let Ok(id @ 1..=9_007_199_254_740_991) = value.parse::<u64>() {
            return Ok(id);
        }
    }
    Err(ApiError::InvalidInput)
}

/// Keep string comparisons and the numeric wire identity identical for all mutations.
pub(crate) fn write_id(value: &str) -> Result<u64> {
    if value.starts_with('0') {
        return Err(ApiError::InvalidInput);
    }
    safe_id(value)
}

/// A failed metadata lookup does not authorize or replace the original hash. Only a subsequent
/// ordinary playback grant can allow listening. Stop on an explicit challenge or rate limit.
fn playback_ids(hash: &str, album: u64, detail: Result<Track>) -> Result<(u64, u64)> {
    match detail {
        Ok(item) if item.hash.eq_ignore_ascii_case(hash) => {
            let returned_album = numeric_id(&item.album_id).unwrap_or(0);
            if album != 0 && returned_album != 0 && album != returned_album {
                // One recording may be published on more than one album. Never pair the
                // original album with a catalogue ID issued for a different release.
                return Ok((0, album));
            }
            let id = numeric_id(&item.album_audio_id).unwrap_or(0);
            let album = if album == 0 { returned_album } else { album };
            Ok((id, album))
        }
        Ok(_)
        | Err(
            ApiError::Network
            | ApiError::Timeout
            | ApiError::InvalidResponse
            | ApiError::Unconfigured,
        ) => Ok((0, album)),
        Err(error) => Err(error),
    }
}

/// Ask for the provider's recommended version. Never send display labels or filenames.
fn lyric_query(hash: &str, id: u64) -> Result<Value> {
    validate_hash(hash)?;
    Ok(json!({
        "album_audio_id":id, "appid":1005, "clientver":CLIENT_VERSION, "duration":0,
        "hash":hash, "keyword":"", "lrctxt":1, "man":"no"
    }))
}

/// Manual searches often tie on every visible field and omit recording IDs. Check the
/// recommendation first, then try the full list only after a successful search with no match.
/// Only two successful searches can yield None. Preserve service rejections even if the
/// transport also maps one to NoLyrics.
async fn find_lyric<F: std::future::Future<Output = Result<Value>>>(
    track: &Track,
    id: u64,
    mut search: impl FnMut(Value) -> F,
) -> Result<Option<(String, String, bool)>> {
    let mut query = lyric_query(&track.hash, id)?;
    for manual in ["no", "yes"] {
        query["man"] = manual.into();
        let response = search(query.clone()).await?;
        let selected = if manual == "no" {
            normalize::lyric_recommendation(&response, track)
        } else {
            normalize::lyric_candidate(&response, track)
        };
        match selected {
            Err(ApiError::NoLyrics) => continue,
            result => return result.map(Some),
        }
    }
    Ok(None)
}

/// A readable line-timed document remains usable if the optional LRC request
/// does not improve it. Only an empty LRC with no usable first document is
/// eligible for an instrumental lookup.
async fn download_lyric<F: std::future::Future<Output = Result<Value>>>(
    version: &str,
    exact_match: bool,
    mut request: impl FnMut(&'static str) -> F,
) -> Result<Option<Lyrics>> {
    let response = request("krc").await?;
    check_lyric_status(&response)?;
    let first = match lyric_body(&response, version, "krc") {
        Ok((lrc, Timing::Krc | Timing::Word)) => {
            return Ok(Some(Lyrics {
                id: version.to_owned(),
                lrc,
                exact_match,
            }));
        }
        Ok((lrc, Timing::Line)) => Some(lrc),
        Ok((_, Timing::None)) | Err(ApiError::NoLyrics | ApiError::InvalidResponse) => None,
        Err(error) => return Err(error),
    };
    let fallback = request("lrc").await;
    if let Some(original) = first {
        let lrc = match fallback {
            Ok(response) => {
                check_lyric_status(&response)?;
                match lyric_body(&response, version, "lrc") {
                    Ok((mut text, Timing::Krc | Timing::Word | Timing::Line)) => {
                        lyric_language::supplement(&original, &mut text);
                        text
                    }
                    Ok((_, Timing::None)) | Err(ApiError::NoLyrics | ApiError::InvalidResponse) => {
                        original
                    }
                    Err(error) => return Err(error),
                }
            }
            Err(ApiError::NoLyrics | ApiError::Timeout | ApiError::Network) => original,
            Err(error) => return Err(error),
        };
        return Ok(Some(Lyrics {
            id: version.to_owned(),
            lrc,
            exact_match,
        }));
    }
    match timed_document(&fallback?, version.to_owned(), "lrc", exact_match) {
        Ok(document) => Ok(Some(document)),
        Err(ApiError::NoLyrics) => Ok(None),
        Err(error) => Err(error),
    }
}

#[cfg(test)]
fn lyric_document(result: &Value, id: String) -> Result<Lyrics> {
    timed_document(result, id, "lrc", false)
}

/// HTTP and service error codes have already been handled by the client. Do not
/// treat a contradictory status inside a successful envelope as a format miss.
fn check_lyric_status(result: &Value) -> Result<()> {
    for layer in [result, &result["data"]] {
        if (!layer["status"].is_null()
            && !matches!(normalize::number(&layer["status"]), Some(1 | 200)))
            || (!layer["code"].is_null()
                && !matches!(normalize::number(&layer["code"]), Some(0 | 1 | 200)))
            || (!layer["success"].is_null()
                && layer["success"] != true
                && normalize::number(&layer["success"]) != Some(1))
        {
            return Err(ApiError::InvalidResponse);
        }
    }
    Ok(())
}

fn check_lyric_version(result: &Value, id: &str, format: &str) -> Result<()> {
    if result.get("id").is_some() && normalize::text(result, &["id"]) != id {
        return Err(ApiError::InvalidResponse);
    }
    for (field, expected) in [("fmt", format), ("charset", "utf8")] {
        if let Some(value) = result.get(field) {
            let value = value.as_str().ok_or(ApiError::InvalidResponse)?;
            let supported = value.eq_ignore_ascii_case(expected)
                || (field == "charset" && value.eq_ignore_ascii_case("utf-8"));
            if !supported {
                return Err(ApiError::InvalidResponse);
            }
        }
    }
    Ok(())
}

/// Prefer the desktop's plain display field at equal timing quality. An invalid
/// optional field must not mask a usable document. Only the original root content
/// path can still carry legacy Base64 text that has no synchronized rows.
fn lyric_body(result: &Value, id: &str, format: &str) -> Result<(String, Timing)> {
    check_lyric_version(result, id, format)?;
    let data = &result["data"];
    let mut best = None;
    let mut empty = false;
    for (layer, key, nested) in [
        (result, "decodeContent", false),
        (result, "content", false),
        (data, "content", true),
    ] {
        let Some(value) = layer[key].as_str() else {
            continue;
        };
        if nested && check_lyric_version(layer, id, format).is_err() {
            continue;
        }
        let packed = format == "krc"
            && (layer["contenttype"].is_null()
                || normalize::number(&layer["contenttype"]) == Some(0));
        let Some((text, timing)) = lyric_language::document(value, key == "decodeContent", packed)
        else {
            continue;
        };
        if text.trim_start_matches('\u{feff}').trim().is_empty() {
            empty = true;
            continue;
        }
        if nested && timing == Timing::None {
            continue;
        }
        if best
            .as_ref()
            .is_none_or(|(_, quality, _)| timing > *quality)
        {
            best = Some((text, timing, nested));
        }
        if timing == Timing::Krc {
            break;
        }
    }
    let (mut text, timing, nested) = best.ok_or(if empty {
        ApiError::NoLyrics
    } else {
        ApiError::InvalidResponse
    })?;
    if nested {
        lyric_language::append(&mut text, &data["language"]);
    }
    lyric_language::append(&mut text, &result["language"]);
    Ok((text, timing))
}

fn timed_document(result: &Value, id: String, format: &str, exact_match: bool) -> Result<Lyrics> {
    check_lyric_status(result)?;
    let (lrc, timing) = lyric_body(result, &id, format)?;
    if format == "krc" && timing < Timing::Word {
        return Err(ApiError::NoLyrics);
    }
    Ok(Lyrics {
        id,
        lrc,
        exact_match,
    })
}

/// The public multi-artist endpoint selects popularity (1) or release order (2)
/// before paging. Sorting one returned page locally would lose newer recordings.
fn artist_track_fields(id: u64, page: i32, size: i32, hot: bool) -> Result<(i32, Value)> {
    let start = page_start(page, size)?;
    if id == 0 {
        return Err(ApiError::InvalidInput);
    }
    Ok((
        start,
        json!({
            "author_id":id, "area_code":"all", "sort":if hot {1} else {2},
            "page":page, "pagesize":size, "replace_api_version":1, "mvdata_need":1,
            "show_audio_honor":1, "show_audio_tag":1, "replace_need":1
        }),
    ))
}

impl BkClient {
    async fn artist_tracks(&self, id: u64, page: i32, size: i32, hot: bool) -> Result<TrackPage> {
        let (start, fields) = artist_track_fields(id, page, size, hot)?;
        let data = self.call(ARTIST_TRACKS, None, fields, None).await?;
        normalize::public_track_page(&data, start, size, false)
    }

    /// Fill a missing hash from the catalogue ID, never by a title or a recording audio_id.
    pub(crate) async fn catalogue_track(&self, id: u64, album: u64) -> Result<Track> {
        Ok(self.recording_detail(id, album).await?.track)
    }

    async fn recording_detail(&self, id: u64, album: u64) -> Result<RecordingDetail> {
        // Base proves the catalogue identity. Only audio_info contains the recording hash.
        let result = self.public_audio(&[id], "base,audio_info").await?;
        normalize::detail(&result, id, album)
    }

    /// Reuse the initial ID lookup or make one public metadata request after a lyric miss.
    /// An unavailable detail leaves the original result intact. Respect service restrictions.
    async fn lyric_absence(&self, track: &Track, id: u64, known: Option<bool>) -> ApiError {
        let instrumental = match known {
            Some(value) => value,
            None => {
                let Ok(album) = numeric_id(&track.album_id) else {
                    return ApiError::NoLyrics;
                };
                let detail = if id == 0 {
                    self.hash_detail(&track.hash).await
                } else {
                    self.recording_detail(id, album).await
                };
                match detail {
                    Ok(record) => record.confirms_instrumental(&track.hash, album),
                    Err(
                        ApiError::Network
                        | ApiError::Timeout
                        | ApiError::InvalidResponse
                        | ApiError::Unconfigured,
                    ) => false,
                    Err(error) => return error,
                }
            }
        };
        if instrumental {
            ApiError::Instrumental
        } else {
            ApiError::NoLyrics
        }
    }

    /// Resolve the same recording and permissions in both modes. Metadata lookups stay
    /// on the original pool even when the caller requested a fresh grant connection.
    async fn resolve_catalogue(
        &self,
        track: Track,
        quality: &str,
        fresh: bool,
    ) -> Result<Playback> {
        if track.unavailable {
            return Err(ApiError::Denied);
        }
        let quality = match quality {
            "320" | "flac" | "high" => quality,
            _ => "128",
        };
        let mut hash = track.hash.to_ascii_lowercase();
        let mut id = numeric_id(&track.album_audio_id)?;
        let mut album = numeric_id(&track.album_id)?;
        // An unavailable grant must not trigger another metadata lookup for this
        // recording. The actual grant rechecks after any asynchronous resolution.
        if hash.is_empty() && id != 0 {
            self.check_cooldown(CATALOGUE_GRANT)?;
            let detail = self.catalogue_track(id, album).await?;
            hash = detail.hash;
            if album == 0 {
                album = numeric_id(&detail.album_id)?;
            }
        }
        validate_hash(&hash)?;
        if id == 0 {
            self.check_cooldown(CATALOGUE_GRANT)?;
            (id, album) = playback_ids(&hash, album, self.audio(hash.clone()).await)?;
        }
        let http = if fresh {
            Some(crate::client::playback_http().ok_or(ApiError::Network)?)
        } else {
            None
        };
        let json = self
            .call_with_http(
                CATALOGUE_GRANT,
                Some("trackercdn.kugou.com"),
                json!({
                    "album_id":album, "area_code":1, "hash":hash, "ssa_flag":"is_fromtrack",
                    "version":11430, "page_id":151369488, "quality":quality, "album_audio_id":id,
                    "behavior":"play", "pid":2, "cmd":26, "pidversion":3001, "IsFreePart":0,
                    "ppage_id":"463467626,350369493,788954147", "cdnBackup":1, "module":"",
                    "clientver":11430
                }),
                None,
                http.as_ref(),
            )
            .await?;
        normalize::playback(&json)
    }

    /// The non-song search variants share paging and transport but have different result identities.
    async fn search_group(
        &self,
        path: &'static str,
        query: &str,
        page: i32,
        size: i32,
    ) -> Result<Value> {
        self.call(
            path,
            Some("complexsearch.kugou.com"),
            json!({
                "keyword":keyword(query)?, "page":page, "pagesize":size, "platform":"AndroidFilter",
                "albumhide":0,"iscorrection":1,"nocollect":0
            }),
            None,
        )
        .await
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl BkClient {
    /// Search the catalogue by keyword. Search pages retain upstream ordering and duplicates.
    pub async fn search(&self, query: String, page: i32, size: i32) -> Result<TrackPage> {
        let start = page_start(page, size)?;
        let query = keyword(&query)?;
        let json = self
            .call(
                SEARCH_SONG,
                Some("complexsearch.kugou.com"),
                json!({
                    "keyword": query, "page":page, "pagesize":size, "platform":"AndroidFilter",
                    "iscorrection":1, "privilegefilter":0, "area_code":1, "dopicfull":1
                }),
                None,
            )
            .await?;
        normalize::search_tracks(&json, start, size)
    }

    /// A public playlist must supply a global collection ID, never the owner's private list ID.
    pub async fn search_playlists(
        &self,
        query: String,
        page: i32,
        size: i32,
    ) -> Result<CollectionPage> {
        let start = page_start(page, size)?;
        let json = self
            .search_group(SEARCH_PLAYLIST, &query, page, size)
            .await?;
        normalize::search_collections(&json, start, size, CollectionKind::Playlist)
    }

    /// Resolve search results to artist IDs, never to listener account IDs.
    pub async fn search_artists(
        &self,
        query: String,
        page: i32,
        size: i32,
    ) -> Result<CollectionPage> {
        let start = page_start(page, size)?;
        let json = self.search_group(SEARCH_ARTIST, &query, page, size).await?;
        normalize::search_collections(&json, start, size, CollectionKind::Artist)
    }

    /// Search album records without embedding their full track lists in each result.
    pub async fn search_albums(
        &self,
        query: String,
        page: i32,
        size: i32,
    ) -> Result<CollectionPage> {
        let start = page_start(page, size)?;
        let query = keyword(&query)?;
        let json = self
            .call(
                SEARCH_ALBUM,
                Some("complexsearch.kugou.com"),
                json!({
                    "keyword":query,"page":page,"pagesize":size,"platform":"AndroidFilter",
                    "iscorrection":1,"category":"1","sorttype":0,"searchsong":0
                }),
                None,
            )
            .await?;
        normalize::search_collections(&json, start, size, CollectionKind::Album)
    }

    /// Use only the match returned by the search service. Never attach it to a queue track.
    pub async fn search_lyrics(&self, query: String, page: i32, size: i32) -> Result<TrackPage> {
        let start = page_start(page, size)?;
        let json = self.search_group(SEARCH_LYRIC, &query, page, size).await?;
        normalize::lyric_matches(&json, start, size)
    }

    /// Fetch the multi-artist hot-track endpoint with one-based pagination.
    pub async fn artist(&self, id: String, page: i32, size: i32) -> Result<TrackPage> {
        self.artist_tracks(numeric_id(&id)?, page, size, true).await
    }

    /// Public singles in upstream release order, separate from the existing popular list.
    pub async fn artist_singles(&self, id: String, page: i32, size: i32) -> Result<TrackPage> {
        self.artist_tracks(safe_id(&id)?, page, size, false).await
    }

    /// Verify the requested album before filling missing release IDs for its tracks.
    pub async fn album(&self, id: String, page: i32, size: i32) -> Result<TrackPage> {
        let start = page_start(page, size)?;
        let album = safe_id(&id)?;
        let json = self
            .call(
                ALBUM_TRACKS,
                Some("openapi.kugou.com"),
                json!({}),
                Some(json!({
                    "album_id":id,"page":page,"pagesize":size,"is_buy":""
                })),
            )
            .await?;
        normalize::album_page(&json, album, start, size)
    }

    /// List the public charts, excluding preview snippets from the playable catalogue.
    pub async fn ranks(&self) -> Result<Vec<CollectionInfo>> {
        let json = self
            .call(
                "/ocean/v6/rank/list",
                None,
                json!({
                    "plat":2, "withsong":1, "parentid":0
                }),
                None,
            )
            .await?;
        Ok(normalize::collections(&json, 0, i32::MAX, CollectionKind::Rank)?.items)
    }

    /// The rank metadata endpoint is not a source of playable tracks.
    pub async fn rank(&self, id: String, page: i32, size: i32) -> Result<TrackPage> {
        self.load_rank(&id, 0, page, size).await
    }

    /// Public collection pagination uses zero-based offsets, unlike search and rank pages.
    pub async fn playlist(&self, id: String, page: i32, size: i32) -> Result<TrackPage> {
        let start = page_start(page, size)?;
        if !normalize::valid_collection_id(&id) {
            return Err(ApiError::InvalidInput);
        }
        let json = self.call(PLAYLIST_TRACKS, None, json!({
            "area_code":1, "begin_idx":start, "plat":1, "type":1, "mode":1, "personal_switch":1,
            "extend_fields":"abtags,hot_cmt,popularization", "pagesize":size, "global_collection_id":id
        }), None).await?;
        normalize::playlist_page(&json, &id, start, size)
    }

    /// Request a grant for exactly the chosen recording. Never request a preview as fallback.
    pub async fn resolve(&self, track: Track, quality: String) -> Result<Playback> {
        self.resolve_catalogue(track, &quality, false).await
    }

    /// One explicit recovery attempt on a fresh connection. The playback service
    /// decides when a retry is allowed and owns the retry budget.
    pub async fn resolve_fresh(&self, track: Track, quality: String) -> Result<Playback> {
        self.resolve_catalogue(track, &quality, true).await
    }

    /// Select the closest identified version, keeping the access key inside this request.
    pub async fn lyrics(&self, track: Track) -> Result<Lyrics> {
        if track.unavailable {
            return Err(ApiError::Denied);
        }
        let mut track = track;
        let id = match track.album_audio_id.as_str() {
            "" | "0" => 0,
            value => write_id(value)?,
        };
        // The public search requires a hash or keyword. For ID-only rows look up the
        // verified catalogue recording once instead of searching by a possibly private name.
        let mut known_instrumental = None;
        if track.hash.is_empty() && id != 0 {
            let detail = self
                .recording_detail(id, numeric_id(&track.album_id)?)
                .await?;
            known_instrumental = Some(detail.instrumental);
            let item = detail.track;
            track.hash = item.hash;
            if track.duration_ms <= 0 {
                track.duration_ms = item.duration_ms;
            }
        }
        let candidate = find_lyric(&track, id, |query| {
            self.call("/v1/search", None, query, None)
        })
        .await?;
        let Some((version, key, exact_match)) = candidate else {
            return Err(self.lyric_absence(&track, id, known_instrumental).await);
        };
        let request = |format: &str| {
            self.call("/download", None, json!({
                "ver":1, "client":"android", "id":version, "accesskey":key, "fmt":format, "charset":"utf8"
            }), None)
        };
        match download_lyric(&version, exact_match, request).await? {
            Some(document) => Ok(document),
            None => Err(self.lyric_absence(&track, id, known_instrumental).await),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use base64::{engine::general_purpose::STANDARD, Engine};

    #[test]
    fn pagination_and_query_boundaries() {
        assert_eq!(page_start(10, 100), Ok(900));
        assert_eq!(page_start(0, 1), Err(ApiError::InvalidInput));
        assert_eq!(page_start(i32::MAX, i32::MAX), Err(ApiError::InvalidInput));
        assert_eq!(keyword("　 "), Err(ApiError::InvalidInput));
        assert_eq!(keyword("  你好 & 🎵 "), Ok("你好 & 🎵"));
    }

    #[test]
    fn public_artist_sorts_differ_only_by_server_order_and_never_take_a_session() {
        assert!(!crate::session::Account::uses_session(ARTIST_TRACKS));
        let (hot_start, hot) = artist_track_fields(24, 3, 30, true).unwrap();
        let (latest_start, latest) = artist_track_fields(24, 3, 30, false).unwrap();
        assert_eq!((hot_start, latest_start), (60, 60));
        let mut expected = json!({
            "author_id":24, "area_code":"all", "sort":1, "page":3, "pagesize":30,
            "replace_api_version":1, "mvdata_need":1, "show_audio_honor":1,
            "show_audio_tag":1, "replace_need":1
        });
        assert_eq!(hot, expected);
        expected["sort"] = json!(2);
        assert_eq!(latest, expected);
        assert!(artist_track_fields(1, 10_000, 100, false).is_ok());
        for (id, page, size) in [(0, 1, 30), (1, 0, 30), (1, 10_001, 30), (1, 1, 101)] {
            assert_eq!(
                artist_track_fields(id, page, size, false),
                Err(ApiError::InvalidInput)
            );
        }
    }

    #[test]
    fn artist_singles_preserve_release_order_collaborators_and_recording_identity() {
        let rows = json!([
            {"base":{"album_audio_id":19,"audio_name":"样本（现场）","album_id":5},
                "audio_info":{"hash":"ABC","timelength":67000},
                "authors":[{"author_id":9,"author_name":"甲"},{"author_id":24,"author_name":"乙"}]},
            {"base":{"album_audio_id":18,"audio_name":"样本","album_id":4}}
        ]);
        let data = json!({"data":{"songs":rows,"total":4}});
        let page = normalize::public_track_page(&data, 2, 2, false).unwrap();
        assert_eq!((page.total, page.estimated), (4, false));
        assert_eq!(page.tracks[0].album_audio_id, "19");
        assert_eq!(page.tracks[0].artist_credits[1].id, "24");
        assert_eq!(page.tracks[0].title, "样本（现场）");
        assert_eq!(page.tracks[0].hash, "abc");
        assert_eq!(page.tracks[1].album_audio_id, "18");
        assert_eq!(page.tracks[1].album_id, "4");
        let inferred = normalize::public_track_page(&json!({"data":rows}), 2, 2, false).unwrap();
        assert_eq!((inferred.total, inferred.estimated), (5, true));
        let empty = normalize::public_track_page(&json!({"data":[]}), 4, 2, false).unwrap();
        assert_eq!((empty.total, empty.estimated), (4, true));
        for invalid in [json!({"data":{}}), json!({"data":[{"author_id":24}]})] {
            assert!(matches!(
                normalize::public_track_page(&invalid, 0, 2, false),
                Err(ApiError::InvalidResponse)
            ));
        }
    }

    #[test]
    fn lyric_search_uses_only_the_public_recording_and_no_keyword() {
        let hash = "a".repeat(32);
        let query = lyric_query(&hash, 42).unwrap();
        assert_eq!(
            query,
            json!({
                "album_audio_id":42, "appid":1005, "clientver":CLIENT_VERSION, "duration":0,
                "hash":hash, "keyword":"", "lrctxt":1, "man":"no"
            })
        );
        assert_eq!(lyric_query("", 42), Err(ApiError::InvalidInput));
        assert_eq!(lyric_query("file:///local", 0), Err(ApiError::InvalidInput));
    }

    #[test]
    fn sole_lyric_recommendation_may_report_an_unrelated_duration() {
        use std::future::ready;
        let runtime = tokio::runtime::Builder::new_current_thread()
            .build()
            .unwrap();
        let song = normalize::track(&json!({
            "hash":"a".repeat(32), "album_audio_id":42, "title":"样本", "artist":"甲", "timelen":296000
        })).unwrap();
        let item = json!({"id":7,"accesskey":"mock","song":"样本","singer":"甲","duration":47000});
        let page = json!({"candidates":[item]});
        let result = runtime.block_on(find_lyric(&song, 42, |query| {
            assert_eq!(query["man"], "no");
            ready(Ok(page.clone()))
        }));
        let (id, _, exact) = result.unwrap().unwrap();
        assert_eq!(id, "7");
        assert!(!exact);
        assert_eq!(
            normalize::lyric_candidate(&page, &song),
            Err(ApiError::NoLyrics)
        );

        for (field, value) in [
            ("song", json!("样本 (Live)")),
            ("singer", json!("甲、乙")),
            ("singer", json!("")),
            ("hash", json!("b".repeat(32))),
            ("album_audio_id", json!(43)),
            ("duration_ms", json!(47000)),
            ("timelen", json!(47000)),
            ("timelength", json!(47000)),
        ] {
            let mut changed = page.clone();
            changed["candidates"][0][field] = value;
            assert_eq!(
                normalize::lyric_recommendation(&changed, &song),
                Err(ApiError::NoLyrics)
            );
        }
        let mut second = item.clone();
        second["id"] = 8.into();
        let multiple = json!({"candidates":[item,second]});
        assert_eq!(
            normalize::lyric_recommendation(&multiple, &song),
            Err(ApiError::NoLyrics)
        );
    }

    #[test]
    fn lyric_recommendation_is_checked_before_manual_alternatives() {
        use std::future::ready;
        let runtime = tokio::runtime::Builder::new_current_thread()
            .build()
            .unwrap();
        let song = normalize::track(&json!({
            "hash":"a".repeat(32), "album_audio_id":42, "title":"样本", "artist":"甲", "timelen":31000
        })).unwrap();
        let item = json!({"song":"样本","singer":"甲","duration":31000,"id":7,"accesskey":"mock"});
        let mut other = item.clone();
        other["id"] = 8.into();
        let tied = json!({"candidates":[other,item]});
        assert_eq!(
            normalize::lyric_candidate(&tied, &song),
            Err(ApiError::NoLyrics)
        );

        let result = runtime.block_on(find_lyric(&song, 42, |query| {
            assert_eq!(query["man"], "no");
            ready(Ok(json!({"candidates":[item]})))
        }));
        assert_eq!(result.unwrap().unwrap().0, "7");

        let mut calls = Vec::new();
        let result = runtime.block_on(find_lyric(&song, 42, |query| {
            calls.push(query.clone());
            ready(Ok(if query["man"] == "no" {
                json!({"candidates":[{"song":"样本 (Live)","singer":"甲","id":9,"accesskey":"mock"}]})
            } else {
                json!({"candidates":[item]})
            }))
        }));
        let first = lyric_query(&song.hash, 42).unwrap();
        let mut second = first.clone();
        second["man"] = "yes".into();
        assert_eq!(calls, [first, second]);
        assert_eq!(result.unwrap().unwrap().0, "7");

        // The same NoLyrics error from the service itself must not trigger another request.
        let result = runtime.block_on(find_lyric(&song, 42, |query| {
            assert_eq!(query["man"], "no");
            ready(Err(ApiError::NoLyrics))
        }));
        assert_eq!(result, Err(ApiError::NoLyrics));

        let miss = runtime.block_on(find_lyric(&song, 42, |query| {
            ready(Ok(if query["man"] == "no" {
                json!({"candidates":[{"song":"另一首","singer":"乙","id":10,"accesskey":"mock"}]})
            } else {
                json!({"candidates":[]})
            }))
        }));
        assert_eq!(miss, Ok(None));
        for error in [ApiError::NoLyrics, ApiError::Timeout, ApiError::Denied] {
            let mut failure = Some(error);
            let result = runtime.block_on(find_lyric(&song, 42, |query| {
                ready(if query["man"] == "no" {
                    Ok(json!({"candidates":[]}))
                } else {
                    Err(failure.take().unwrap())
                })
            }));
            assert!(failure.is_none());
            assert!(result.is_err());
        }
    }

    #[test]
    fn lyric_download_stops_on_service_errors_before_format_fallback() {
        let runtime = tokio::runtime::Builder::new_current_thread()
            .build()
            .unwrap();
        for (response, expected) in [
            (
                json!({"status":200,"errcode":200,"error_code":403}),
                ApiError::NoLyrics,
            ),
            (json!({"errcode":200}), ApiError::InvalidResponse),
        ] {
            let mut calls = Vec::new();
            let result = runtime.block_on(download_lyric("7", true, |format| {
                calls.push(format);
                std::future::ready(
                    crate::client::validate_response(&response, "/download", None)
                        .map(|()| response.clone()),
                )
            }));
            assert_eq!(calls, ["krc"]);
            assert_eq!(result.err(), Some(expected));
        }
    }

    #[test]
    fn lyric_download_falls_back_only_for_unusable_krc_and_distinguishes_empty_lrc() {
        let runtime = tokio::runtime::Builder::new_current_thread()
            .build()
            .unwrap();
        let read = |krc: &str, lrc: Result<Value>, expected: &[&str]| {
            let mut calls = Vec::new();
            let mut fallback = Some(lrc);
            let result = runtime.block_on(download_lyric("7", true, |format| {
                calls.push(format);
                std::future::ready(match format {
                    "krc" => Ok(json!({"id":7,"fmt":"krc","content":STANDARD.encode(krc)})),
                    "lrc" => fallback.take().unwrap(),
                    _ => panic!("unexpected format"),
                })
            }));
            assert_eq!(calls, expected);
            result
        };
        let timed = "[10,50]<0,32,0>mock";
        let doc = read(timed, Err(ApiError::Denied), &["krc"])
            .unwrap()
            .unwrap();
        assert_eq!(doc.lrc, timed);
        let both = &["krc", "lrc"];
        let lrc = |s: &str| Ok(json!({"id":7,"fmt":"lrc","content":STANDARD.encode(s)}));
        for unusable in ["krc1binary", "[10,50]plain"] {
            let doc = read(unusable, lrc("[00:01]sample"), both).unwrap().unwrap();
            assert_eq!(doc.id, "7");
            assert_eq!(doc.lrc, "[00:01]sample");
            assert!(doc.exact_match);
        }
        assert!(read("", lrc(""), both).unwrap().is_none());
        let original =
            "[1000,800]Box\n[language:{\"content\":[{\"type\":1,\"lyricContent\":[[\"纸盒\"]]}]}]";
        for unavailable in [
            lrc(""),
            lrc("no timed rows"),
            Ok(json!({"id":8,"fmt":"lrc","content":"[00:01]Other"})),
            Err(ApiError::NoLyrics),
            Err(ApiError::Network),
            Err(ApiError::Timeout),
        ] {
            let doc = read(original, unavailable, both).unwrap().unwrap();
            assert_eq!(doc.lrc, original);
            assert_eq!(doc.id, "7");
        }
        assert!(matches!(
            read(original, Err(ApiError::Denied), both),
            Err(ApiError::Denied)
        ));
        assert!(matches!(
            read("", Err(ApiError::NoLyrics), both),
            Err(ApiError::NoLyrics)
        ));
    }

    #[test]
    fn desktop_plain_fields_retain_word_times_and_annotations_without_an_lrc_request() {
        let runtime = tokio::runtime::Builder::new_current_thread()
            .build()
            .unwrap();
        let sample = "\u{feff}[00:01.10]<00:01.1>ID<00:01:25> A<00:02>";
        let tag = json!({"content":[{"type":1,"lyricContent":[["编号甲"]]}]});
        let expected = format!("{sample}\n[language:{}]", STANDARD.encode(tag.to_string()));
        for body in [
            json!({"id":7, "decodeContent":sample, "content":"[00:01]alt<00:02>", "language":tag}),
            json!({"fmt":"krc", "content":sample, "language":tag}),
            json!({"content":STANDARD.encode(sample), "language":tag}),
            json!({"status":200, "content":"", "language":tag, "data":{"id":"7","content":sample}}),
            json!({"id":"7", "decodeContent":"not timed", "data":{"id":7,"fmt":"krc",
                "charset":"utf-8","content":STANDARD.encode(sample),"language":tag}}),
        ] {
            let mut calls = Vec::new();
            let result = runtime.block_on(download_lyric("7", true, |format| {
                calls.push(format);
                std::future::ready(Ok(body.clone()))
            }));
            assert_eq!(calls, ["krc"]);
            let doc = result.unwrap().unwrap();
            assert_eq!(doc.id, "7");
            assert!(doc.exact_match);
            assert_eq!(doc.lrc, expected);
        }
    }

    #[test]
    fn desktop_krc_container_uses_only_the_verified_krc_response() {
        // Same synthetic fixture as LyricWordClockDeviceTest. An unconfigured build
        // must still attempt the same-version LRC, not expose binary data to Kotlin.
        let sample = "a3JjMTjb6rkReV8JfIcDGf5ai4zKcVVFbuJFcWIGuZj/577YcJNQxy1GxvblBuMc+uVb2Tt5BKTNr0cq3bsdILreY2Q0S43pk2t5Rz4UIsA=";
        let text = "[offset:100]\r\n[1200,3600]<50,81,0>AB<982,1750>甲乙<3290,110,0>末";
        let runtime = tokio::runtime::Builder::new_current_thread()
            .build()
            .unwrap();
        for (id, kind) in [(7, 0), (7, 1), (8, 0)] {
            let mut calls = Vec::new();
            let doc = runtime
                .block_on(download_lyric("7", true, |format| {
                    calls.push(format);
                    std::future::ready(Ok(if format == "krc" {
                        json!({"id":id, "fmt":"krc", "contenttype":kind, "content":sample})
                    } else {
                        json!({"id":7, "fmt":"lrc", "content":"[00:01]AB甲乙末"})
                    }))
                }))
                .unwrap()
                .unwrap();
            if option_env!("BK_KRC_TABLE").is_some() && id == 7 && kind == 0 {
                assert_eq!(doc.lrc, text);
                assert_eq!(calls, ["krc"]);
            } else {
                assert_eq!(doc.lrc, "[00:01]AB甲乙末");
                assert_eq!(calls, ["krc", "lrc"]);
            }
        }
    }

    #[test]
    fn krc_tokens_take_priority_over_enhanced_lrc_only_within_the_verified_version() {
        let enhanced = "[00:01.10]<00:01.1>AB<00:02>";
        let precise = "[1100,900]<30,100>AB";
        for id in [7, 8] {
            let raw = json!({"id":7, "decodeContent":enhanced, "data":{"id":id, "content":STANDARD.encode(precise)}});
            let doc = timed_document(&raw, "7".into(), "krc", true).unwrap();
            assert_eq!(doc.lrc, if id == 7 { precise } else { enhanced });
        }
    }

    #[test]
    fn optional_plain_text_never_masks_valid_content_or_changes_its_version() {
        let words = "[1000,300]<0,210,0>甲<210,90>乙";
        for bad in [
            "notice",
            "notice [00:01]example",
            "[00:70]bad",
            "[00:01]<00:02>",
            "[00:01]line only",
            "[00:01]NUL\0",
            "krc1text",
        ] {
            let raw = json!({"id":7, "decodeContent":bad, "content":STANDARD.encode(words)});
            let doc = timed_document(&raw, "7".into(), "krc", false).unwrap();
            assert_eq!(doc.lrc, words);
        }
        let line = "[00:01]样本";
        let nested = json!({"id":7,"data":{"id":7,"fmt":"lrc","charset":"UTF-8","content":line}});
        assert_eq!(lyric_document(&nested, "7".into()).unwrap().lrc, line);
        for bad in [
            json!({"id":8,"decodeContent":line}),
            json!({"data":{"id":8,"content":line}}),
            json!({"data":{"fmt":"other","content":line}}),
            json!({"data":{"charset":"other","content":line}}),
            json!({"data":{"content":"no timed content"}}),
            json!({"decodeContent":"[offset:30]\nnot a timed line"}),
            json!({"content":"[00:61]invalid"}),
        ] {
            assert!(matches!(
                lyric_document(&bad, "7".into()),
                Err(ApiError::InvalidResponse)
            ));
        }
    }

    #[test]
    fn contradictory_lyric_envelopes_never_start_a_second_request() {
        let runtime = tokio::runtime::Builder::new_current_thread()
            .build()
            .unwrap();
        for data in [
            json!({"status":0}),
            json!({"success":false}),
            json!({"code":403}),
        ] {
            let result = runtime.block_on(download_lyric("7", true, |format| {
                assert_eq!(format, "krc");
                std::future::ready(Ok(json!({"status":200, "data":data,
                    "decodeContent":"[1000,100]<0,100>sample"})))
            }));
            assert!(matches!(result, Err(ApiError::InvalidResponse)));
        }
    }

    #[test]
    fn fallback_can_only_reuse_annotations_from_the_same_version_and_identical_timed_rows() {
        let runtime = tokio::runtime::Builder::new_current_thread()
            .build()
            .unwrap();
        let tag = json!({"content":[{"type":1,"lyricContent":[["示例甲"],[],["示例乙"]]}]});
        let first = "[1000,500]ID A\r[1500,100]\r[2000,100]ID B";
        let fallback = "[00:01]ID A\n[00:01.50]\n[00:02]ID B";
        let read = |id: i32, from: &str, to: &str| {
            runtime
                .block_on(download_lyric("7", false, |format| {
                    std::future::ready(Ok(if format == "krc" {
                        json!({"id":id, "fmt":format, "content":STANDARD.encode(from), "language":tag})
                    } else {
                        json!({"id":7, "fmt":format, "content":to})
                    }))
                }))
                .unwrap()
                .unwrap()
                .lrc
        };
        let expected = format!(
            "[language:{}]\n{fallback}",
            STANDARD.encode(tag.to_string())
        );
        assert_eq!(read(7, first, fallback), expected);
        for (id, input) in [
            (8, first),
            (7, "krc1not-text"),
            (7, "[1000,500]ID A\n[2000,100]ID B"),
            (7, "[1000,500]ID B\n[1500,100]\n[2000,100]ID A"),
            (7, "[1001,500]ID A\n[1500,100]\n[2000,100]ID B"),
        ] {
            assert_eq!(read(id, input, fallback), fallback);
        }
        let offset = format!("[offset:20]\n{fallback}");
        assert_eq!(read(7, first, &offset), offset);
    }

    #[test]
    fn lyric_absence_reuses_verified_metadata_and_never_guesses_from_title() {
        let mut guest = BkClient::new("offline-placeholder".into());
        std::sync::Arc::get_mut(&mut guest).unwrap().http = None;
        let song = normalize::track(&json!({
            "hash":"a".repeat(32), "album_audio_id":42, "title":"合成样本 (Instrumental)", "artist":"纯音乐"
        })).unwrap();
        tokio::runtime::Builder::new_current_thread()
            .build()
            .unwrap()
            .block_on(async {
                assert_eq!(
                    guest.lyric_absence(&song, 42, Some(true)).await,
                    ApiError::Instrumental
                );
                assert_eq!(
                    guest.lyric_absence(&song, 42, Some(false)).await,
                    ApiError::NoLyrics
                );
                assert_eq!(
                    guest.lyric_absence(&song, 42, None).await,
                    ApiError::NoLyrics
                );
                assert_eq!(
                    guest.lyric_absence(&song, 0, None).await,
                    ApiError::NoLyrics
                );
            });
    }

    #[test]
    fn invalid_containers_and_lines_without_tokens_are_not_word_documents() {
        for content in [
            "krc1text",
            "[00:01]mock",
            "[10,50]no words",
            "[10,50]<0,>bad",
        ] {
            let raw = json!({"fmt":"krc", "content":STANDARD.encode(content)});
            assert!(timed_document(&raw, "7".into(), "krc", true).is_err());
        }
        let sample = "[10,50]<0,32,0>mock";
        let raw = json!({"fmt":"KRC", "id":7, "content":STANDARD.encode(sample)});
        let doc = timed_document(&raw, "7".into(), "krc", true).unwrap();
        assert_eq!(doc.lrc, sample);
        assert!(doc.exact_match);
        assert!(timed_document(&raw, "8".into(), "krc", false).is_err());
    }

    #[test]
    fn lyric_document_must_belong_to_the_requested_version_and_format() {
        let content = STANDARD.encode("合成数据");
        let mut response = json!({
            "id":7,"fmt":"LRC","charset":"UTF-8","content":content,"accesskey":"mock"
        });
        let doc = lyric_document(&response, "7".into()).unwrap();
        assert_eq!(doc.id, "7");
        assert_eq!(doc.lrc, "合成数据");
        assert!(lyric_document(&json!({"content":content}), "7".into()).is_ok());
        for (field, value) in [
            ("id", json!(8)),
            ("fmt", json!("other")),
            ("charset", json!("other")),
            ("content", Value::Null),
            ("content", json!("!")),
            ("content", json!(STANDARD.encode([0xff]))),
            ("content", json!(STANDARD.encode([0]))),
        ] {
            let mut malformed = response.clone();
            malformed[field] = value;
            assert!(matches!(
                lyric_document(&malformed, "7".into()),
                Err(ApiError::InvalidResponse)
            ));
        }
        response["content"] = STANDARD.encode("\u{feff} \r\n").into();
        assert!(matches!(
            lyric_document(&response, "7".into()),
            Err(ApiError::NoLyrics)
        ));
    }

    #[test]
    fn folded_utf8_documents_keep_the_requested_version_and_external_translation() {
        let original = "\u{feff}[00:01]Sample ID";
        let language = json!({"content":[{"type":1, "lyricContent":[["示例编号"]]}]});
        let encoded = STANDARD.encode(original);
        let tag = STANDARD.encode(language.to_string());
        let mut result = json!({
            "id":12, "fmt":"lrc", "charset":"utf8",
            "language":format!("{}\r\n{}", &tag[..9], &tag[9..])
        });
        for data in [&encoded[..], encoded.trim_end_matches('=')] {
            result["content"] = json!(format!(" {}\r\n{}\t", &data[..7], &data[7..]));
            let doc = lyric_document(&result, "12".into()).unwrap();
            assert_eq!(doc.id, "12");
            assert_eq!(doc.lrc, format!("{original}\n[language:{tag}]"));
        }
        result["content"] = json!(format!("{}\n-{}", &encoded[..7], &encoded[7..]));
        assert!(matches!(
            lyric_document(&result, "12".into()),
            Err(ApiError::InvalidResponse)
        ));
    }

    #[test]
    fn external_annotations_are_optional_and_scoped_to_the_verified_document() {
        let original = "\u{feff}[offset:30]\r\n[00:01]<00:01>甲<00:02>";
        let language = json!({"content":[{"type":1, "lyricContent":[["Example"]]}]});
        let mut response = json!({
            "id":7,"fmt":"lrc","charset":"UTF-8","content":STANDARD.encode(original),
            "language":language,"unrelated":"ignored"
        });
        let doc = lyric_document(&response, "7".into()).unwrap();
        assert_eq!(doc.id, "7");
        let tag = STANDARD.encode(language.to_string());
        assert_eq!(doc.lrc, format!("{original}\n[language:{tag}]"));
        assert!(matches!(
            lyric_document(&response, "8".into()),
            Err(ApiError::InvalidResponse)
        ));
        response["fmt"] = json!("other");
        assert!(matches!(
            lyric_document(&response, "7".into()),
            Err(ApiError::InvalidResponse)
        ));
        response["fmt"] = json!("lrc");
        response["content"] = json!(STANDARD.encode("  "));
        assert!(matches!(
            lyric_document(&response, "7".into()),
            Err(ApiError::NoLyrics)
        ));
    }

    #[test]
    fn hidden_tracks_cannot_enter_lookup_grant_or_cloud_routes() {
        let mut guest = BkClient::new("offline-placeholder".into());
        std::sync::Arc::get_mut(&mut guest).unwrap().http = None;
        let session = json!({"version":1,"userid":12,"token":"placeholder","mid":guest.mid});
        let account = guest
            .with_session(session.to_string().into_bytes())
            .unwrap();
        let mut item = normalize::track(&json!({
            "hash":"a".repeat(32),"album_audio_id":42,"name":"合成样本"
        }))
        .unwrap();
        // Even if a caller fills in fields on the Kotlin record, the guard still wins.
        item.unavailable = true;
        tokio::runtime::Builder::new_current_thread()
            .build()
            .unwrap()
            .block_on(async {
                assert!(matches!(
                    guest.resolve(item.clone(), "128".into()).await,
                    Err(ApiError::Denied)
                ));
                assert!(matches!(
                    guest.resolve_fresh(item.clone(), "128".into()).await,
                    Err(ApiError::Denied)
                ));
                assert_eq!(
                    guest.quality_info(item.clone()).await,
                    Err(ApiError::Denied)
                );
                assert!(matches!(
                    guest.lyrics(item.clone()).await,
                    Err(ApiError::Denied)
                ));
                let cloud = crate::CloudTrack {
                    track: item,
                    owner_id: "12".into(),
                    audio_id: "9".into(),
                    original_name: "测试.flac".into(),
                };
                assert!(matches!(
                    account.resolve_cloud(cloud).await,
                    Err(ApiError::Denied)
                ));
            });
    }

    #[test]
    fn metadata_cannot_select_a_different_recording_or_override_authority() {
        let item =
            normalize::track(&json!({"hash":"ABC","album_audio_id":77,"album_id":11})).unwrap();
        assert_eq!(playback_ids("abc", 55, Ok(item.clone())), Ok((0, 55)));
        assert_eq!(playback_ids("AbC", 11, Ok(item.clone())), Ok((77, 11)));
        assert_eq!(playback_ids("abc", 0, Ok(item.clone())), Ok((77, 11)));
        let mut no_album = item.clone();
        no_album.album_id.clear();
        assert_eq!(playback_ids("AbC", 55, Ok(no_album)), Ok((77, 55)));
        assert_eq!(playback_ids("def", 55, Ok(item)), Ok((0, 55)));
        assert_eq!(playback_ids("abc", 55, Err(ApiError::Timeout)), Ok((0, 55)));
        assert_eq!(
            playback_ids("abc", 55, Err(ApiError::Challenge)),
            Err(ApiError::Challenge)
        );
        assert_eq!(
            playback_ids("abc", 55, Err(ApiError::Denied)),
            Err(ApiError::Denied)
        );
    }
}
