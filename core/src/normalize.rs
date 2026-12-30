//! Translate response variants once at the network boundary. Keep the Kotlin models stable.
use crate::{model::Result, ApiError, CollectionInfo, CollectionPage, Playback, Track, TrackPage};
use reqwest::Url;
use serde_json::Value;
use unicode_normalization::UnicodeNormalization;

pub(crate) fn number(value: &Value) -> Option<i64> {
    value
        .as_i64()
        .or_else(|| value.as_str()?.trim().parse().ok())
}

fn field<'a>(object: &'a Value, name: &str) -> &'a Value {
    name.split('.').fold(object, |v, key| &v[key])
}

pub(crate) fn text(object: &Value, keys: &[&str]) -> String {
    keys.iter()
        .find_map(|key| match field(object, key) {
            Value::String(s) if !s.trim().is_empty() => Some(s.trim().to_owned()),
            Value::Number(n) => Some(n.to_string()),
            _ => None,
        })
        .unwrap_or_default()
}

/// Upgrade legacy cover and media URLs. Reject local resources, userinfo and non-catalogue hosts.
pub(crate) fn https(raw: &str) -> Option<String> {
    let mut url = Url::parse(raw).ok()?;
    if !matches!(url.scheme(), "http" | "https")
        || url.port().is_some()
        || !url.username().is_empty()
        || url.password().is_some()
    {
        return None;
    }
    let host = url.domain()?;
    if !["kugou.com", "kgimg.com", "kugou.net"]
        .iter()
        .any(|domain| host == *domain || host.ends_with(&format!(".{domain}")))
    {
        return None;
    }
    url.set_scheme("https").ok()?;
    Some(url.to_string())
}

pub(crate) fn cover(v: &Value) -> String {
    let value = text(
        v,
        &[
            "Image",
            "img",
            "imgurl",
            "ImgUrl",
            "cover",
            "Cover",
            "sizable_cover",
            "album_img",
            "album_info.sizable_cover",
            "album_info.cover",
            "trans_param.union_cover",
            "album_cover",
            "album_sizable_cover",
            "image",
            "pic",
            "Img",
            "avatar",
            "Avatar",
            "sizable_avatar",
            "AuthorImg",
            "SingerImg",
        ],
    );
    artwork(&value)
}

pub(crate) fn artwork(value: &str) -> String {
    let url = if value.starts_with("//") {
        format!("https:{value}")
    } else {
        value.to_owned()
    };
    https(&url.replace("{size}", "400")).unwrap_or_default()
}

/// Read each layer before merging. A missing or invalid outer field cannot mask a
/// nested duration, and even short millisecond values take precedence over seconds.
fn duration(v: &Value) -> i64 {
    let sources = [
        v,
        &v["song"],
        &v["info"],
        &v["base"],
        &v["song"]["base"],
        &v["info"]["base"],
    ];
    for (fields, scale) in [
        (
            &[
                "timelen",
                "timelength",
                "duration_ms",
                "audio_info.timelength",
                "audio_info.duration_128",
                "deprecated.duration",
            ][..],
            1.0,
        ),
        (
            &["Duration", "duration", "time_length", "TimeLength"][..],
            1000.0,
        ),
    ] {
        for source in sources.into_iter().filter(|s| s.is_object()) {
            for name in fields {
                let item = field(source, name);
                if let Some(n) = item
                    .as_f64()
                    .or_else(|| item.as_str()?.trim().parse::<f64>().ok())
                {
                    let ms = (n * scale).round();
                    if (1.0..i64::MAX as f64).contains(&ms) {
                        return ms as i64;
                    }
                }
            }
        }
    }
    0
}

/// Read only song badges, independent of account membership, playback grants and quality.
fn song_vip(value: &Value, privilege: i32) -> bool {
    matches!(privilege, 8 | 10)
        || [value, &value["base"], &value["trans_param"]]
            .iter()
            .any(|row| {
                let raw = row
                    .get("privilege")
                    .filter(|v| !v.is_null())
                    .unwrap_or(&row["Privilege"]);
                matches!(number(raw), Some(8 | 10))
                    || ["vip", "is_vip", "isVip", "IsVip"]
                        .iter()
                        .any(|key| row[key] == true || row[key] == 1 || row[key] == "1")
            })
}

/// Preserve version suffixes and merge explicit artist fields before inferring from a filename.
pub(crate) fn track(v: &Value) -> Result<Track> {
    let duration_ms = duration(v);
    // History and listening records nest song metadata but keep the entry identity at the root.
    let wrapped;
    let v = if v["song"].is_object() || v["info"].is_object() {
        let mut merged = serde_json::Map::new();
        for source in [&v["info"], &v["song"], v] {
            if let Some(fields) = source.as_object() {
                merged.extend(fields.clone());
            }
        }
        wrapped = Value::Object(merged);
        &wrapped
    } else {
        v
    };
    let mut title = text(
        v,
        &[
            "OriSongName",
            "songname",
            "song_name",
            "audio_name",
            "SongName",
            "title",
            "base.audio_name",
            "base.songname",
            "base.name",
        ],
    );
    let mut artist = text(
        v,
        &[
            "SingerName",
            "singername",
            "singer_name",
            "author_name",
            "artist",
            "base.author_name",
        ],
    );
    let (artist_credits, inferred) = crate::credits::artist_credits(v);
    if artist.is_empty() {
        artist = artist_credits
            .iter()
            .map(|credit| credit.name.as_str())
            .collect::<Vec<_>>()
            .join("、");
    }
    let filename = text(v, &["FileName", "filename", "name", "business.filename"]);
    let filename = filename
        .rsplit_once('.')
        .filter(|(_, ext)| {
            matches!(
                ext.to_ascii_lowercase().as_str(),
                "mp3" | "flac" | "wav" | "aac" | "m4a" | "ogg" | "wma" | "ape" | "opus"
            )
        })
        .map_or(filename.as_str(), |(name, _)| name);
    let from_file = title.is_empty();
    if from_file {
        title = filename.trim().to_owned();
    }
    if let Some((prefix, rest)) = crate::credits::split_label(&title) {
        let known = !inferred && crate::credits::matches_prefix(prefix, &artist, &artist_credits);
        if known || from_file && (inferred || artist.is_empty()) {
            if artist.is_empty() {
                artist = prefix.to_owned();
            }
            title = rest.to_owned();
        }
    }
    let hash = text(
        v,
        &[
            "FileHash",
            "hash",
            "Hash",
            "filehash",
            "audio_hash",
            "hash_128",
            "audio_info.hash_128",
            "audio_info.hash",
            "base.hash",
            "deprecated.hash",
        ],
    )
    .to_ascii_lowercase();
    let album_audio_id = text(
        v,
        &[
            "album_audio_id",
            "MixSongID",
            "mixsongid",
            "mixsong_id",
            "mxid",
            "base.album_audio_id",
            "album.album_audio_id",
            "deprecated.album_audio_id",
            "entity_id",
        ],
    );
    if hash.is_empty() && !album_audio_id.parse::<u64>().is_ok_and(|n| n > 0) {
        return Err(ApiError::InvalidResponse);
    }
    let privilege = text(
        v,
        &[
            "Privilege",
            "privilege",
            "base.privilege",
            "privilege_download.privilege",
            "trans_param.privilege",
            "copyright.privilege",
        ],
    )
    .parse()
    .unwrap_or(-1);
    Ok(Track {
        hash,
        album_audio_id,
        title,
        artist,
        artist_credits,
        album_id: text(
            v,
            &[
                "AlbumID",
                "album_id",
                "albumid",
                "base.album_id",
                "album.album_id",
                "album_info.album_id",
                "album_info.id",
            ],
        ),
        album: text(
            v,
            &[
                "AlbumName",
                "album_name",
                "albumname",
                "album.album_name",
                "album_info.album_name",
                "remark",
                "base.album_name",
                "albuminfo.name",
            ],
        ),
        cover: cover(v),
        file_id: text(v, &["fileid", "file_id", "FileID", "FileId"]),
        duration_ms,
        privilege,
        vip: song_vip(v, privilege),
        unavailable: false,
        official_page: String::new(),
    })
}

/// Accept only a complete, credential-free song page supplied on a public recording.
/// Match the original bytes: URL normalization could otherwise hide a dot segment,
/// an authority change, query parameters or an encoded media path.
fn official_page(value: &str) -> bool {
    let Some(path) = value.strip_prefix("https://www.kugou.com/") else {
        return false;
    };
    let Some(slug) = path
        .strip_prefix("song/")
        .or_else(|| path.strip_prefix("mixsong/"))
        .and_then(|name| name.strip_suffix(".html"))
    else {
        return false;
    };
    (1..=24).contains(&slug.len())
        && slug.bytes().all(|b| b.is_ascii_alphanumeric())
        && !slug
            .as_bytes()
            .windows(10)
            .any(|s| s.iter().all(u8::is_ascii_digit))
}

/// Only public catalogue routes opt in. Never merge a wrapper's share fields with a
/// nested recording, select between conflicting pages or derive one from a hash.
pub(crate) fn public_track(row: &Value) -> Result<Track> {
    let mut song = track(row)?;
    let candidates = [
        &row["share_url"],
        &row["shareUrl"],
        &row["shareurl"],
        &row["share"]["url"],
    ];
    if candidates.iter().all(|field| field.is_null()) {
        return Ok(song);
    }
    let public_source = match &row["source"] {
        Value::Null => true,
        Value::String(s) => matches!(s.trim().to_ascii_lowercase().as_str(), "kg" | "kugou"),
        _ => false,
    };
    if !public_source
        || row["info"].is_object()
        || row["song"].is_object()
        || [
            "cloud_audio_id",
            "cloudAudioId",
            "cloudName",
            "cloud_name",
            "uri",
            "localPath",
        ]
        .iter()
        .any(|field| !row[*field].is_null())
        || candidates
            .iter()
            .any(|value| !value.is_null() && !value.is_string())
        || (!song.hash.is_empty() && crate::api::validate_hash(&song.hash).is_err())
        || (song.hash.is_empty() && crate::api::write_id(&song.album_audio_id).is_err())
    {
        return Ok(song);
    }
    let mut pages = candidates
        .into_iter()
        .filter_map(Value::as_str)
        .filter(|s| !s.is_empty());
    if let Some(page) = pages.next() {
        if official_page(page) && pages.all(|other| other == page) {
            song.official_page = page.to_owned();
        }
    }
    Ok(song)
}

pub(crate) fn entries<'a>(json: &'a Value, keys: &[&str]) -> Result<&'a [Value]> {
    Ok(page_rows(json, keys)?.rows)
}

/// Keep the selected list and its enclosing objects together. A sibling list under result
/// must not contribute a total to rows under data, or vice versa.
pub(crate) struct PageRows<'a> {
    pub(crate) rows: &'a [Value],
    pub(crate) layers: [&'a Value; 4],
}

pub(crate) fn page_roots(json: &Value) -> [(&Value, &Value); 4] {
    [
        (&json["data"], json),
        (&json["data"]["data"], &json["data"]),
        (&json["result"], json),
        (json, json),
    ]
}

pub(crate) fn page_rows<'a>(json: &'a Value, keys: &[&str]) -> Result<PageRows<'a>> {
    let roots = page_roots(json);
    for key in keys {
        for (root, parent) in roots {
            if let Some(rows) = field(root, key).as_array() {
                let container = key
                    .rsplit_once('.')
                    .map_or(root, |(path, _)| field(root, path));
                return Ok(PageRows {
                    rows,
                    layers: [container, root, parent, json],
                });
            }
        }
    }
    roots
        .into_iter()
        .find_map(|(root, parent)| {
            root.as_array().map(|rows| PageRows {
                rows,
                layers: [root, parent, json, json],
            })
        })
        .ok_or(ApiError::InvalidResponse)
}

/// The account playlist protocol uses count for the entire list. On other endpoints count
/// can describe this page, so only consult it when no wrapper supplies an explicit total.
pub(crate) fn total(layers: &[&Value], start: i32, size: i32, count: usize) -> Result<(i32, bool)> {
    for keys in [&["total", "total_count"][..], &["count"]] {
        let mut supplied = None;
        for layer in layers {
            for key in keys {
                let raw = &layer[key];
                if raw.is_null() || raw.as_str().is_some_and(|s| s.trim().is_empty()) {
                    continue;
                }
                let value = number(raw)
                    .and_then(|n| i32::try_from(n).ok())
                    .filter(|&n| n >= 0)
                    .ok_or(ApiError::InvalidResponse)?;
                if supplied.is_some_and(|previous| previous != value)
                    || (count == 0 && start < value)
                {
                    return Err(ApiError::InvalidResponse);
                }
                supplied = Some(value);
            }
        }
        if let Some(total) = supplied {
            return Ok((total, false));
        }
    }
    let count = i32::try_from(count).map_err(|_| ApiError::InvalidResponse)?;
    Ok((start + count + i32::from(count >= size), true))
}

pub(crate) fn track_page(json: &Value, start: i32, size: i32, rank: bool) -> Result<TrackPage> {
    read_tracks(json, start, size, rank, track)
}

pub(crate) fn public_track_page(
    json: &Value,
    start: i32,
    size: i32,
    rank: bool,
) -> Result<TrackPage> {
    read_tracks(json, start, size, rank, public_track)
}

/// Album aliases may be split between a wrapper and the actual record. A bare `id`
/// on a page or song can instead be a request, artist or recording identifier.
fn album_fields(row: &Value, expected: u64) -> Result<u64> {
    let mut album = expected;
    for key in ["album_id", "albumid", "albumId", "AlbumID", "AlbumId"] {
        let field = &row[key];
        if !field.is_null() && !field.as_str().is_some_and(|s| s.trim().is_empty()) {
            album = verify_id(album, &[field])?;
        }
    }
    Ok(album)
}

/// Only the selected page and its ancestors describe the requested collection. A
/// compilation may contain tracks from other releases. Preserve their own verified
/// album IDs and inherit the page ID only when a track has none.
pub(crate) fn album_page(json: &Value, album: u64, start: i32, size: i32) -> Result<TrackPage> {
    let page = page_rows(json, &["songs", "list"]).or_else(|_| track_rows(json))?;
    for layer in page.layers {
        album_fields(layer, album)?;
    }
    parsed_tracks(page, start, size, |row| {
        let mut release = 0;
        for record in [row, &row["song"], &row["info"]] {
            if !record.is_object() {
                continue;
            }
            for node in [
                record,
                &record["base"],
                &record["album"],
                &record["album_info"],
            ] {
                if node.is_object() {
                    release = album_fields(node, release)?;
                }
            }
            release = verify_id(release, &[&record["album_info"]["id"]])?;
        }
        let mut song = public_track(row)?;
        song.album_id = if release == 0 { album } else { release }.to_string();
        Ok(song)
    })
}

/// Bind the selected song list to the requested chart before publishing any rows.
/// A request for period zero lets the service select the current issue. Dates, volume
/// labels and per-song ranks do not identify the response's historical issue.
pub(crate) fn rank_page(
    json: &Value,
    id: u64,
    period: u64,
    start: i32,
    size: i32,
) -> Result<TrackPage> {
    let page = page_rows(json, &["songlist"])?;
    for layer in page.layers {
        for (key, expected) in [("rank_id", id), ("rankid", id), ("rank_cid", period)] {
            let value = &layer[key];
            if expected == 0
                || value.is_null()
                || value.as_str().is_some_and(|s| s.trim().is_empty())
            {
                continue;
            }
            if number(value).and_then(|n| u64::try_from(n).ok()) != Some(expected) {
                return Err(ApiError::InvalidResponse);
            }
        }
    }
    parsed_tracks(page, start, size, public_track)
}

/// An account's copy uses its own list ID (including zero), never the creator's
/// list ID or the public GID. A conflicting empty page must not clear that copy.
pub(crate) fn account_playlist_page(
    json: &Value,
    id: u64,
    start: i32,
    size: i32,
) -> Result<TrackPage> {
    let page = track_rows(json)?;
    for layer in page.layers {
        for key in crate::playlists::LIST_KEYS {
            let Some(value) = layer.get(key) else {
                continue;
            };
            // The directory also permits padded positive IDs for read-only browsing.
            let actual = match value {
                Value::String(s) if s.trim() == "0" => Some(0),
                Value::String(s) => crate::api::safe_id(s.trim()).ok(),
                _ => value.as_u64(),
            };
            if actual != Some(id) {
                return Err(ApiError::InvalidResponse);
            }
        }
    }
    parsed_tracks(page, start, size, track)
}

/// The public no-filter route preserves the position of service-hidden rows. Check
/// the selected list and its ancestors, including an empty tail that ends pagination.
/// Empty first pages have a separate, stricter confirmation contract below.
pub(crate) fn playlist_page(json: &Value, id: &str, start: i32, size: i32) -> Result<TrackPage> {
    let page = track_rows(json)?;
    let layers = page.layers;
    if start > 0 || !page.rows.is_empty() {
        for layer in layers {
            if crate::public_playlists::global_id(layer)?.is_some_and(|gid| gid != id) {
                return Err(ApiError::InvalidResponse);
            }
        }
    }
    let mut result = parsed_tracks(page, start, size, playlist_track)?;
    if start == 0 && result.tracks.is_empty() && result.total == 0 && !result.estimated {
        result.confirmed_empty = confirms_empty_playlist(json, id, &layers);
    }
    Ok(result)
}

/// Replacing a saved list needs stronger evidence than finishing pagination. Use only
/// the public route's known song arrays and their own ancestors for positive evidence.
/// Other envelopes can contradict the result, but cannot supply a missing total.
fn confirms_empty_playlist(json: &Value, id: &str, layers: &[&Value; 4]) -> bool {
    let zero = |v: &Value| v == 0 || v == "0";
    if !["songs", "info", "list"]
        .iter()
        .any(|key| layers[0][key].as_array().is_some_and(Vec::is_empty))
        || !layers
            .iter()
            .any(|row| zero(&row["total"]) || zero(&row["total_count"]))
        || crate::client::validate_response(json, crate::api::PLAYLIST_TRACKS, None).is_err()
    {
        return false;
    }
    let [root, data, inner, result] = crate::session::response_layers(json);
    for (row, children) in [
        (root, &["data", "result"][..]),
        (data, &["data"]),
        (inner, &[]),
        (result, &[]),
    ] {
        if row.is_null() {
            continue;
        }
        let Some(fields) = row.as_object() else {
            return false;
        };
        let Ok(gid) = crate::public_playlists::global_id(row) else {
            return false;
        };
        if gid.is_some_and(|value| value != id) {
            return false;
        }
        // Do not overlook hidden rows in a second list or errors in an unknown wrapper.
        for (key, value) in fields {
            let contradicted = match key.as_str() {
                "total" | "total_count" | "count" | "begin_idx" => !zero(value),
                "shield" | "has_more" | "hasMore" | "has_next" | "more" => {
                    value != false && !zero(value)
                }
                "error" => !value.is_null() && value != "" && !zero(value),
                key if TRACK_LISTS.contains(&key) => !value.as_array().is_some_and(Vec::is_empty),
                key => match value {
                    Value::Array(items) => !items.is_empty(),
                    Value::Object(map) => !map.is_empty() && !children.contains(&key),
                    _ => false,
                },
            };
            if contradicted {
                return false;
            }
        }
    }
    true
}

fn playlist_track(row: &Value) -> Result<Track> {
    let Some(shield) = row.get("shield") else {
        return public_track(row);
    };
    if shield == 0 || shield == "0" {
        return public_track(row);
    }
    // Only the confirmed two-field placeholder is understood. An ambiguous flag, missing
    // entry ID or inconsistent record still fails the entire page.
    if !(shield == 1 || shield == "1") || !row.as_object().is_some_and(|v| v.len() == 2) {
        return Err(ApiError::InvalidResponse);
    }
    let file_id = match &row["fileid"] {
        Value::String(id) => id.clone(),
        Value::Number(id) => id.to_string(),
        _ => return Err(ApiError::InvalidResponse),
    };
    crate::api::write_id(&file_id).map_err(|_| ApiError::InvalidResponse)?;
    Ok(Track {
        file_id,
        unavailable: true,
        privilege: -1,
        hash: String::new(),
        album_id: String::new(),
        album_audio_id: String::new(),
        title: String::new(),
        artist: String::new(),
        album: String::new(),
        cover: String::new(),
        duration_ms: 0,
        artist_credits: Vec::new(),
        vip: false,
        official_page: String::new(),
    })
}

fn read_tracks(
    json: &Value,
    start: i32,
    size: i32,
    rank: bool,
    parse: fn(&Value) -> Result<Track>,
) -> Result<TrackPage> {
    let page = if rank {
        page_rows(json, &["songlist"])?
    } else {
        track_rows(json)?
    };
    parsed_tracks(page, start, size, parse)
}

const TRACK_LISTS: &[&str] = &[
    "lists",
    "list",
    "info",
    "songs",
    "songlist",
    "file_list",
    "filelist",
    "song_list",
    "files",
    "items",
    "listen_list",
];

fn track_rows(json: &Value) -> Result<PageRows<'_>> {
    page_rows(json, TRACK_LISTS)
}

fn parsed_tracks(
    page: PageRows<'_>,
    start: i32,
    size: i32,
    parse: impl Fn(&Value) -> Result<Track>,
) -> Result<TrackPage> {
    let tracks = page.rows.iter().map(parse).collect::<Result<_>>()?;
    let (total, estimated) = total(&page.layers, start, size, page.rows.len())?;
    Ok(TrackPage {
        tracks,
        total,
        estimated,
        search_captions: Vec::new(),
        confirmed_empty: false,
    })
}

/// Keep a bounded, plain search hint. Unknown markup and links are not UI content.
fn search_caption(row: &Value, fields: &[&str], title: &str) -> String {
    fields
        .iter()
        .filter_map(|key| row[*key].as_str())
        .find_map(|raw| plain_caption(raw, title))
        .unwrap_or_default()
}

fn plain_caption(raw: &str, title: &str) -> Option<String> {
    if raw.len() > 4096 {
        return None;
    }
    let plain = raw
        .replace("<em>", "")
        .replace("</em>", "")
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ");
    if plain.is_empty()
        || plain == title
        || plain.contains(['<', '>', '\\'])
        || plain.contains("://")
        || plain.chars().any(|ch| {
            ch.is_control() || matches!(ch, '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}')
        })
    {
        return None;
    }
    let mut text = plain.chars().take(96).collect::<String>();
    if text.len() < plain.len() {
        text.push('…');
    }
    Some(text)
}

/// Public album search supplies structured singers. Artist and playlist rows can have
/// counts but no introduction. Neither the count nor a singer identity is a page cursor.
fn card_caption(row: &Value, kind: CollectionKind, title: &str) -> String {
    if matches!(kind, CollectionKind::Album) {
        if let Some(singers) = row["singers"].as_array() {
            let names = singers
                .iter()
                .take(24)
                .filter_map(|singer| singer["name"].as_str())
                .filter(|s| s.len() <= 512 && !s.trim().is_empty())
                .collect::<Vec<_>>();
            if let Some(caption) = plain_caption(&names.join("、"), title) {
                return caption;
            }
        }
        return search_caption(
            row,
            &[
                "singer",
                "SingerName",
                "author_name",
                "singername",
                "artist_name",
                "short_intro",
                "intro",
                "Intro",
            ],
            title,
        );
    }
    let caption = search_caption(row, &["intro", "Intro", "SingerName", "author_name"], title);
    if !caption.is_empty() {
        return caption;
    }
    let count = |key: &str| number(&row[key]).and_then(|n| u32::try_from(n).ok());
    match kind {
        CollectionKind::Artist => [
            count("AudioCount").map(|n| format!("{n} 首歌曲")),
            count("AlbumCount").map(|n| format!("{n} 张专辑")),
        ]
        .into_iter()
        .flatten()
        .collect::<Vec<_>>()
        .join(" · "),
        CollectionKind::Playlist => count("song_count")
            .map(|n| format!("{n} 首歌曲"))
            .unwrap_or_default(),
        _ => String::new(),
    }
}

/// Desktop search selects lists, list, then info inside the same response object.
/// An explicit empty array wins. A malformed primary list must not be replaced by
/// another page, or by the discovery-only special_recommend block.
fn search_rows<'a>(json: &'a Value, aliases: &[&str]) -> Result<PageRows<'a>> {
    for (root, parent) in page_roots(json) {
        let primary = ["lists", "list", "info"]
            .into_iter()
            .map(|key| &root[key])
            .find(|v| !v.is_null() && *v != "" && *v != false && *v != 0);
        let rows = match primary {
            Some(value) => value.as_array().ok_or(ApiError::InvalidResponse)?,
            None => {
                let Some(rows) = root
                    .as_array()
                    .or_else(|| aliases.iter().find_map(|key| root[key].as_array()))
                else {
                    continue;
                };
                rows
            }
        };
        return Ok(PageRows {
            rows,
            layers: [root, parent, json, json],
        });
    }
    Err(ApiError::InvalidResponse)
}

pub(crate) fn search_tracks(json: &Value, start: i32, size: i32) -> Result<TrackPage> {
    parsed_tracks(search_rows(json, TRACK_LISTS)?, start, size, public_track)
}

/// Match the same row selection and validation as song search, including duplicates.
pub(crate) fn lyric_matches(json: &Value, start: i32, size: i32) -> Result<TrackPage> {
    let page = search_rows(json, TRACK_LISTS)?;
    let rows = page.rows;
    let mut result = parsed_tracks(page, start, size, public_track)?;
    result.search_captions = rows
        .iter()
        .zip(&result.tracks)
        .map(|(row, song)| search_caption(row, &["Lyric"], &song.title))
        .collect();
    Ok(result)
}

pub(crate) fn valid_collection_id(id: &str) -> bool {
    !id.is_empty()
        && id != "0"
        && id.len() <= 128
        && id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
}

#[derive(Clone, Copy)]
pub(crate) enum CollectionKind {
    Rank,
    Playlist,
    Account,
    Artist,
    Album,
}

pub(crate) fn collections(
    json: &Value,
    start: i32,
    size: i32,
    kind: CollectionKind,
) -> Result<CollectionPage> {
    let page = collection_page(json)?;
    collection_rows(
        page.rows,
        total(&page.layers, start, size, page.rows.len())?,
        kind,
    )
}

pub(crate) fn search_collections(
    json: &Value,
    start: i32,
    size: i32,
    kind: CollectionKind,
) -> Result<CollectionPage> {
    let aliases: &[&str] = match kind {
        CollectionKind::Playlist => &["special_list", "items"],
        CollectionKind::Album => &["items", "albums", "album_list"],
        _ => &["items"],
    };
    let page = search_rows(json, aliases)?;
    parse_collections(
        page.rows,
        total(&page.layers, start, size, page.rows.len())?,
        kind,
        true,
    )
}

fn collection_page(json: &Value) -> Result<PageRows<'_>> {
    page_rows(
        json,
        &[
            "special_recommend.special_list",
            "special_recommend.list",
            "special_list",
            "info",
            "lists",
            "list",
            "items",
            "albums",
            "album_list",
        ],
    )
}

/// Normalize a preselected list without trying unrelated fallback keys in its envelope.
pub(crate) fn collection_rows(
    raw: &[Value],
    pagination: (i32, bool),
    kind: CollectionKind,
) -> Result<CollectionPage> {
    parse_collections(raw, pagination, kind, false)
}

fn parse_collections(
    raw: &[Value],
    (total, estimated): (i32, bool),
    kind: CollectionKind,
    search: bool,
) -> Result<CollectionPage> {
    let mut search_captions = Vec::new();
    let items: Vec<_> = raw
        .iter()
        .filter_map(|v| {
            let (id, title) = match kind {
                CollectionKind::Account => (
                    text(v, &["listid", "list_id", "listId"]),
                    text(v, &["list_name", "name", "collection_name", "special_name"]),
                ),
                CollectionKind::Rank => (
                    text(v, &["rankid", "rank_id"]),
                    text(v, &["rankname", "rank_name", "name"]),
                ),
                CollectionKind::Playlist => (
                    crate::public_playlists::global_id(v).ok()??,
                    text(
                        v,
                        &[
                            "specialname",
                            "special_name",
                            "SpecialName",
                            "name",
                            "list_name",
                            "collection_name",
                        ],
                    ),
                ),
                CollectionKind::Artist => (
                    text(
                        v,
                        &[
                            "AuthorId",
                            "AuthorID",
                            "author_id",
                            "SingerId",
                            "SingerID",
                            "singerid",
                            "singer_id",
                        ],
                    ),
                    text(
                        v,
                        &[
                            "AuthorName",
                            "author_name",
                            "SingerName",
                            "singername",
                            "name",
                        ],
                    ),
                ),
                CollectionKind::Album => (
                    text(v, &["AlbumID", "AlbumId", "album_id", "albumid", "id"]),
                    text(v, &["AlbumName", "album_name", "albumname", "name"]),
                ),
            };
            let valid =
                valid_collection_id(&id) || (matches!(kind, CollectionKind::Account) && id == "0");
            (valid && !title.is_empty()).then(|| {
                if search {
                    search_captions.push(card_caption(v, kind, &title));
                }
                if matches!(kind, CollectionKind::Playlist) {
                    crate::playlists::public_info(v, id, title)
                } else {
                    CollectionInfo {
                        id,
                        title,
                        cover: cover(v),
                        ..Default::default()
                    }
                }
            })
        })
        .collect();
    if items.is_empty() && !raw.is_empty() {
        return Err(ApiError::InvalidResponse);
    }
    Ok(CollectionPage {
        items,
        total,
        estimated,
        raw_count: raw.len() as i32,
        search_captions,
    })
}

/// Missing and zero IDs carry no evidence. An explicit ID must be valid and cannot
/// contradict the requested identity or another field for the same resource.
pub(crate) fn verify_id(mut expected: u64, fields: &[&Value]) -> Result<u64> {
    for field in fields {
        let value = match field {
            Value::Null => continue,
            Value::Number(value) => value
                .as_u64()
                .filter(|v| *v <= 9_007_199_254_740_991)
                .ok_or(ApiError::InvalidResponse)?,
            Value::String(value) if value.is_empty() || value == "0" => continue,
            Value::String(value) => {
                crate::api::write_id(value).map_err(|_| ApiError::InvalidResponse)?
            }
            _ => return Err(ApiError::InvalidResponse),
        };
        if value > 0 {
            if expected != 0 && value != expected {
                return Err(ApiError::InvalidResponse);
            }
            expected = value;
        }
    }
    Ok(expected)
}

/// Validate all known ID aliases before using an audio record to enrich another list.
pub(crate) fn catalogue_ids(row: &Value, id: u64, album: u64) -> Result<(u64, u64)> {
    let matched_id = verify_id(
        id,
        &[
            &row["entity_id"],
            &row["album_audio_id"],
            &row["albumAudioId"],
            &row["MixSongID"],
            &row["mixsongid"],
            &row["mixsong_id"],
            &row["mxid"],
            &row["base"]["album_audio_id"],
            &row["base"]["albumAudioId"],
            &row["album"]["album_audio_id"],
            &row["deprecated"]["album_audio_id"],
        ],
    )?;
    let matched_album = verify_id(
        album,
        &[
            &row["album_id"],
            &row["albumId"],
            &row["AlbumID"],
            &row["albumid"],
            &row["base"]["album_id"],
            &row["base"]["albumId"],
            &row["album"]["album_id"],
            &row["album_info"]["album_id"],
            &row["album_info"]["albumId"],
            &row["album_info"]["id"],
        ],
    )?;
    Ok((matched_id, matched_album))
}

/// Keep the recording language on the verified detail only, out of queue and playlist records.
#[derive(Debug, PartialEq)]
pub(crate) struct RecordingDetail {
    pub track: Track,
    pub instrumental: bool,
}

impl RecordingDetail {
    pub(crate) fn new(track: Track, language: &Value) -> Self {
        Self {
            track,
            instrumental: matches!(language.as_str().map(str::trim), Some("纯音乐" | "純音樂")),
        }
    }

    /// A catalogue ID must not override a conflicting hash or an explicit different release.
    pub(crate) fn confirms_instrumental(&self, hash: &str, album: u64) -> bool {
        self.instrumental
            && self.track.hash.eq_ignore_ascii_case(hash)
            && crate::api::numeric_id(&self.track.album_id)
                .is_ok_and(|actual| album == 0 || actual == 0 || actual == album)
    }
}

/// A hashless request must prove its catalogue identity before any grant or rights lookup.
pub(crate) fn detail(json: &Value, id: u64, album: u64) -> Result<RecordingDetail> {
    let mut result = None;
    for row in entries(json, &["info", "list", "songs"])? {
        let Ok(mut item) = track(row) else { continue };
        if item.album_audio_id.parse::<u64>().ok() != Some(id) {
            continue;
        }
        crate::api::validate_hash(&item.hash).map_err(|_| ApiError::InvalidResponse)?;
        let (_, matched_album) = catalogue_ids(row, id, album)?;
        if result.is_some() {
            return Err(ApiError::InvalidResponse);
        }
        if matched_album != 0 {
            item.album_id = matched_album.to_string();
        }
        result = Some(RecordingDetail::new(item, &row["base"]["language"]));
    }
    result.ok_or(ApiError::InvalidResponse)
}

/// Whitelist extensions before exposing them as display labels.
pub(crate) fn audio_format(raw: &str) -> Option<String> {
    let format = raw.trim().trim_start_matches('.').to_ascii_lowercase();
    matches!(
        format.as_str(),
        "mp3" | "flac" | "wav" | "ape" | "alac" | "aac" | "m4a" | "ogg" | "opus" | "wma"
    )
    .then_some(format)
}

/// Read only corroborated format and bitrate fields, never echo a quality preference as fact.
fn actual_quality(json: &Value, url: &str) -> String {
    let parsed = Url::parse(url).ok();
    let extension = parsed
        .as_ref()
        .and_then(|u| u.path().rsplit_once('.').map(|(_, ext)| ext));
    let format = [
        json["extname"].as_str(),
        json["extName"].as_str(),
        extension,
    ]
    .into_iter()
    .flatten()
    .find_map(audio_format)
    .unwrap_or_default();
    if matches!(format.as_str(), "flac" | "wav" | "ape" | "alac") {
        return format;
    }
    ["bitrate", "bitRate", "bit_rate"]
        .iter()
        .filter_map(|k| number(&json[k]))
        .find(|n| *n > 0)
        .map(|n| {
            if n > 1000 {
                ((n as f64 / 1000.0).round() as i64).to_string()
            } else {
                n.to_string()
            }
        })
        .unwrap_or(format)
}

fn playback_flag(raw: &Value) -> Result<bool> {
    match raw {
        Value::Bool(flag) => Ok(*flag),
        _ if number(raw) == Some(0) || raw.as_f64() == Some(0.0) => Ok(false),
        _ if number(raw) == Some(1) || raw.as_f64() == Some(1.0) => Ok(true),
        _ => Err(ApiError::InvalidResponse),
    }
}

/// Keep the two endpoints in the same units. A free_part object may omit the zero start,
/// whereas an isolated try_end is insufficient to establish a playable preview interval.
fn preview_range(begin: &Value, end: &Value, implicit_zero: bool) -> Result<bool> {
    fn time(raw: &Value) -> Result<f64> {
        if raw.is_null() {
            return Ok(0.0);
        }
        raw.as_f64()
            .or_else(|| raw.as_str()?.trim().parse().ok())
            .filter(|value| value.is_finite() && *value >= 0.0)
            .ok_or(ApiError::InvalidResponse)
    }
    let start = time(begin)?;
    let stop = time(end)?;
    if start == 0.0 && stop == 0.0 {
        return Ok(false);
    }
    if stop <= start || (!implicit_zero && begin.is_null()) {
        return Err(ApiError::InvalidResponse);
    }
    Ok(true)
}

/// Neither transport success nor a valid-looking source overrides a business rejection.
/// The shared client checks challenges and session errors before consulting this guard.
pub(crate) fn playback_status(json: &Value) -> Result<()> {
    if number(&json["status"]).ok_or(ApiError::InvalidResponse)? != 1 {
        return Err(ApiError::Denied);
    }
    for layer in [json, &json["data"]] {
        if (!layer["status"].is_null() && number(&layer["status"]) != Some(1))
            || (!layer["success"].is_null() && !playback_flag(&layer["success"])?)
        {
            return Err(ApiError::Denied);
        }
        if !layer["code"].is_null() {
            let code = number(&layer["code"]).ok_or(ApiError::InvalidResponse)?;
            if !matches!(code, 0 | 1 | 200) {
                return Err(ApiError::Denied);
            }
        }
    }
    Ok(())
}

const PREVIEW_FLAGS: [&str; 11] = [
    "is_free_part",
    "isFreePart",
    "IsFreePart",
    "is_try",
    "isTry",
    "is_trial",
    "isTrial",
    "trial",
    "preview",
    "is_preview",
    "free_part",
];

/// Only the catalogue can identify a restriction on this particular song. The client
/// has checked the session and challenges, and playback_status has accepted both layers.
/// Unknown or contradictory denial shapes keep their original non-skippable error.
fn restricted_without_source(json: &Value) -> bool {
    fn empty_source(raw: &Value) -> bool {
        raw == "" || raw.as_array().is_some_and(Vec::is_empty)
    }
    if json["priv_status"].as_i64() != Some(0) || !empty_source(&json["url"]) {
        return false;
    }
    for (depth, layer) in std::iter::once(json).chain(json.get("data")).enumerate() {
        let Some(fields) = layer.as_object() else {
            return false;
        };
        if fields.contains_key("try_begin") != fields.contains_key("try_end") {
            return false;
        }
        for (key, value) in fields {
            let neutral = match key.as_str() {
                "data" => depth == 0,
                "status" | "success" | "code" => !value.is_null(),
                "priv_status" | "try_begin" | "try_end" => value.as_i64() == Some(0),
                "url" | "play_url" => empty_source(value),
                "fail_process" => empty_source(value) || number(value) == Some(0),
                "error_code" | "errcode" | "err_code" => number(value) == Some(0),
                "error" | "error_msg" | "message" | "msg" => value == "",
                "bitrate" | "bitRate" | "bit_rate" => number(value).is_some_and(|n| n >= 0),
                "extname" | "extName" | "quality" => value.is_string(),
                name if PREVIEW_FLAGS.contains(&name) => playback_flag(value) == Ok(false),
                _ => false,
            };
            if !neutral {
                return false;
            }
        }
    }
    true
}

/// Validate denials on both layers before classifying a preview. Android may skip a proven
/// preview, so ambiguous or conflicting evidence must stop playback instead of triggering a skip.
fn preview_only(json: &Value) -> Result<bool> {
    let layers = [json, &json["data"]];
    for layer in layers {
        if !layer["priv_status"].is_null() && !playback_flag(&layer["priv_status"])? {
            return Err(ApiError::Denied);
        }
        match &layer["fail_process"] {
            Value::Null => (),
            Value::Array(items) if items.is_empty() => (),
            raw if number(raw) == Some(0) || raw == "" => (),
            _ => return Err(ApiError::Denied),
        }
    }
    let mut flag = None;
    let mut ranged = false;
    for layer in layers {
        ranged |= preview_range(&layer["try_begin"], &layer["try_end"], false)?;
        for key in PREVIEW_FLAGS {
            let raw = &layer[key];
            if raw.is_null() {
                continue;
            }
            if key == "free_part" && raw.is_object() {
                if raw["end"].is_null() {
                    return Err(ApiError::InvalidResponse);
                }
                ranged |= preview_range(&raw["start"], &raw["end"], true)?;
                continue;
            }
            let preview = playback_flag(raw)?;
            if flag.is_some_and(|v| v != preview) {
                return Err(ApiError::Denied);
            }
            flag = Some(preview);
        }
    }
    if ranged && flag == Some(false) {
        return Err(ApiError::Denied);
    }
    Ok(ranged || flag == Some(true))
}

pub(crate) fn playback(json: &Value) -> Result<Playback> {
    playback_grant(json, false)
}

pub(crate) fn cloud_playback(json: &Value) -> Result<Playback> {
    playback_grant(json, true)
}

/// An incomplete success is not evidence of a permission failure. Only inspect the selected
/// source field, keeping the original host and scheme checks for every address in its list.
fn playback_url(source: &Value) -> Result<String> {
    let candidates = source
        .as_array()
        .map_or(std::slice::from_ref(source), Vec::as_slice);
    let mut problem = ApiError::InvalidResponse;
    for raw in candidates.iter().filter_map(Value::as_str) {
        if let Some(url) = https(raw) {
            return Ok(url);
        }
        if Url::parse(raw).is_ok() {
            problem = ApiError::Denied;
        }
    }
    Err(problem)
}

/// Cloud responses may put the source and its format in data or use play_url. The ordinary
/// tracker accepts only its top-level url. Both types share exactly the same permission checks.
fn playback_grant(json: &Value, cloud: bool) -> Result<Playback> {
    playback_status(json)?;
    if !cloud && restricted_without_source(json) {
        return Ok(Playback {
            access: "restricted".into(),
            url: String::new(),
            quality: String::new(),
        });
    }
    let preview = preview_only(json)?;
    let nested = cloud && json["url"].is_null() && json["play_url"].is_null();
    let media = if nested { &json["data"] } else { json };
    if preview {
        return Ok(Playback {
            url: String::new(),
            quality: actual_quality(media, ""),
            access: "preview".into(),
        });
    }
    let source = if cloud && media["url"].is_null() {
        &media["play_url"]
    } else {
        &media["url"]
    };
    let url = playback_url(source)?;
    let mut quality = actual_quality(media, &url);
    if nested && quality.is_empty() {
        quality = actual_quality(json, &url);
    }
    Ok(Playback {
        quality,
        url,
        access: "full".into(),
    })
}

fn normalized(value: &str) -> String {
    value
        .nfkc()
        .collect::<String>()
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
        .to_lowercase()
}

fn lyric_artist(name: &str) -> String {
    let name = normalized(name).replace(" / ", "、");
    match name.as_str() {
        "-" | "未知歌手" | "<unknown>" => String::new(),
        _ => name
            .split('、')
            .map(str::trim)
            .collect::<Vec<_>>()
            .join("、"),
    }
}

/// Remove only a known credit prefix. A dash or parenthesis in a version name is significant.
fn lyric_title(name: &str, artist: &str) -> String {
    let title = normalized(name);
    if !artist.is_empty() {
        for separator in [" - ", " — ", " – "] {
            if let Some((prefix, rest)) = title.split_once(separator) {
                if lyric_artist(prefix) == artist {
                    return rest.to_owned();
                }
            }
        }
    }
    title
}

/// The lyric endpoint can omit length. Compare explicit millisecond fields directly and
/// tolerate either unit for an unqualified duration only against the known recording length.
/// On the sole, label-only recommendation this last field can describe a short excerpt.
fn lyric_distance(item: &Value, length_ms: i64, label_recommendation: bool) -> Result<Option<u64>> {
    let mut worst = None;
    for field in ["duration_ms", "timelength", "timelen", "duration"] {
        let raw = &item[field];
        if raw.is_null() || raw == "" {
            continue;
        }
        let n = number(raw)
            .filter(|&value| value >= 0)
            .ok_or(ApiError::InvalidResponse)?;
        if n == 0 || length_ms <= 0 || (label_recommendation && field == "duration") {
            continue;
        }
        let mut distance = length_ms.abs_diff(n);
        if field == "duration" {
            if let Some(ms) = n.checked_mul(1000) {
                distance = distance.min(length_ms.abs_diff(ms));
            }
        }
        worst = worst.max(Some(distance));
    }
    Ok(worst)
}

/// Manual results always require compatible lengths and an unambiguous best match.
pub(crate) fn lyric_candidate(json: &Value, track: &Track) -> Result<(String, String, bool)> {
    select_lyric(json, track, false)
}

/// The recording-specific recommendation can omit both IDs and repeat the same
/// unrelated duration across every revision. Like the desktop, require both
/// labels in this case and never promote the result to an exact recording match.
pub(crate) fn lyric_recommendation(json: &Value, track: &Track) -> Result<(String, String, bool)> {
    select_lyric(json, track, true)
}

/// Only a proven recording may use provider ordering to break a tie between lyric IDs.
fn select_lyric(json: &Value, track: &Track, recommended: bool) -> Result<(String, String, bool)> {
    let items = json["candidates"]
        .as_array()
        .ok_or(ApiError::InvalidResponse)?;
    let credits = track
        .artist_credits
        .iter()
        .map(|credit| credit.name.as_str())
        .collect::<Vec<_>>()
        .join("、");
    let artist = lyric_artist(if credits.is_empty() {
        &track.artist
    } else {
        &credits
    });
    let title = lyric_title(&track.title, &artist);
    let mut valid = false;
    let mut best = None;
    let mut score = (0, false, None);
    let mut ambiguous = false;
    for item in items {
        let id = text(item, &["id"]);
        let Some(key) = item["accesskey"].as_str() else {
            continue;
        };
        if crate::api::write_id(&id).is_err()
            || key == id
            || !(1..=512).contains(&key.len())
            || !key.bytes().all(|b| b.is_ascii_graphic())
        {
            continue;
        }
        if [
            "hash",
            "song",
            "songname",
            "name",
            "singer",
            "artist",
            "singername",
        ]
        .iter()
        .any(|key| !item[key].is_null() && !item[key].is_string())
        {
            continue;
        }
        let mix = text(item, &["album_audio_id"]);
        if !item["album_audio_id"].is_null()
            && item["album_audio_id"] != ""
            && mix != "0"
            && crate::api::write_id(&mix).is_err()
        {
            continue;
        }
        let hash = text(item, &["hash"]);
        let label_recommendation = recommended
            && items.len() == 1
            && !track.hash.is_empty()
            && hash.is_empty()
            && matches!(mix.as_str(), "" | "0");
        let Ok(distance) = lyric_distance(item, track.duration_ms, label_recommendation) else {
            continue;
        };
        valid = true;
        let has_hash = !hash.is_empty() && !track.hash.is_empty();
        let has_mix =
            !matches!(mix.as_str(), "" | "0") && !matches!(track.album_audio_id.as_str(), "" | "0");
        if (has_hash && !hash.eq_ignore_ascii_case(&track.hash))
            || (has_mix && mix != track.album_audio_id)
            || distance.is_some_and(|ms| ms > 1000)
        {
            continue;
        }
        let singer = lyric_artist(&text(item, &["singer", "artist", "singername"]));
        let song = lyric_title(&text(item, &["song", "songname", "name"]), &artist);
        if (!title.is_empty() && !song.is_empty() && title != song)
            || (!artist.is_empty() && !singer.is_empty() && artist != singer)
        {
            continue;
        }
        let identity = u8::from(has_hash) + u8::from(has_mix);
        let names = !artist.is_empty() && artist == singer && !title.is_empty() && title == song;
        if identity == 0 && !names {
            continue;
        }
        let level = (identity, names, distance.map(std::cmp::Reverse));
        if level > score {
            score = level;
            best = Some((id, key));
            ambiguous = false;
        } else if level == score && identity == 0 && best.as_ref().is_some_and(|(v, _)| *v != id) {
            ambiguous = true;
        }
    }
    if !items.is_empty() && !valid {
        return Err(ApiError::InvalidResponse);
    }
    best.filter(|_| !ambiguous)
        .map(|(id, key)| (id, key.to_owned(), score.0 > 0))
        .ok_or(ApiError::NoLyrics)
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn search_normalizes_ids_duration_and_version_without_making_an_entitlement_decision() {
        let page = json!({"data":{"total":"1","lists":[{
            "FileHash":"ABCD","AlbumID":199,"MixSongID":701,"Audioid":22,
            "FileName":"示例 - 题名 (现场版).flac","Duration":"2.125","Privilege":"10",
            "Image":"http://example.kgimg.com/{size}/image.jpg"
        }]}});
        let page = track_page(&page, 0, 30, false).unwrap();
        let song = &page.tracks[0];
        assert_eq!(page.total, 1);
        assert_eq!(song.hash, "abcd");
        assert_eq!(song.album_id, "199");
        assert_eq!(song.album_audio_id, "701");
        assert_eq!(song.artist, "示例");
        assert_eq!(song.title, "题名 (现场版)");
        assert_eq!(song.duration_ms, 2125);
        assert_eq!(song.privilege, 10);
        assert_eq!(song.cover, "https://example.kgimg.com/400/image.jpg");
    }

    #[test]
    fn track_durations_prefer_valid_ms_before_flattening_wrappers() {
        for (mut row, expected) in [
            (json!({"timelen":-10,"info":{"timelen":180125}}), 180125),
            (
                json!({"duration":20,"info":{"timelength":2},"song":{"timelen":3}}),
                3,
            ),
            (json!({"duration":"0","song":{"Duration":" 1.25 "}}), 1250),
            (
                json!({"timelen":"NaN","duration":"1","base":{"duration_ms":" 555 "}}),
                555,
            ),
            (json!({"base":{"audio_info":{"duration_128":7}}}), 7),
            (json!({"base":{"Duration":0.012}}), 12),
            (
                json!({"audio_info":{},"song":{"audio_info":{"timelength":900}}}),
                900,
            ),
            (json!({"song":{"base":{"timelen":811}}}), 811),
            (json!({"deprecated":{"duration":470},"duration":9}), 470),
            (json!({"duration_ms":0.1,"TimeLength":0.1}), 100),
            (
                json!({"timelen":0,"duration":"inf","Duration":1e32,"info":{"duration":false}}),
                0,
            ),
        ] {
            row["hash"] = json!("abc");
            assert_eq!(track(&row).unwrap().duration_ms, expected, "{row}");
        }
    }

    #[test]
    fn real_dashes_in_titles_survive_while_known_credits_and_file_extensions_are_removed() {
        for (mut row, expected) in [
            (
                json!({"filename":"示例 - 版本二.flac","singername":"甲"}),
                "示例 - 版本二",
            ),
            (
                json!({"name":"示例 - 现场","singerinfo":[{"name":"乙"}]}),
                "示例 - 现场",
            ),
            (
                json!({"title":"示例 - 现场","FileName":"示例 - 现场.opus"}),
                "示例 - 现场",
            ),
            (
                json!({"title":"保留.mp3","filename":"歌手 - 曲目.ogg"}),
                "保留.mp3",
            ),
            (json!({"filename":"甲 — 题名 - 现场.OPUS"}), "题名 - 现场"),
            (json!({"name":"乙 – 测试.ape"}), "测试"),
            (
                json!({"name":"甲 - 题名.ogg","singers":["乙","甲"]}),
                "题名",
            ),
            (json!({"name":"乙 - 测试.wma","singername":"乙"}), "测试"),
            (
                json!({"title":"ONE & two - 示例","singername":"One、Two"}),
                "示例",
            ),
            (
                json!({"song_name":"甲 feat. 乙 – 示例","authors":[{"name":"乙"},{"name":"甲"}]}),
                "示例",
            ),
            (
                json!({"audio_name":"甲、丙 - 示例","singers":["甲","乙"]}),
                "甲、丙 - 示例",
            ),
            (
                json!({"songname":"甲 - 测试 - 现场","artist":"甲"}),
                "测试 - 现场",
            ),
            (json!({"songname":"甲 - 现场"}), "甲 - 现场"),
        ] {
            row["hash"] = json!("abc");
            assert_eq!(track(&row).unwrap().title, expected, "{row}");
        }
    }

    #[test]
    fn song_pages_must_come_from_a_single_explicit_public_recording() {
        let page = "https://www.kugou.com/song/example.html";
        let row = json!({"songname":"示例","album_audio_id":23,"share_url":page});
        for field in ["share_url", "shareUrl", "shareurl", "share"] {
            let mut alias = json!({"album_audio_id":23});
            alias[field] = if field == "share" {
                json!({"url":page})
            } else {
                json!(page)
            };
            assert_eq!(public_track(&alias).unwrap().official_page, page);
        }
        let data = json!({"data":{"songlist":[row]}});
        assert_eq!(
            public_track_page(&data, 0, 50, true).unwrap().tracks[0].official_page,
            page
        );
        assert_eq!(
            playlist_page(&data, "abc", 0, 50).unwrap().tracks[0].official_page,
            page
        );
        assert!(track_page(&data, 0, 50, false).unwrap().tracks[0]
            .official_page
            .is_empty());
        let other = "https://www.kugou.com/mixsong/abcd21.html";
        let alternate = json!({"hash":"a".repeat(32),"share":{"url":other}});
        assert_eq!(public_track(&alternate).unwrap().official_page, other);
        for invalid in [
            json!({"song":row,"share_url":page}),
            json!({"info":row}),
            json!({"source":"Cloud","share_url":page,"album_audio_id":23}),
            json!({"source":" cloud ","share_url":page,"album_audio_id":23}),
            json!({"source":"local","share_url":page,"album_audio_id":23}),
            json!({"cloudName":"private","share_url":page,"album_audio_id":23}),
            json!({"cloud_name":"private","share_url":page,"album_audio_id":23}),
            json!({"uri":"content://sample/id","share_url":page,"album_audio_id":23}),
            json!({"shareurl":false,"share_url":page,"album_audio_id":23}),
            json!({"cloud_audio_id":"3","share_url":page,"album_audio_id":23}),
            json!({"share_url":other,"shareUrl":page,"album_audio_id":23}),
            json!({"url":page,"cover":page,"album_audio_id":23}),
            json!({"share_url":page,"hash":"invalid"}),
        ] {
            assert!(public_track(&invalid).unwrap().official_page.is_empty());
        }
    }

    #[test]
    fn raw_public_pages_reject_redirects_paths_queries_and_media() {
        for value in [
            "http://www.kugou.com/song/s1.html",
            "https://user@www.kugou.com/song/demo.html",
            "https://www.kugou.com.evil.invalid/song/demo.html",
            "https://www.kugou.com/song/demo.html?token=test",
            "https://www.kugou.com/song/demo.html#share",
            "https://www.kugou.com/song/demo.html\n",
            "https://www.kugou.com/song/12345678901.html",
            "https://www.kugou.com/song/0123456789abcdef0123456789abcdef.html",
            "https://www.kugou.com/song/demo%2fcloud.html",
            "https://www.kugou.com/song/demo.mp3",
            "https://www.kugou.com/audio/../song/abc.html",
            "https://www.kugou.com/cloud/abc.html",
            "https://www.kugou.com/song/archive.flac.html",
        ] {
            let song = public_track(&json!({"album_audio_id":"23","shareUrl":value})).unwrap();
            assert!(song.official_page.is_empty());
        }
    }

    #[test]
    fn albuminfo_name_is_a_display_fallback_and_share_fields_are_not_imported() {
        let mut row = json!({
            "songname":"样本 (现场版)", "album_audio_id":22,
            "singername":"歌手", "albuminfo":{"name":" 合辑 "}
        });
        let original = track(&row).unwrap();
        assert_eq!(original.album, "合辑");
        assert!(original.album_id.is_empty());
        row["share_url"] = json!("https://www.kugou.com/song/example.html");
        row["shareUrl"] = json!("https://example.invalid/private");
        row["shareurl"] = json!("https://example.invalid/audio");
        row["share"] = json!({"url":"https://example.invalid/private"});
        assert_eq!(track(&row).unwrap(), original);
        row["base"] = json!({"album_name":"曲库专辑"});
        assert_eq!(track(&row).unwrap().album, "曲库专辑");
        row["album_info"] = json!({"album_name":"正式专辑"});
        assert_eq!(track(&row).unwrap().album, "正式专辑");
        row["album_name"] = json!("首选专辑");
        assert_eq!(track(&row).unwrap().album, "首选专辑");
    }

    #[test]
    fn album_pages_refuse_mismatched_ancestors_before_inheriting_an_id() {
        let songs = json!([{"base":{"album_audio_id":19,"audio_name":"样本"}}]);
        for response in [
            json!({"status":1,"data":{"album_id":8,"songs":songs,"total":1}}),
            json!({"albumId":8,"data":{"album_id":"7","list":songs}}),
            json!({"data":{"AlbumID":8,"data":{"album_id":7,"songs":songs}}}),
            json!({"data":{"album_id":7,"albumid":8,"songs":[]}}),
            json!({"result":{"AlbumId":"8","songs":songs}}),
            json!({"album_id":true,"songs":songs}),
        ] {
            assert!(matches!(
                album_page(&response, 7, 0, 50),
                Err(ApiError::InvalidResponse)
            ));
        }
        for row in [
            json!({"album_audio_id":19,"AlbumID":7,"album_id":8}),
            json!({"album_audio_id":19,"album_id":8,"base":{"album_id":9}}),
            json!({"album_audio_id":19,"song":{"albumId":8},"info":{"albumid":9}}),
            json!({"album_audio_id":19,"album_info":{"album_id":8,"id":9}}),
        ] {
            let response = json!({"data":{"album_id":7,"songs":[row]}});
            assert!(album_page(&response, 7, 0, 50).is_err());
        }
    }

    #[test]
    fn albums_keep_original_releases_and_only_fill_unknown_ids_from_the_request() {
        let response = json!({
            "id":99,"total":53,"data":{"albumId":"7","data":{
                "count":3,"album_id":0,"info":[{"id":300}],
                "songs":[
                    {"id":9,"album_id":"0","album_audio_id":19,"author_id":32},
                    {"album_id":0,"song":{"album_audio_id":20,"base":{"album_id":"8"}}},
                    {"album_audio_id":21,"album_info":{"id":"9"},"AlbumID":9}
                ]
            }},
            "result":{"album_id":8,"total":400}
        });
        let page = album_page(&response, 7, 50, 50).unwrap();
        assert_eq!((page.total, page.estimated), (53, false));
        let ids: Vec<_> = page.tracks.iter().map(|s| s.album_id.as_str()).collect();
        assert_eq!(ids, ["7", "8", "9"]);
        for response in [
            json!({"list":[{"album_audio_id":19}]}),
            json!({"data":{"albumid":" ","items":[{"album_audio_id":19,"album_id":null}]}}),
            json!({"result":{"songs":[{"album_audio_id":19,"albumid":""}]}}),
        ] {
            let page = album_page(&response, 7, 0, 50).unwrap();
            assert_eq!(page.tracks[0].album_id, "7");
            assert!(page.estimated);
        }
    }

    #[test]
    fn rank_page_checks_the_requested_chart_and_explicit_historical_issue() {
        let rows = json!([{"base":{"album_audio_id":19,"audio_name":"样本"}}]);
        for response in [
            json!({"data":{"rank_id":7,"rank_cid":45,"songlist":rows,"total":1}}),
            json!({"rankid":8,"data":{"rank_id":7,"rank_cid":44,"songlist":rows}}),
            json!({"data":{"rank_cid":43,"data":{"rank_cid":44,"songlist":rows}}}),
            json!({"result":{"rank_cid":0,"songlist":rows}}),
            json!({"data":{"rank_id":"7","rankid":8,"songlist":rows}}),
            json!({"rank_cid":"2026-01-01","songlist":rows}),
            json!({"data":{"rank_cid":{"id":44},"songlist":rows}}),
            json!({"data":{"rank_cid":"45","songlist":[]}}),
        ] {
            assert!(matches!(
                rank_page(&response, 7, 44, 0, 50),
                Err(ApiError::InvalidResponse)
            ));
        }
        let wrong_chart = json!({"data":{"rank_id":"8","songlist":rows}});
        assert!(rank_page(&wrong_chart, 7, 0, 0, 50).is_err());
    }

    #[test]
    fn rank_page_accepts_current_or_unstated_issues_and_ignores_unrelated_ids() {
        let rows = json!([{"rank_id":1,"rank_cid":12,"base":{"album_audio_id":19}}]);
        for (response, period) in [
            (
                json!({"data":{"rank_id":7,"rank_cid":"45","songlist":rows}}),
                0,
            ),
            (json!({"data":{"rank_cid":0,"songlist":rows}}), 0),
            (
                json!({"data":{"rankid":"7","data":{"rank_cid":44,"songlist":rows}}}),
                44,
            ),
            (json!({"rank_cid":"44","result":{"songlist":rows}}), 44),
            (
                json!({"data":{"id":2,"date":"2026-01-01","vol":5,"volid":7,"songlist":rows}}),
                44,
            ),
            (
                json!({"data":{"songlist":rows},"result":{"rank_cid":45,"rank_id":8}}),
                44,
            ),
        ] {
            let page = rank_page(&response, 7, period, 0, 50).unwrap();
            assert_eq!(page.tracks[0].album_audio_id, "19");
        }
        let wrapped = json!({"rankid":7,"total":51,"data":{"data":{"count":1,"songlist":rows}}});
        let page = rank_page(&wrapped, 7, 0, 50, 50).unwrap();
        assert_eq!((page.total, page.estimated), (51, false));
    }

    #[test]
    fn ranks_use_songlist_and_preserve_short_millisecond_values() {
        let page = json!({"data":{"info":[{"hash":"ignored"}],"songlist":[{
            "audio_info":{"hash_128":"XYZ","duration_128":2900},
            "album_info":{"album_id":42,"album_name":"合辑"},"duration":2900,
            "authors":[{"author_name":"甲"},{"author_name":"乙"}]
        }]}});
        let page = track_page(&page, 0, 10, true).unwrap();
        let song = &page.tracks[0];
        assert_eq!(song.duration_ms, 2900);
        assert_eq!(song.hash, "xyz");
        assert_eq!(song.album_id, "42");
        assert_eq!(song.artist, "甲、乙");
        assert_eq!(song.album, "合辑");
        assert!(track_page(&json!({"data":{"info":[]}}), 0, 10, true).is_err());
    }

    #[test]
    fn empty_pages_must_not_truncate_a_known_total() {
        let invalid = json!({"data":{"total":901,"lists":[]}});
        assert!(track_page(&invalid, 900, 100, false).is_err());
        let empty = json!({"data":{"total":0,"lists":[]}});
        assert!(track_page(&empty, 0, 100, false).unwrap().tracks.is_empty());
        let full = json!({"data":{"lists":[{"hash":"A"},{"hash":"B"}]}});
        assert_eq!(track_page(&full, 0, 2, false).unwrap().total, 3);
        assert!(track_page(&json!({"data":{}}), 0, 100, false).is_err());
        assert!(track_page(&json!({"data":{"lists":[null]}}), 0, 100, false).is_err());
    }

    #[test]
    fn selected_list_totals_survive_wrappers_and_take_precedence_over_count() {
        let rows = json!([{"hash":"one","fileid":"1"}]);
        for data in [
            json!({"data":{"data":{"list":rows,"total":80}}}),
            json!({"result":{"list":rows,"total_count":"80"},"count":1}),
            json!({"data":{"list":rows,"count":1},"total":80}),
            json!({"data":{"data":rows,"count":1},"total_count":"80"}),
            json!({"data":{"count":1,"data":{"list":rows,"total":"80"}}}),
            json!({"data":{"list":rows,"total":80},"result":{"list":[],"total":0}}),
            json!({"result":{"list":rows,"count":"80"}}),
        ] {
            let page = playlist_page(&data, "abc", 0, 50).unwrap();
            assert!(!page.confirmed_empty);
            assert_eq!(
                (page.total, page.estimated, page.tracks.len()),
                (80, false, 1)
            );
        }
        let ranks = json!({"data":{"data":{"songlist":rows,"count":1}},"total":80});
        let page = track_page(&ranks, 0, 50, true).unwrap();
        assert_eq!((page.total, page.estimated), (80, false));
        let cards = json!({"data":{"special_recommend":{"special_list":[
            {"global_collection_id":"abc","name":"示例"}
        ],"total":80},"count":1}});
        let page = collections(&cards, 0, 30, CollectionKind::Playlist).unwrap();
        assert_eq!((page.total, page.estimated, page.raw_count), (80, false, 1));
    }

    #[test]
    fn missing_is_distinct_from_malformed_or_contradictory_list_totals() {
        let row = json!({"hash":"sample"});
        for bad in [
            json!({"data":{"data":{"list":[],"total":80}}}),
            json!({"result":{"list":[row],"total":80},"total":81}),
            json!({"data":{"data":{"list":[row],"count":1,"total":{}}}}),
            json!({"result":{"list":[row],"total_count":true}}),
            json!({"data":{"list":[row],"count":"oops"}}),
            json!({"data":{"list":[row],"total":-1}}),
            json!({"list":[row],"total":2147483648_i64}),
        ] {
            assert!(matches!(
                playlist_page(&bad, "abc", 0, 50),
                Err(ApiError::InvalidResponse)
            ));
        }
        let unknown = json!({"data":{"list":[row],"total":null},"result":{"total":90}});
        let page = playlist_page(&unknown, "abc", 0, 50).unwrap();
        assert_eq!((page.total, page.estimated), (1, true));
    }

    #[test]
    fn estimated_counts_separate_a_full_last_page_from_an_explicit_next_item() {
        let page = json!({"data":{"lists":[{"hash":"A"},{"hash":"B"}]}});
        let full = track_page(&page, 0, 2, false).unwrap();
        assert_eq!((full.total, full.estimated), (3, true));
        let end = track_page(&json!({"data":{"lists":[]}}), 2, 2, false).unwrap();
        assert_eq!((end.total, end.estimated), (2, true));
        let short = track_page(&page, 0, 3, false).unwrap();
        assert_eq!((short.total, short.estimated), (2, true));
        let mut known = page;
        known["data"]["count"] = json!("3");
        let exact = track_page(&known, 0, 2, false).unwrap();
        assert_eq!((exact.total, exact.estimated), (3, false));
        let mut catalogue = json!({"data":{"special_recommend":{"list":[
            {"global_collection_id":"abc","name":"示例"}
        ]}}});
        let first = collections(&catalogue, 0, 1, CollectionKind::Playlist).unwrap();
        assert_eq!((first.total, first.estimated), (2, true));
        catalogue["data"]["special_recommend"]["total"] = json!(1);
        let exact = collections(&catalogue, 0, 1, CollectionKind::Playlist).unwrap();
        assert_eq!((exact.total, exact.estimated), (1, false));
    }

    #[test]
    fn public_playlist_pages_check_the_selected_lists_global_id_before_returning_rows() {
        let song = json!({"album_audio_id":5,"name":"示例","gid":"song","listid":11});
        let response = json!({
            "global_collection_id":"42", "listid":19,
            "data":{"gid":42,"data":{"GlobalCollectionID":"42","songs":[song]}},
            "result":{"gid":"unrelated","songs":[]}
        });
        let page = playlist_page(&response, "42", 0, 50).unwrap();
        assert_eq!(page.tracks[0].album_audio_id, "5");
        assert!(!page.confirmed_empty);
        for invalid in [
            json!({"gid":"other","data":{"songs":[song]}}),
            json!({"data":{"globalCollectionId":"other","data":{"info":[song]}}}),
            json!({"data":{"data":{"GlobalCollectionId":"other","list":[song]}}}),
            json!({"result":{"global_collection_id":"42","gid":"other","files":[song]}}),
            json!({"gid":false,"data":[song]}),
            json!({"data":{"is_pri":1,"songs":[song]}}),
            json!({"data":{"gid":"other","songs":[{"fileid":7,"shield":1}]}}),
        ] {
            for start in [0, 50] {
                assert!(matches!(
                    playlist_page(&invalid, "42", start, 50),
                    Err(ApiError::InvalidResponse)
                ));
            }
        }
        // An empty continuation can complete an estimated list and publish earlier pages.
        let tail = json!({"data":{"gid":"other","songs":[]}});
        assert!(matches!(
            playlist_page(&tail, "42", 50, 50),
            Err(ApiError::InvalidResponse)
        ));
    }

    #[test]
    fn account_playlist_pages_bind_only_the_accounts_list_id_including_zero() {
        let song = json!({"album_audio_id":5,"name":"示例","listid":77});
        for valid in [
            json!({"listId":"0","data":{"listid":0,"data":{"list_id":"0","info":[song]}}}),
            json!({"data":{"gid":"other","list_create_listid":9,"files":[song]},"result":{"listid":9}}),
        ] {
            let page = account_playlist_page(&valid, 0, 0, 100).unwrap();
            assert_eq!(page.tracks[0].album_audio_id, "5");
        }
        let padded = json!({"list_id":" 7 ","data":{"listid":"07","files":[song]}});
        assert!(account_playlist_page(&padded, 7, 0, 100).is_ok());
        for invalid in [
            json!({"listid":0,"data":{"files":[song]}}),
            json!({"data":{"listId":7,"data":{"list_id":"08","songs":[song]}}}),
            json!({"result":{"listid":"7","listId":8,"list":[song]}}),
            json!({"data":{"list_id":false,"songs":[song]}}),
            json!({"listid":8,"data":[]}),
        ] {
            for start in [0, 100] {
                assert!(matches!(
                    account_playlist_page(&invalid, 7, start, 100),
                    Err(ApiError::InvalidResponse)
                ));
            }
        }
        let other = json!({"data":{"listid":7,"info":[]}});
        assert!(account_playlist_page(&other, 0, 0, 100).is_err());
        assert!(account_playlist_page(&other, 7, 0, 100).is_ok());
    }

    #[test]
    fn only_public_first_pages_with_explicit_zero_can_confirm_a_clear() {
        for response in [
            json!({"status":1,"data":{"songs":[],"total":0}}),
            json!({"status":"1","error_code":0,"data":{"info":[],"count":0,"total":"0"}}),
            json!({"status":1,"data":{"data":{"list":[],"gid":"abc"},"total_count":0}}),
            json!({"status":1,"result":{"songs":[],"success":true},"total_count":"0"}),
            json!({"status":1,"data":{"songs":[],"info":[],"total":0,"has_more":false,
                "begin_idx":0,"shield":"0","global_collection_id":"abc","is_pri":0}}),
        ] {
            let read = |start| playlist_page(&response, "abc", start, 50).unwrap();
            let empty = read(0);
            assert!(empty.confirmed_empty);
            assert!(empty.tracks.is_empty() && !empty.estimated && empty.total == 0);
            assert!(!read(50).confirmed_empty);
            assert!(!track_page(&response, 0, 50, false).unwrap().confirmed_empty);
            let public = public_track_page(&response, 0, 50, false).unwrap();
            assert!(!public.confirmed_empty);
        }
    }

    #[test]
    fn end_of_pagination_does_not_prove_a_clear() {
        for response in [
            json!({"status":1,"data":{"songs":[]}}),
            json!({"status":1,"data":{"songs":[],"count":0}}),
            json!({"status":1,"data":{"info":[],"count":"0","total":null}}),
            json!({"status":1,"data":{"list":[],"count":0},"result":{"total":0}}),
            json!({"status":1,"data":[],"total":0}),
            json!({"status":1,"data":{"items":[],"total":0}}),
            json!({"status":1,"data":{"songs":[],"total":"-0"}}),
            json!({"data":{"songs":[],"total":0}}),
        ] {
            let page = playlist_page(&response, "abc", 0, 50).unwrap();
            assert!(page.tracks.is_empty() && page.total == 0 && !page.confirmed_empty);
        }
        let missing = json!({"status":1,"data":{"total":0}});
        assert!(playlist_page(&missing, "abc", 0, 50).is_err());
    }

    #[test]
    fn conflicting_or_restricted_empty_playlists_never_replace_saved_rows() {
        let empty = json!({"status":1,"data":{"info":[],"total":0}});
        for (key, value) in [
            ("count", json!(3)),
            ("has_more", json!(true)),
            ("more", json!("1")),
            ("begin_idx", json!(50)),
            ("error", json!("unavailable")),
            ("global_collection_id", json!("other")),
            ("is_public", json!(false)),
            ("is_pri", json!(1)),
            ("shield", json!("1")),
            ("songs", json!([{"hash":"sample"}])),
            ("file_list", json!([{"shield":1,"fileid":23}])),
            ("items", json!([null])),
            ("songs", json!({})),
            ("data", json!({"status":0})),
            ("result", json!({"success":false})),
        ] {
            let mut response = empty.clone();
            response["data"][key] = value;
            let page = playlist_page(&response, "abc", 0, 50).unwrap();
            assert!(!page.confirmed_empty, "{key}");
        }
        for result in [
            json!({"total_count":20}),
            json!({"songs":[{"fileid":23,"shield":1}]}),
            json!({"success":false}),
            json!({"error_code":20017}),
        ] {
            let mut response = empty.clone();
            response["result"] = result;
            assert!(
                !playlist_page(&response, "abc", 0, 50)
                    .unwrap()
                    .confirmed_empty
            );
        }
        let conflict = json!({"status":1,"data":{"songs":[],"total":0},"total_count":1});
        assert!(playlist_page(&conflict, "abc", 0, 50).is_err());
    }

    #[test]
    fn hidden_public_occurrence_keeps_its_slot_and_cannot_enter_other_lists() {
        let rows = (0..50)
            .map(|i| {
                if i == 26 {
                    json!({"fileid":177,"shield":1})
                } else {
                    json!({"fileid":151+i,"album_audio_id":1000+i,"name":"示例","shield":0})
                }
            })
            .collect::<Vec<_>>();
        let data = json!({"data":{"total":952,"info":rows}});
        let page = playlist_page(&data, "abc", 150, 50).unwrap();
        assert!(!page.confirmed_empty);
        assert_eq!(
            (page.tracks.len(), page.total, page.estimated),
            (50, 952, false)
        );
        assert_eq!(page.tracks[25].album_audio_id, "1025");
        assert_eq!(page.tracks[27].album_audio_id, "1027");
        assert_eq!(page.tracks.iter().filter(|r| r.unavailable).count(), 1);
        let hidden = &page.tracks[26];
        assert!(hidden.unavailable && !hidden.vip);
        assert_eq!(hidden.file_id, "177");
        assert_eq!((hidden.duration_ms, hidden.privilege), (0, -1));
        assert!(hidden.artist_credits.is_empty());
        for value in [
            &hidden.hash,
            &hidden.album_audio_id,
            &hidden.album_id,
            &hidden.title,
            &hidden.artist,
            &hidden.album,
            &hidden.cover,
        ] {
            assert!(value.is_empty());
        }
        assert!(matches!(
            track_page(&data, 150, 50, false),
            Err(ApiError::InvalidResponse)
        ));
        let data = json!({"data":[{"fileid":"12","shield":"1"}]});
        let short = playlist_page(&data, "abc", 100, 1).unwrap();
        assert_eq!(
            (short.tracks.len(), short.total, short.estimated),
            (1, 102, true)
        );
        assert!(short.tracks[0].unavailable);
    }

    #[test]
    fn a_missing_identity_is_not_a_public_playlist_placeholder() {
        for invalid in [
            json!({"fileid":12}),
            json!({"shield":1}),
            json!({"shield":0,"fileid":12}),
            json!({"shield":true,"fileid":12}),
            json!({"shield":2,"fileid":12}),
            json!({"shield":1,"id":12}),
            json!({"shield":1,"fileid":0}),
            json!({"shield":1,"fileid":" 12"}),
            json!({"shield":1,"fileid":"012"}),
            json!({"shield":1,"fileid":"9007199254740992"}),
            json!({"shield":1,"fileid":12,"hash":"unverified"}),
        ] {
            let mixed = json!({"data":{"info":[{"hash":"sample"},invalid],"total":2}});
            assert!(matches!(
                playlist_page(&mixed, "abc", 0, 50),
                Err(ApiError::InvalidResponse)
            ));
        }
    }

    #[test]
    fn search_cards_use_the_query_list_and_leave_recommendations_to_discovery() {
        use CollectionKind::*;
        let hit = json!({"global_collection_id":"hit","name":"搜索样本","song_count":4});
        let other = json!({"global_collection_id":"other","name":"推荐样本"});
        let response = json!({"data":{
            "lists":[hit],"list":[],"info":[],"total":1,
            "special_recommend":{"special_list":[other]}
        }});
        let page = search_collections(&response, 0, 50, Playlist).unwrap();
        assert_eq!(page.items[0].id, "hit");
        assert_eq!(page.search_captions, ["4 首歌曲"]);
        assert_eq!((page.total, page.raw_count, page.estimated), (1, 1, false));
        let discovery = collections(&response, 0, 50, Playlist).unwrap();
        assert_eq!(discovery.items[0].id, "other");
        let only_recommendations = json!({"data":{"special_recommend":{"list":[other]}}});
        assert!(search_collections(&only_recommendations, 0, 50, Playlist).is_err());

        for (kind, row) in [
            (Album, json!({"AlbumID":7,"AlbumName":"专辑样本"})),
            (Artist, json!({"AuthorId":7,"AuthorName":"歌手样本"})),
        ] {
            let data = json!({"data":{"list":[row],"info":[],"total":51},
                "result":{"lists":[],"total":0}});
            let page = search_collections(&data, 50, 50, kind).unwrap();
            assert_eq!(page.items[0].id, "7");
            assert_eq!((page.raw_count, page.total), (1, 51));
        }
    }

    #[test]
    fn search_preserves_explicit_empty_pages_and_rejects_broken_primary_arrays() {
        let wrong = json!({"AlbumID":8,"AlbumName":"旁支","album_audio_id":1});
        let mut response = json!({"data":{"lists":[],"info":[wrong],"total":0}});
        let cards = |data: &Value| search_collections(data, 0, 30, CollectionKind::Album);
        assert_eq!(cards(&response).unwrap().raw_count, 0);
        assert!(search_tracks(&response, 0, 30).unwrap().tracks.is_empty());
        assert!(lyric_matches(&response, 0, 30).unwrap().tracks.is_empty());
        response["data"]["total"] = json!(1);
        assert!(cards(&response).is_err());
        response["data"]["lists"] = json!({"broken":true});
        assert!(cards(&response).is_err());
        assert!(search_tracks(&response, 0, 30).is_err());
        assert!(lyric_matches(&response, 0, 30).is_err());
    }

    #[test]
    fn song_and_match_search_keep_their_own_envelope_and_pagination() {
        let row = json!({"album_audio_id":9,"songname":"样本","Lyric":"标签"});
        let other = json!({"album_audio_id":8,"songname":"旁支"});
        let response = json!({"data":{"lists":null,"list":[row,row],"total_count":52},
            "result":{"lists":[other],"total":1}});
        let songs = search_tracks(&response, 50, 50).unwrap();
        let matches = lyric_matches(&response, 50, 50).unwrap();
        for page in [&songs, &matches] {
            assert_eq!(
                (page.tracks.len(), page.total, page.estimated),
                (2, 52, false)
            );
            assert!(page.tracks.iter().all(|song| song.album_audio_id == "9"));
        }
        assert!(songs.search_captions.is_empty());
        assert_eq!(matches.search_captions, ["标签", "标签"]);
        for data in [
            json!({"data":{"data":{"info":[row]},"total":1}}),
            json!({"result":{"songs":[row],"total":1}}),
            json!({"data":[row],"total":1}),
        ] {
            let page = search_tracks(&data, 0, 1).unwrap();
            assert_eq!((page.total, page.estimated), (1, false));
        }
    }

    #[test]
    fn search_captions_follow_retained_occurrences_without_polluting_catalogue_pages() {
        let data = json!({"data":{"lists":[
            {"AlbumName":"缺少 ID", "SingerName":"被过滤"},
            {"AlbumID":6, "AlbumName":"合辑", "SingerName":" <em>测试</em> \n 乐队 "},
            {"AlbumID":6, "AlbumName":"合辑", "author_name":"署名二"},
            {"AlbumID":7, "AlbumName":"另一张", "SingerName":"另一张", "intro":"https://example.invalid"}
        ]}});
        let result = search_collections(&data, 0, 4, CollectionKind::Album).unwrap();
        assert_eq!(result.search_captions, ["测试 乐队", "署名二", ""]);
        assert_eq!(
            (result.items.len(), result.raw_count, result.total),
            (3, 4, 5)
        );
        assert!(collections(&data, 0, 4, CollectionKind::Album)
            .unwrap()
            .search_captions
            .is_empty());
        let artist =
            json!({"data":{"lists":[{"AuthorId":1,"author_name":"测试", "Intro":"介绍"}]}});
        assert_eq!(
            search_collections(&artist, 0, 5, CollectionKind::Artist)
                .unwrap()
                .search_captions,
            ["介绍"]
        );
    }

    #[test]
    fn public_search_metadata_uses_typed_credits_and_only_available_counts() {
        use CollectionKind::*;
        let row = json!({"singers":[{"id":1,"name":"甲"},{"id":2,"name":"乙"}],"singer":"甲"});
        assert_eq!(card_caption(&row, Album, "样本"), "甲、乙");
        assert_eq!(card_caption(&json!({"singer":"丙"}), Album, "样本"), "丙");
        assert_eq!(
            card_caption(&json!({"AudioCount":12,"AlbumCount":2}), Artist, "样本"),
            "12 首歌曲 · 2 张专辑"
        );
        assert_eq!(
            card_caption(&json!({"AudioCount":0,"AlbumCount":-1}), Artist, "样本"),
            "0 首歌曲"
        );
        assert_eq!(
            card_caption(&json!({"song_count":"22"}), Playlist, "样本"),
            "22 首歌曲"
        );
        assert_eq!(
            card_caption(
                &json!({"song_count":"bad","play_count":999}),
                Playlist,
                "样本"
            ),
            ""
        );
    }

    #[test]
    fn match_hints_are_bounded_plain_text_and_do_not_change_track_validation() {
        let data = json!({"data":{"lists":[
            {"album_audio_id":42,"songname":"测试","Lyric":"<em>标记</em>一"},
            {"album_audio_id":42,"songname":"测试","Lyric":"<a>错误</a>"},
            {"album_audio_id":43,"songname":"测试","Lyric":"😀".repeat(120)},
            {"album_audio_id":44,"songname":"测试","lyric":"忽略未声明字段"}
        ]}});
        let result = lyric_matches(&data, 0, 10).unwrap();
        assert_eq!(
            result.search_captions,
            vec![
                "标记一".to_string(),
                String::new(),
                "😀".repeat(96) + "…",
                String::new()
            ]
        );
        assert_eq!(result.tracks.len(), 4);
        assert!(public_track_page(&data, 0, 10, false)
            .unwrap()
            .search_captions
            .is_empty());
        assert!(lyric_matches(&json!({"lists":[{"Lyric":"无身份"}]}), 0, 10).is_err());
    }

    #[test]
    fn collection_does_not_promote_account_ids() {
        let payload = json!({"data":{"lists":[
            {"listid":"4","specialname":"无全局 ID"},
            {"global_collection_id":"private","is_pri":1,"name":"私有"},
            {"global_collection_id":"x","gid":"other","name":"冲突"},
            {"listid":"5","global_collection_id":"g_7","specialname":"公开"}
        ]}});
        let page = collections(&payload, 0, 30, CollectionKind::Playlist).unwrap();
        assert_eq!(page.items.len(), 1);
        assert_eq!((page.raw_count, page.total, page.estimated), (4, 4, true));
        let full = collections(&payload, 0, 4, CollectionKind::Playlist).unwrap();
        assert_eq!((full.raw_count, full.total, full.estimated), (4, 5, true));
        let exact = collections(
            &json!({"data":{"total":44,"info":[
                {"userid":88,"name":"非歌手"},{"AuthorId":12,"AuthorName":"示例"}
            ]}}),
            30,
            2,
            CollectionKind::Artist,
        )
        .unwrap();
        assert_eq!(
            (
                exact.items.len(),
                exact.raw_count,
                exact.total,
                exact.estimated
            ),
            (1, 2, 44, false)
        );
        assert_eq!(page.items[0].id, "g_7");
        assert!(!valid_collection_id("../private"));
        let mixed = json!({"data":{"lists":[{
            "AlbumID":77,"AlbumName":"合辑","AuthorId":42,"AuthorName":"乐团","userid":20
        }]}});
        let artist = collections(&mixed, 0, 30, CollectionKind::Artist).unwrap();
        assert_eq!(artist.items[0].id, "42");
        assert_eq!(artist.items[0].title, "乐团");
        let album = collections(&mixed, 0, 30, CollectionKind::Album).unwrap();
        assert_eq!(album.items[0].id, "77");
        assert_eq!(album.items[0].title, "合辑");
    }

    #[test]
    fn catalogue_needs_audio_info_besides_identity_and_cannot_substitute_a_variant() {
        let base = json!({"album_audio_id":61, "album_id":42, "audio_id":712});
        let row =
            json!({"base":base,"audio_info":{"hash":"A".repeat(32),"hash_320":"B".repeat(32)}});
        let detail_row = detail(&json!({"data":[row]}), 61, 42).unwrap();
        assert_eq!(detail_row.track.hash, "a".repeat(32));
        assert!(!detail_row.instrumental);
        for item in [
            json!({"base":base}),
            json!({"base":base,"audio_info":{"hash_320":"B".repeat(32)}}),
            json!({"base":base,"audio_info":{"hash":"bad"}}),
        ] {
            assert_eq!(
                detail(&json!({"data":[item]}), 61, 42),
                Err(ApiError::InvalidResponse)
            );
        }
    }

    #[test]
    fn only_the_verified_recording_language_can_confirm_an_instrumental() {
        let hash = "a".repeat(32);
        let mut row = json!({"base":{"album_audio_id":61,"album_id":42,"language":" 纯音乐 "},
            "audio_info":{"hash":hash}, "album_info":{"language":"纯音乐"}});
        let other =
            json!({"base":{"album_audio_id":63,"language":"纯音乐"},"audio_info":{"hash":hash}});
        let read = |item: &Value| detail(&json!({"data":[other,item]}), 61, 42).unwrap();
        assert!(read(&row).confirms_instrumental(&hash.to_uppercase(), 42));
        assert!(!read(&row).confirms_instrumental(&"b".repeat(32), 42));
        for language in [
            Value::Null,
            json!("国语"),
            json!("非纯音乐"),
            json!(9),
            json!(["纯音乐"]),
        ] {
            row["base"]["language"] = language;
            assert!(!read(&row).instrumental);
        }
    }

    #[test]
    fn catalogue_lookup_requires_one_consistent_release_and_does_not_use_recording_ids() {
        let row = json!({"entity_id":61, "base":{"hash":"A".repeat(32), "album_id":"42"}});
        let response = json!({"data":[{"entity_id":55, "hash":"b".repeat(32)}, row]});
        let item = detail(&response, 61, 42).unwrap();
        assert_eq!(item.track.hash, "a".repeat(32));
        assert_eq!(item.track.album_id, "42");
        assert_eq!(detail(&response, 61, 0).unwrap(), item);
        for invalid in [
            json!({"data":[{"audio_id":61, "hash":"b".repeat(32)}]}),
            json!({"data":[{"entity_id":61, "album_id":13, "hash":"b".repeat(32)}]}),
            json!({"data":[{"entity_id":61, "album_id":42, "base":{"album_id":13}}]}),
            json!({"data":[{"entity_id":77, "base":{"album_audio_id":61}}]}),
            json!({"data":[row, {"album_audio_id":61, "hash":"b".repeat(32)}]}),
        ] {
            assert_eq!(detail(&invalid, 61, 42), Err(ApiError::InvalidResponse));
        }
    }

    #[test]
    fn permissions_override_links_and_url_schemes() {
        let mut sample = json!({"status":1,"quality":"flac","bitrate":"320000","url":["http://example.kugou.com/fixture"]});
        let result = playback(&sample).unwrap();
        assert_eq!(result.access, "full");
        assert_eq!(result.quality, "320");
        assert_eq!(
            actual_quality(
                &json!({"quality":"flac"}),
                "https://sample.kugou.com/a?file=.flac"
            ),
            ""
        );
        assert_eq!(
            actual_quality(&json!({"extName":" FLAC ","bitRate":952000}), ""),
            "flac"
        );
        assert!(result.url.starts_with("https://"));
        sample["is_free_part"] = json!(1);
        let result = playback(&sample).unwrap();
        assert_eq!(result.access, "preview");
        assert!(result.url.is_empty());
        sample["priv_status"] = json!(0);
        assert!(matches!(playback(&sample), Err(ApiError::Denied)));
        for url in [
            "content://source",
            "file:///tmp",
            "https://localhost",
            "https://notkugou.com",
            "https://user@a.kugou.com",
        ] {
            for resolve in [playback, cloud_playback] {
                assert!(matches!(
                    resolve(&json!({"status":1,"url":url})),
                    Err(ApiError::Denied)
                ));
            }
        }
    }

    #[test]
    fn explicit_catalogue_restriction_never_returns_an_address_or_an_audio_format() {
        for empty in [json!(""), json!([])] {
            let minimal = json!({"status":1,"priv_status":0,"url":empty});
            let decorated = json!({
                "status":1,"priv_status":0,"url":empty,"error_code":0,"fail_process":[],
                "extname":"flac","bitrate":320000,"quality":"high","is_free_part":0,
                "data":{"status":1,"success":true,"code":200,"priv_status":0,
                    "url":[],"play_url":"","try_begin":0,"try_end":0,"is_try":false}
            });
            for sample in [minimal, decorated] {
                crate::client::validate_response(&sample, crate::client::CATALOGUE_GRANT, None)
                    .unwrap();
                let grant = playback(&sample).unwrap();
                assert_eq!(grant.access, "restricted");
                assert!(grant.url.is_empty() && grant.quality.is_empty());
                assert!(matches!(cloud_playback(&sample), Err(ApiError::Denied)));
            }
        }
    }

    #[test]
    fn missing_or_ambiguous_catalogue_denials_are_not_skippable() {
        for sample in [
            json!({"status":1,"url":[]}),
            json!({"status":1,"priv_status":0}),
            json!({"priv_status":0,"url":[]}),
            json!({"status":1,"priv_status":0,"play_url":[]}),
            json!({"status":1,"url":[],"data":{"priv_status":0}}),
            json!({"status":1,"priv_status":0,"data":{"url":[]}}),
        ] {
            assert!(playback(&sample).is_err());
        }
        for flag in [json!("0"), json!(false), json!(null), json!(0.0), json!(1)] {
            assert!(playback(&json!({"status":1,"priv_status":flag,"url":[]})).is_err());
        }
        for data in [json!(null), json!([]), json!(false), json!("")] {
            let sample = json!({"status":1,"priv_status":0,"url":[],"data":data});
            assert!(matches!(playback(&sample), Err(ApiError::Denied)));
        }
    }

    #[test]
    fn concurrent_source_preview_or_other_failure_keeps_the_original_denial() {
        let source = "https://example.kugou.com/fixture";
        for conflict in [
            json!({"url":null}),
            json!({"url":" "}),
            json!({"url":[""]}),
            json!({"url":[null]}),
            json!({"url":false}),
            json!({"url":{}}),
            json!({"url":[source]}),
            json!({"play_url":source}),
            json!({"play_url":null}),
            json!({"status":0}),
            json!({"code":403}),
            json!({"success":false}),
            json!({"success":null}),
            json!({"error_code":20017}),
            json!({"err_code":20028}),
            json!({"errcode":500}),
            json!({"ssaCode":1}),
            json!({"message":"bad behavior"}),
            json!({"fail_process":[1]}),
            json!({"fail_process":null}),
            json!({"try_begin":0,"try_end":500}),
            json!({"try_begin":0}),
            json!({"free_part":{"start":0,"end":10}}),
            json!({"result":{"url":source}}),
        ]
        .into_iter()
        .chain(PREVIEW_FLAGS.map(|key| json!({(key):true})))
        {
            let mut sample = json!({"status":1,"priv_status":0,"url":[]});
            sample["data"] = conflict.clone();
            assert!(matches!(playback(&sample), Err(ApiError::Denied)));
            sample["data"] = json!({});
            sample
                .as_object_mut()
                .unwrap()
                .extend(conflict.as_object().unwrap().clone());
            assert!(matches!(playback(&sample), Err(ApiError::Denied)));
        }
        for conflict in [
            json!({"priv_status":1}),
            json!({"priv_status":null}),
            json!({"priv_status":"0"}),
            json!({"data":{"url":source}}),
            json!({"is_trial":"unknown"}),
        ] {
            let sample = json!({"status":1,"priv_status":0,"url":[],"data":conflict});
            assert!(matches!(playback(&sample), Err(ApiError::Denied)));
        }
    }

    #[test]
    fn failed_business_flags_never_make_a_grant_or_skippable_preview() {
        for resolve in [playback, cloud_playback] {
            for layer in [
                json!({"success":false}),
                json!({"success":"0"}),
                json!({"code":403}),
            ] {
                for preview in [false, true] {
                    let mut wrapper = json!({
                        "status":1, "success":true, "code":0, "is_trial":preview,
                        "url":"https://example.kugou.com/fixture", "data":layer
                    });
                    assert!(matches!(resolve(&wrapper), Err(ApiError::Denied)));
                    wrapper["data"] = json!({"status":1,"success":true,"code":200});
                    wrapper
                        .as_object_mut()
                        .unwrap()
                        .extend(layer.as_object().unwrap().clone());
                    assert!(matches!(resolve(&wrapper), Err(ApiError::Denied)));
                }
            }
            for invalid in [json!({"success":2}), json!({"code":[]})] {
                let row = json!({"status":1, "is_trial":true, "data":invalid});
                assert!(matches!(resolve(&row), Err(ApiError::InvalidResponse)));
            }
        }
    }

    #[test]
    fn incomplete_success_is_not_a_permission_denial_or_a_preview() {
        for resolve in [playback, cloud_playback] {
            assert!(matches!(
                resolve(&json!({"status":1})),
                Err(ApiError::InvalidResponse)
            ));
            for source in [
                json!(null),
                json!(""),
                json!("   "),
                json!(false),
                json!({"url":"https://example.kugou.com/fixture"}),
                json!([]),
                json!([null, "", 5, "invalid"]),
            ] {
                let mut sample = json!({"status":1,"url":source,"priv_status":1});
                assert!(matches!(resolve(&sample), Err(ApiError::InvalidResponse)));
                sample["is_trial"] = json!(true);
                let preview = resolve(&sample).unwrap();
                assert_eq!(preview.access, "preview");
                assert!(preview.url.is_empty());
                sample["priv_status"] = json!(0);
                assert!(matches!(resolve(&sample), Err(ApiError::Denied)));
            }
            let mut sample = json!({"status":1,"url":[null, "file:///fixture", ""]});
            assert!(matches!(resolve(&sample), Err(ApiError::Denied)));
            sample["url"] = json!([null, "https://example.kugou.com/fixture"]);
            assert_eq!(resolve(&sample).unwrap().access, "full");
        }
    }

    #[test]
    fn tracker_and_cloud_never_expose_a_source_for_any_known_preview_flag() {
        for key in [
            "is_free_part",
            "isFreePart",
            "IsFreePart",
            "is_try",
            "isTry",
            "is_trial",
            "isTrial",
            "trial",
            "preview",
            "is_preview",
            "free_part",
        ] {
            for flag in [json!(true), json!("1"), json!(1)] {
                for nested in [false, true] {
                    let mut sample = json!({
                        "status":1,"priv_status":1,"url":["https://example.kugou.com/fixture"],"data":{}
                    });
                    let layer = if nested {
                        &mut sample["data"]
                    } else {
                        &mut sample
                    };
                    layer[key] = flag.clone();
                    for resolve in [playback, cloud_playback] {
                        let grant = resolve(&sample).unwrap();
                        assert_eq!(grant.access, "preview");
                        assert!(grant.url.is_empty());
                    }
                }
            }
        }
    }

    #[test]
    fn explicit_preview_intervals_are_distinct_from_empty_ranges() {
        for info in [
            json!({"try_begin":10,"try_end":"40"}),
            json!({"try_begin":0,"try_end":0.5}),
            json!({"free_part":{"start":"0","end":30}}),
            json!({"free_part":{"end":30000}}),
        ] {
            let sample = json!({"status":1,"url":"https://example.kugou.com/fixture","data":info});
            let grant = playback(&sample).unwrap();
            assert_eq!(grant.access, "preview");
            assert!(grant.url.is_empty());
        }
        for flag in [
            json!(false),
            json!("0"),
            json!(0),
            json!({"start":0,"end":0}),
        ] {
            let sample = json!({
                "status":"1","priv_status":"1","url":"https://example.kugou.com/fixture",
                "free_part":flag,"data":{"try_begin":0,"try_end":"0","is_try":false,"fail_process":[]}
            });
            assert_eq!(playback(&sample).unwrap().access, "full");
        }
    }

    #[test]
    fn conflicting_grants_stop_instead_of_skipping_or_playing() {
        for restriction in [
            json!({"status":0}),
            json!({"priv_status":"0"}),
            json!({"fail_process":[1]}),
            json!({"fail_process":"2"}),
            json!({"is_preview":false}),
        ] {
            let sample = json!({
                "status":1,"is_free_part":true,"url":"https://example.kugou.com/fixture",
                "data":restriction
            });
            for resolve in [playback, cloud_playback] {
                assert!(matches!(resolve(&sample), Err(ApiError::Denied)));
            }
        }
        let sample = json!({
            "status":1,"priv_status":1,"is_free_part":0,"url":"https://example.kugou.com/fixture",
            "data":{"free_part":{"start":0,"end":30}}
        });
        assert!(matches!(playback(&sample), Err(ApiError::Denied)));
    }

    #[test]
    fn unresolved_playback_evidence_cannot_authorize_a_source_or_an_automatic_skip() {
        for malformed in [
            json!({"is_trial":2}),
            json!({"trial":"unknown"}),
            json!({"preview":[]}),
            json!({"free_part":{"start":10}}),
            json!({"free_part":{"end":null}}),
            json!({"free_part":{"end":"invalid"}}),
            json!({"try_end":30}),
            json!({"try_begin":40,"try_end":20}),
            json!({"try_begin":-1,"try_end":30}),
        ] {
            let sample = json!({
                "status":1,"url":"https://example.kugou.com/fixture","data":malformed
            });
            assert!(matches!(playback(&sample), Err(ApiError::InvalidResponse)));
        }
    }

    #[test]
    fn explicit_recording_wins_and_weak_lyric_names_do_not_override_versions() {
        let song = track(&json!({"hash":"ABC","title":"示例 (Live)","SingerName":"甲"})).unwrap();
        let choices = json!({"candidates":[
            {"id":"1","accesskey":"mock","song":"示例","singer":"甲"},
            {"id":"2","accesskey":"mock","song":"示例 (LIVE)","singer":"甲"},
            {"id":"3","accesskey":"mock","hash":"ABC"},
            {"id":"4","accesskey":"mock","hash":"ABC"}
        ]});
        assert_eq!(lyric_candidate(&choices, &song).unwrap().0, "3");
        assert_eq!(
            lyric_candidate(&json!({"candidates":[choices["candidates"][0]]}), &song),
            Err(ApiError::NoLyrics)
        );
        assert_eq!(
            lyric_candidate(&json!({"candidates":[]}), &song),
            Err(ApiError::NoLyrics)
        );
    }

    #[test]
    fn lyric_matching_requires_both_labels_when_no_recording_is_confirmed() {
        let song = track(&json!({
            "hash":"ABC","title":"甲、乙 — Ａ　样本（第二版）","SingerName":"甲",
            "singerinfo":[{"name":"甲"},{"name":"乙"}]
        }))
        .unwrap();
        let rejected = json!({"candidates":[
            {"id":1,"accesskey":"mock","song":"a 样本(第二版)","singer":"甲"},
            {"id":2,"accesskey":"mock","song":"a 样本(第二版)"},
            {"id":3,"accesskey":"mock","song":"a 样本","singer":"甲、乙"},
            {"id":4,"accesskey":"mock","song":"a 样本(第二版)","singer":"丙"}
        ]});
        assert_eq!(lyric_candidate(&rejected, &song), Err(ApiError::NoLyrics));
        let matching = json!({"candidates":[
            {"id":5,"accesskey":"mock","songname":"a 样本(第二版)","artist":"甲 / 乙"}
        ]});
        assert_eq!(lyric_candidate(&matching, &song).unwrap().0, "5");
        assert!(!lyric_candidate(&matching, &song).unwrap().2);
    }

    #[test]
    fn lyric_conflicts_veto_even_partial_identity_and_explicit_duration_mismatches() {
        let song = track(&json!({
            "hash":"ABC","album_audio_id":12,"title":"样本 - B","artist":"甲","timelen":90300
        }))
        .unwrap();
        let choices = json!({"candidates":[
            {"id":1,"accesskey":"mock","hash":"abc","album_audio_id":13},
            {"id":2,"accesskey":"mock","hash":"def","album_audio_id":12},
            {"id":3,"accesskey":"mock","hash":"abc","duration_ms":91301},
            {"id":4,"accesskey":"mock","hash":"abc","song":"样本"},
            {"id":5,"accesskey":"mock","album_audio_id":"12","singer":"乙"},
            {"id":6,"accesskey":"mock","song":"样本 - b","artist":"甲","duration":127000},
            {"id":7,"accesskey":"mock","hash":"abc","duration_ms":90300,"duration":125000}
        ]});
        assert_eq!(lyric_candidate(&choices, &song), Err(ApiError::NoLyrics));
        let exact = json!({"candidates":[
            {"id":7,"accesskey":"mock","hash":"Abc","duration":"90"},
            {"id":8,"accesskey":"mock","hash":"abc","album_audio_id":12,"duration_ms":91300}
        ]});
        assert_eq!(lyric_candidate(&exact, &song).unwrap().0, "8");
        assert!(lyric_candidate(&exact, &song).unwrap().2);
    }

    #[test]
    fn lyric_ties_require_a_single_version_or_better_evidence() {
        let song = track(&json!({
            "hash":"ABC","title":"样本","artist":"甲","timelen":31000
        }))
        .unwrap();
        let item = json!({"id":1,"accesskey":"mock","song":"样本","singer":"甲","duration":31500});
        let mut choices = json!({"candidates":[item,item]});
        assert_eq!(lyric_candidate(&choices, &song).unwrap().0, "1");
        choices["candidates"][1]["id"] = 2.into();
        assert_eq!(lyric_candidate(&choices, &song), Err(ApiError::NoLyrics));
        choices["candidates"][1]["duration"] = 31.into();
        assert_eq!(lyric_candidate(&choices, &song).unwrap().0, "2");
        choices["candidates"][1]["duration"] = 31500.into();
        choices["candidates"]
            .as_array_mut()
            .unwrap()
            .push(json!({"id":3,"accesskey":"mock","hash":"abc"}));
        assert_eq!(lyric_candidate(&choices, &song).unwrap().0, "3");
    }

    #[test]
    fn malformed_lyric_results_are_not_an_empty_search() {
        let song = track(&json!({"hash":"ABC"})).unwrap();
        let mut rows = json!({"candidates":[
            null, {"hash":"ABC","id":1},{"hash":"ABC","accesskey":"mock"},
            {"id":2,"accesskey":"\n","hash":"ABC"},
            {"id":3,"accesskey":"mock","hash":"ABC","duration":-1},
            {"id":4,"accesskey":"mock","hash":"ABC","album_audio_id":"oops"},
            {"id":5,"accesskey":"mock","hash":"ABC","singer":{}},
            {"id":"https://example.invalid/","accesskey":"mock","hash":"ABC"}
        ]});
        assert_eq!(
            lyric_candidate(&rows, &song),
            Err(ApiError::InvalidResponse)
        );
        assert_eq!(
            lyric_candidate(&json!({}), &song),
            Err(ApiError::InvalidResponse)
        );
        rows["candidates"][0] = json!({"hash":"abc","id":"6","accesskey":"mock"});
        assert_eq!(lyric_candidate(&rows, &song).unwrap().0, "6");
    }
}
