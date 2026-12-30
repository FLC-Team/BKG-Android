//! Account playlist identity, complete-directory checks and explicit, single-attempt writes.
use crate::{
    api::{safe_id as positive_id, write_id as safe_id},
    model::Result,
    normalize::{cover, entries, number, page_rows, text, total, valid_collection_id},
    AccountPlaylist, ApiError, BkClient, CollectionInfo, Track,
};
use serde_json::{json, Value};
use std::collections::HashSet;

const ADD_LIST: &str = "/cloudlist.service/v5/add_list";
const ADD_SONGS: &str = "/cloudlist.service/v6/add_song";
const DELETE_SONGS: &str = "/v4/delete_songs";
pub(crate) const DELETE_LIST: &str = "/v2/delete_list";
const CLOUD_LIST: &str = "cloudlist.service.kugou.com";
pub(crate) const GLOBAL_KEYS: &[&str] = &[
    "globalCollectionId",
    "global_collection_id",
    "GlobalCollectionId",
    "GlobalCollectionID",
    "gid",
];
pub(crate) const NAME_KEYS: &[&str] = &[
    "name",
    "list_name",
    "specialname",
    "special_name",
    "SpecialName",
    "collection_name",
];
pub(crate) const LIST_KEYS: &[&str] = &["listId", "listid", "list_id"];

pub(crate) fn is_write(path: &str) -> bool {
    matches!(path, ADD_LIST | ADD_SONGS | DELETE_LIST | DELETE_SONGS)
}

pub(crate) fn needs_timestamp(path: &str, data: &Value) -> bool {
    matches!(path, ADD_SONGS | DELETE_LIST) || path == ADD_LIST && data["type"] == 0
}

/// After dispatch, a lost reply cannot tell us whether the service applied the change.
pub(crate) fn write_error(error: ApiError) -> ApiError {
    match error {
        ApiError::Timeout | ApiError::Network | ApiError::InvalidResponse => ApiError::WriteUnknown,
        ApiError::Denied => ApiError::WriteRejected,
        other => other,
    }
}

/// Called after shared challenge, expiry and nonzero business error checks. HTTP 2xx is insufficient.
pub(crate) fn acknowledged(json: &Value) -> Result<()> {
    let mut accepted = json["success"] == true;
    if json["success"] == false {
        return Err(ApiError::WriteRejected);
    }
    for (key, allowed) in [("status", &[1, 200][..]), ("code", &[0, 1, 200][..])] {
        if !json[key].is_null() {
            let value = number(&json[key]).ok_or(ApiError::WriteUnknown)?;
            if !allowed.contains(&value) {
                return Err(ApiError::WriteRejected);
            }
            accepted = true;
        }
    }
    let zero_error = [json, &json["data"]].iter().any(|v| {
        ["error_code", "errcode", "err_code"]
            .iter()
            .any(|k| number(&v[k]) == Some(0))
    });
    if accepted || zero_error {
        Ok(())
    } else {
        Err(ApiError::WriteUnknown)
    }
}

fn optional_id(value: &str) -> Result<u64> {
    if value.is_empty() || value == "0" {
        Ok(0)
    } else {
        safe_id(value)
    }
}

/// Missing provenance can be supplied by public metadata. Malformed provenance must never
/// fall through to the viewer's userid or become an ownerless favorite candidate.
fn owner(row: &Value) -> Option<String> {
    let keys = [
        "list_create_userid",
        "ownerId",
        "create_userid",
        "userid",
        "user_id",
        "suid",
    ];
    let Some(value) = keys.iter().find_map(|key| row.get(key)) else {
        return Some(String::new());
    };
    let id = match value {
        Value::String(id) => id.clone(),
        Value::Number(id) => id.to_string(),
        _ => return None,
    };
    safe_id(&id).ok().map(|_| id)
}

/// A missing or damaged display name cannot establish that an entry is safe to delete.
fn valid_title(row: &Value) -> bool {
    NAME_KEYS
        .iter()
        .find_map(|key| row.get(key))
        .and_then(Value::as_str)
        .is_some_and(|name| !name.trim().is_empty() && !name.chars().any(char::is_control))
}

/// The collect protocol allows adding the source songs to the resulting account copy.
/// A subscription, a matching name, or the viewer's userid alone cannot identify that copy.
fn copy_identity(row: &Value, account: &str, list: &str, origin: &str) -> Option<(String, String)> {
    fn exact(value: &Value, id: &str) -> bool {
        value.as_str() == Some(id) || value.as_u64().is_some_and(|v| v.to_string() == id)
    }
    let source = text(row, &["list_create_listid"]);
    let copy = crate::public_playlists::global_id(row).ok()??;
    if !exact(&row["userid"], account)
        || row.get("user_id").is_some_and(|v| !exact(v, account))
        || LIST_KEYS
            .iter()
            .any(|k| row.get(k).is_some_and(|v| !exact(v, list)))
        || safe_id(&text(row, &["list_create_userid"])).is_err()
        || safe_id(&source).is_err()
        || !exact(&row["list_create_listid"], &source)
        || !exact(&row["list_create_gid"], origin)
        || !valid_collection_id(origin)
        || source == list
        || copy == origin
    {
        return None;
    }
    Some((copy, source))
}

/// Public IDs and source IDs are separate even if they happen to be numerically equal.
pub(crate) fn public_info(row: &Value, id: String, title: String) -> CollectionInfo {
    let mut source_list_id = text(row, &["list_create_listid"]);
    if source_list_id.is_empty() {
        source_list_id = text(row, LIST_KEYS);
    }
    let source_gid = text(row, &["list_create_gid"]);
    CollectionInfo {
        owner_id: owner(row).unwrap_or_default(),
        source_list_id,
        source_gid: if source_gid.is_empty() {
            id.clone()
        } else {
            source_gid
        },
        cover: cover(row),
        id,
        title,
    }
}

fn source_detail(json: &Value, id: &str) -> Result<CollectionInfo> {
    let rows = entries(json, &["info", "list", "lists", "items", "special_list"])?;
    let [row] = rows else {
        return Err(ApiError::InvalidResponse);
    };
    let returned = crate::public_playlists::global_id(row)?;
    if row.as_object().is_none_or(|object| object.is_empty())
        || owner(row).is_none()
        || (NAME_KEYS.iter().any(|k| row.get(k).is_some()) && !valid_title(row))
        || returned.is_some_and(|returned| returned != id)
    {
        return Err(ApiError::InvalidResponse);
    }
    Ok(public_info(row, id.to_owned(), text(row, NAME_KEYS)))
}

/// A detail row may omit the creator ID or the original GID. Never mix two different creators.
fn merge_source(mut detail: CollectionInfo, source: CollectionInfo) -> Result<CollectionInfo> {
    if detail.id != source.id
        || (!source.owner_id.is_empty()
            && !detail.owner_id.is_empty()
            && detail.owner_id != source.owner_id)
    {
        return Err(ApiError::WriteRejected);
    }
    if detail.title.is_empty() {
        detail.title = source.title;
    }
    if detail.owner_id.is_empty() {
        detail.owner_id = source.owner_id;
    }
    if detail.source_list_id.is_empty() {
        detail.source_list_id = source.source_list_id;
    }
    if !source.source_gid.is_empty() && source.source_gid != detail.id {
        if detail.source_gid != detail.id && detail.source_gid != source.source_gid {
            return Err(ApiError::WriteRejected);
        }
        detail.source_gid = source.source_gid;
    }
    Ok(detail)
}

#[derive(Default)]
struct Directory {
    rows: Vec<AccountPlaylist>,
    seen: HashSet<u64>,
    marked: Vec<usize>,
    ambiguous_favorite: bool,
    expected: Option<i32>,
}

impl Directory {
    /// Accept capped first pages only with a reliable total. Never infer it from list_count.
    fn append(&mut self, json: &Value, account: &str, size: i32) -> Result<Option<i32>> {
        let page = page_rows(json, &["info", "list", "lists", "items"])?;
        let raw = page.rows;
        let start = self.rows.len() as i32;
        let (value, estimated) = total(&page.layers, start, size, raw.len())?;
        let count = raw.len() as i32;
        if count > size || (!estimated && self.expected.is_some_and(|old| old != value)) {
            return Err(ApiError::InvalidResponse);
        }
        if !estimated {
            self.expected = Some(value);
        }
        for row in raw {
            let list_id = text(row, LIST_KEYS);
            let id = if list_id == "0" {
                0
            } else {
                positive_id(&list_id).map_err(|_| ApiError::InvalidResponse)?
            };
            if !self.seen.insert(id) {
                return Err(ApiError::InvalidResponse);
            }
            let owner = owner(row);
            let valid_owner = owner.is_some();
            let owner_id = owner.unwrap_or_default();
            let title = text(row, NAME_KEYS);
            let mut global_id = text(row, &["list_create_gid"]);
            if global_id.is_empty() {
                global_id = text(row, GLOBAL_KEYS);
            }
            let owned = owner_id == account;
            let kind = if owned {
                "created"
            } else if safe_id(&owner_id).is_ok() {
                "collected"
            } else {
                "unknown"
            };
            let marked = row["isFavorite"] == true
                || row["is_favorite"] == true
                || number(&row["is_favorite"]) == Some(1);
            let named = matches!(title.as_str(), "我喜欢" | "我喜欢的音乐");
            let raw_id = LIST_KEYS.iter().find_map(|key| row.get(key));
            let canonical = raw_id.is_some_and(|value| {
                value.as_str() == Some(list_id.as_str()) || value.as_u64() == Some(id)
            }) && safe_id(&list_id).is_ok();
            let reliable = canonical && valid_owner && valid_title(row);
            let eligible = reliable && (owned || owner_id.is_empty());
            if marked && eligible {
                self.marked.push(self.rows.len());
            }
            if !reliable && kind != "collected" && (marked || named) {
                self.ambiguous_favorite = true;
            }
            let (copy_global_id, copy_source_list_id) =
                if reliable && kind == "collected" && !marked && !named {
                    copy_identity(row, account, &list_id, &global_id).unwrap_or_default()
                } else {
                    Default::default()
                };
            self.rows.push(AccountPlaylist {
                account_id: account.to_owned(),
                list_id,
                owner_id,
                global_id,
                title,
                cover: cover(row),
                kind: kind.into(),
                favorite_candidate: eligible && (marked || named),
                can_edit: reliable && owned,
                can_delete: reliable && kind != "unknown" && !named && !marked,
                copy_global_id,
                copy_source_list_id,
            });
        }
        if let Some(expected) = self.expected {
            let received = start + count;
            if received == expected {
                return Ok(None);
            }
            if received > expected || count == 0 || (start > 0 && count < size) {
                return Err(ApiError::InvalidResponse);
            }
            return Ok(Some(count));
        }
        Ok((count == size).then_some(size))
    }

    /// Only the complete directory can identify a unique built-in list or verify a saved choice.
    fn finish(mut self, binding: &str) -> Vec<AccountPlaylist> {
        if self.marked.is_empty() && !self.ambiguous_favorite {
            self.marked.extend(
                self.rows
                    .iter()
                    .enumerate()
                    .filter_map(|(i, row)| (row.can_edit && row.title == "我喜欢").then_some(i)),
            );
        }
        let favorite = match self.marked.as_slice() {
            [only] if !self.ambiguous_favorite => Some(*only),
            _ => self
                .rows
                .iter()
                .position(|row| row.favorite_candidate && row.list_id == binding),
        };
        for (index, row) in self.rows.iter_mut().enumerate() {
            if row.list_id == binding {
                row.can_delete = false;
                row.copy_global_id.clear();
                row.copy_source_list_id.clear();
            }
            if Some(index) == favorite {
                row.title = "我喜欢".into();
                row.kind = "favorite".into();
                row.can_edit = true;
                row.can_delete = false;
            }
        }
        self.rows
    }
}

/// The caller's copy is not authoritative. Check ownership and identity again on the fresh row.
fn verify_target(rows: &[AccountPlaylist], target: &AccountPlaylist, deleting: bool) -> Result<()> {
    let valid = rows.iter().any(|row| {
        row.account_id == target.account_id
            && row.list_id == target.list_id
            && row.owner_id == target.owner_id
            && row.global_id == target.global_id
            && row.kind == target.kind
            && row.title == target.title
            && if deleting {
                row.can_delete && target.can_delete
            } else {
                row.can_edit && target.can_edit
            }
    });
    if valid {
        Ok(())
    } else {
        Err(ApiError::WriteRejected)
    }
}

/// Restrict the collection exception to one exact source and a freshly confirmed private
/// list ID. Ordinary edits and removals still require verify_target's full edit permission.
fn verify_copy(
    rows: &[AccountPlaylist],
    target: &AccountPlaylist,
    source: &CollectionInfo,
) -> Result<()> {
    let mut matches = rows.iter().filter(|row| {
        row.global_id == source.source_gid
            || row.global_id == source.id
            || row.global_id == target.copy_global_id
            || row.copy_global_id == target.copy_global_id
    });
    let Some(row) = matches.next() else {
        return Err(ApiError::WriteRejected);
    };
    if matches.next().is_some()
        || row.account_id != target.account_id
        || row.list_id != target.list_id
        || row.title != target.title
        || row.kind != "collected"
        || target.kind != row.kind
        || row.owner_id != source.owner_id
        || row.owner_id != target.owner_id
        || row.owner_id == row.account_id
        || row.global_id != source.source_gid
        || row.global_id != target.global_id
        || row.copy_global_id.is_empty()
        || row.copy_global_id != target.copy_global_id
        || row.copy_global_id == source.id
        || row.copy_source_list_id != target.copy_source_list_id
        || row.copy_source_list_id != source.source_list_id
        || safe_id(&row.copy_source_list_id).is_err()
        || row.copy_source_list_id == row.list_id
    {
        return Err(ApiError::WriteRejected);
    }
    Ok(())
}

fn created_id(data: &Value) -> String {
    let list_id = text(data, &["data.listid", "data.list_id", "listid", "list_id"]);
    if safe_id(&list_id).is_ok() {
        list_id
    } else {
        String::new()
    }
}

fn creation_body(name: &str, private: bool) -> Result<Value> {
    if name.trim().is_empty() || name.encode_utf16().count() > 200 {
        return Err(ApiError::InvalidInput);
    }
    Ok(json!({
        "total_ver":0, "name":name.trim(), "type":0, "source":0, "is_pri":u8::from(private),
        "list_create_gid":"", "from_shupinmv":0
    }))
}

fn collection_body(source: &CollectionInfo, uid: &str) -> Result<Value> {
    if safe_id(&source.owner_id)? == safe_id(uid)? {
        return Err(ApiError::WriteRejected);
    }
    safe_id(&source.source_list_id)?;
    if source.title.trim().is_empty() || !valid_collection_id(&source.source_gid) {
        return Err(ApiError::InvalidInput);
    }
    Ok(json!({
        "total_ver":0, "name":source.title, "type":1, "source":1, "is_pri":0,
        "list_create_userid":source.owner_id, "list_create_listid":source.source_list_id,
        "list_create_gid":source.source_gid, "from_shupinmv":0
    }))
}

fn song_body(list_id: &str, tracks: &[Track]) -> Result<Value> {
    safe_id(list_id)?;
    if !(1..=1000).contains(&tracks.len()) {
        return Err(ApiError::InvalidInput);
    }
    let data = tracks
        .iter()
        .map(|track| {
            let hash = &track.hash;
            if track.unavailable
                || track.title.trim().is_empty()
                || track.title.encode_utf16().count() > 1000
                || !(1..=128).contains(&hash.len())
                || !hash
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-'))
            {
                return Err(ApiError::InvalidInput);
            }
            Ok(json!({
                "number":1, "name":track.title, "hash":hash, "size":0, "sort":0, "timelen":0,
                "bitrate":0, "album_id":optional_id(&track.album_id)?,
                "mixsongid":optional_id(&track.album_audio_id)?
            }))
        })
        .collect::<Result<Vec<_>>>()?;
    Ok(
        json!({"listid":list_id,"list_ver":0,"type":0,"slow_upload":1,"scene":"false;null","data":data}),
    )
}

fn removal_body(list_id: &str, file_ids: &[String]) -> Result<Value> {
    safe_id(list_id)?;
    if !(1..=1000).contains(&file_ids.len()) {
        return Err(ApiError::InvalidInput);
    }
    let mut seen = HashSet::new();
    let data = file_ids
        .iter()
        .map(|id| {
            let id = safe_id(id)?;
            if !seen.insert(id) {
                return Err(ApiError::InvalidInput);
            }
            Ok(json!({"fileid":id}))
        })
        .collect::<Result<Vec<_>>>()?;
    Ok(json!({"listid":list_id, "data":data, "type":0, "list_ver":0}))
}

impl BkClient {
    async fn read_directory(&self, binding: &str) -> Result<Vec<AccountPlaylist>> {
        let account = self.require_account()?;
        let mut directory = Directory::default();
        let mut size = 30;
        for page in 1..=1000 {
            let json = self.directory_page(page, size).await?;
            match directory.append(&json, &account.profile.user_id, size)? {
                Some(next_size) => size = next_size,
                None => return Ok(directory.finish(binding)),
            }
        }
        Err(ApiError::InvalidResponse)
    }

    /// Hold the current binding from directory verification through dispatch. Never queue a
    /// duplicate mutation behind an in-flight write or retry one after a failed acknowledgment.
    async fn edit_target(
        &self,
        target: AccountPlaylist,
        path: &'static str,
        body: Value,
        copy_from: Option<CollectionInfo>,
    ) -> Result<()> {
        let account = self.require_account()?;
        let _write = account
            .writing
            .try_lock()
            .map_err(|_| ApiError::WriteRejected)?;
        if target.account_id != account.profile.user_id {
            return Err(ApiError::WriteRejected);
        }
        let binding = account.favorite_binding.lock().await;
        let rows = self.read_directory(&binding).await?;
        match copy_from {
            Some(source) if path == ADD_SONGS => verify_copy(&rows, &target, &source)?,
            Some(_) => return Err(ApiError::WriteRejected),
            None => verify_target(&rows, &target, path == DELETE_LIST)?,
        }
        let router = (path != ADD_SONGS).then_some(CLOUD_LIST);
        self.call(path, router, json!({}), Some(body)).await?;
        Ok(())
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl BkClient {
    /// Load every page before exposing edit flags. Supply a saved manual choice for this user only.
    pub async fn playlist_directory(
        &self,
        bound_favorite_id: String,
    ) -> Result<Vec<AccountPlaylist>> {
        let account = self.require_account()?;
        if !bound_favorite_id.is_empty() {
            safe_id(&bound_favorite_id)?;
        }
        let mut binding = account.favorite_binding.lock().await;
        let rows = self.read_directory(&bound_favorite_id).await?;
        *binding = bound_favorite_id;
        Ok(rows)
    }

    /// Public metadata only. The creator's list ID cannot address a private account playlist.
    pub async fn playlist_source(&self, id: String) -> Result<CollectionInfo> {
        let data = self.public_playlist_info(&id).await?;
        source_detail(&data, &id)
    }

    /// Create a playlist once. A confirmed response can omit the new account-local ID.
    pub async fn create_playlist(&self, name: String, is_private: bool) -> Result<String> {
        let account = self.require_account()?;
        let _write = account
            .writing
            .try_lock()
            .map_err(|_| ApiError::WriteRejected)?;
        let body = creation_body(&name, is_private)?;
        let data = self.call(ADD_LIST, None, json!({}), Some(body)).await?;
        Ok(created_id(&data))
    }

    /// Resolve the public source and avoid re-collecting an existing account entry.
    pub async fn collect_playlist(&self, source: CollectionInfo) -> Result<String> {
        let account = self.require_account()?;
        let _write = account
            .writing
            .try_lock()
            .map_err(|_| ApiError::WriteRejected)?;
        let detail = merge_source(self.playlist_source(source.id.clone()).await?, source)?;
        let body = collection_body(&detail, &account.profile.user_id)?;
        let rows = self.read_directory("").await?;
        if let Some(existing) = rows
            .iter()
            .find(|row| row.global_id == detail.id || row.global_id == detail.source_gid)
        {
            if existing.kind != "collected"
                || existing.owner_id != detail.owner_id
                || safe_id(&existing.list_id).is_err()
            {
                return Err(ApiError::WriteRejected);
            }
            return Ok(existing.list_id.clone());
        }
        let data = self.call(ADD_LIST, None, json!({}), Some(body)).await?;
        Ok(created_id(&data))
    }

    /// Add up to 1000 catalogue records to an owned or confirmed favorite playlist.
    pub async fn add_playlist_songs(
        &self,
        target: AccountPlaylist,
        songs: Vec<Track>,
    ) -> Result<()> {
        let body = song_body(&target.list_id, &songs)?;
        self.edit_target(target, ADD_SONGS, body, None).await
    }

    /// Append a checked batch of missing public songs to its distinct account copy only.
    pub async fn add_collected_songs(
        &self,
        target: AccountPlaylist,
        source: CollectionInfo,
        songs: Vec<Track>,
    ) -> Result<()> {
        let body = song_body(&target.list_id, &songs)?;
        self.edit_target(target, ADD_SONGS, body, Some(source))
            .await
    }

    /// Remove occurrences by the account playlist's fileid, never by song hash or mixsongid.
    pub async fn remove_playlist_songs(
        &self,
        target: AccountPlaylist,
        file_ids: Vec<String>,
    ) -> Result<()> {
        let body = removal_body(&target.list_id, &file_ids)?;
        self.edit_target(target, DELETE_SONGS, body, None).await
    }

    /// Delete a personal playlist or cancel a collection. System candidates are protected.
    pub async fn delete_playlist(&self, target: AccountPlaylist) -> Result<()> {
        let body = json!({"listid":safe_id(&target.list_id)?, "total_ver":0, "type":1});
        self.edit_target(target, DELETE_LIST, body, None).await
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{account_protocol::CloudEnvelope, normalize::track};
    use base64::{engine::general_purpose::STANDARD, Engine};

    fn directory(rows: Value, binding: &str) -> Vec<AccountPlaylist> {
        let mut state = Directory::default();
        let data = json!({"data":{"info":rows,"list_count":88,"collect_count":55}});
        assert_eq!(state.append(&data, "11", 30), Ok(None));
        state.finish(binding)
    }

    #[test]
    fn directory_does_not_treat_collected_owner_or_local_id_as_edit_authority() {
        let rows = directory(
            json!([
                {"listid":1,"userid":11,"list_create_userid":22,"is_favorite":1,"name":"我喜欢"},
                {"listid":2,"list_create_userid":"11","name":"我喜欢","is_def":2},
                {"listid":3,"userid":11,"name":"个人"},
                {"listid":4,"name":"未知"},
                {"listid":5,"list_create_userid":22,"global_collection_id":"copy","list_create_gid":"public","name":"收藏"},
                {"listid":0,"userid":11,"name":"只读"}
            ]),
            "1",
        );
        assert_eq!(rows[0].kind, "collected");
        assert!(!rows[0].can_edit && !rows[0].favorite_candidate);
        assert_eq!(rows[1].kind, "favorite");
        assert!(rows[1].can_edit && !rows[1].can_delete);
        assert_eq!(rows[2].kind, "created");
        assert!(rows[2].can_edit && rows[2].can_delete);
        assert_eq!(rows[3].kind, "unknown");
        assert!(!rows[3].can_edit && !rows[3].can_delete);
        assert_eq!(rows[4].kind, "collected");
        assert_eq!(rows[4].global_id, "public");
        assert!(rows[4].can_delete && !rows[4].can_edit);
        assert!(!rows[5].can_edit && !rows[5].can_delete);
        assert_eq!(verify_target(&rows, &rows[4], true), Ok(()));
        let mut forged = rows[4].clone();
        forged.can_edit = true;
        assert_eq!(
            verify_target(&rows, &forged, false),
            Err(ApiError::WriteRejected)
        );
        let mut stale = rows[2].clone();
        stale.owner_id = "22".into();
        assert_eq!(
            verify_target(&rows, &stale, true),
            Err(ApiError::WriteRejected)
        );
        let mut foreign = rows[2].clone();
        foreign.account_id = "22".into();
        assert_eq!(
            verify_target(&rows, &foreign, false),
            Err(ApiError::WriteRejected)
        );
    }

    #[test]
    fn collection_addition_requires_a_separate_unambiguous_account_copy() {
        let raw = json!({
            "listid":7,"userid":11,"list_create_userid":22,"list_create_listid":42,
            "global_collection_id":"copy","list_create_gid":"origin","name":"收藏"
        });
        let source = public_info(&raw, "origin".into(), "原歌单".into());
        let rows = directory(json!([raw]), "");
        let target = &rows[0];
        assert_eq!(target.copy_source_list_id, "42");
        assert_eq!(target.copy_global_id, "copy");
        assert!(!target.can_edit);
        assert_eq!(
            verify_target(&rows, target, false),
            Err(ApiError::WriteRejected)
        );
        assert_eq!(verify_copy(&rows, target, &source), Ok(()));
        for (key, value) in [
            ("userid", Value::Null),
            ("userid", json!(33)),
            ("user_id", json!(33)),
            ("list_create_userid", json!(33)),
            ("list_create_listid", json!(7)),
            ("list_create_listid", json!(43)),
            ("list_create_gid", json!("different")),
            ("global_collection_id", json!("origin")),
            ("global_collection_id", Value::Null),
            ("global_collection_id", json!("other-copy")),
            ("list_id", json!(8)),
            ("is_favorite", json!(1)),
            ("gid", json!("conflict")),
        ] {
            let mut changed = raw.clone();
            changed[key] = value;
            let fresh = directory(json!([changed]), "");
            assert_eq!(
                verify_copy(&fresh, target, &source),
                Err(ApiError::WriteRejected),
                "{key}"
            );
        }
        let bound = directory(json!([raw]), "7");
        assert_eq!(
            verify_copy(&bound, target, &source),
            Err(ApiError::WriteRejected)
        );
        let mut duplicate = raw.clone();
        duplicate["listid"] = json!(8);
        let ambiguous = directory(json!([raw, duplicate]), "");
        assert_eq!(
            verify_copy(&ambiguous, target, &source),
            Err(ApiError::WriteRejected)
        );
    }

    #[test]
    fn malformed_provenance_titles_and_ambiguous_favorites_are_read_only() {
        let rows = directory(
            json!([
                {"listid":1,"list_create_userid":{},"userid":11,"name":"异常来源","is_favorite":1},
                {"listid":2,"list_create_userid":"011","userid":11,"name":"异常来源"},
                {"listid":3,"userid":11,"name":" "},
                {"listid":4,"userid":22,"name":123},
                {"listid":5,"userid":11,"name":[],"list_name":"后备名"},
                {"listid":6,"userid":11,"is_favorite":1},
                {"listid":7,"userid":11,"name":"我喜欢"}
            ]),
            "1",
        );
        assert!(rows[..6]
            .iter()
            .all(|row| !row.can_edit && !row.can_delete && !row.favorite_candidate));
        assert!(rows.iter().all(|row| row.kind != "favorite"));
        assert!(rows[6].favorite_candidate && !rows[6].can_delete);
        assert!(source_detail(
            &json!({"data":[{"list_create_userid":null,"userid":11}]}),
            "g"
        )
        .is_err());
    }

    #[test]
    fn noncanonical_ids_are_never_used_to_change_a_playlist() {
        let rows = directory(
            json!([
                {"listid":"01","userid":11,"name":"可浏览"},
                {"listid":" 2 ","userid":11,"name":"可浏览"}
            ]),
            "",
        );
        assert!(rows.iter().all(|row| !row.can_edit && !row.can_delete));
        assert_eq!(created_id(&json!({"data":{"listid":"03"}})), "");
        let item = track(&json!({"hash":"abc","name":"示例"})).unwrap();
        assert!(song_body("01", &[item]).is_err());
        assert!(removal_body("01", &["1".into()]).is_err());
        assert!(removal_body("1", &["02".into()]).is_err());
        assert!(removal_body("1", &["2".into(), "2".into()]).is_err());
        assert_eq!(optional_id("0"), Ok(0));
        assert!(optional_id("03").is_err());
    }

    #[test]
    fn favorites_are_identified_after_all_pages_and_explicit_marker_wins() {
        let mut state = Directory::default();
        let first = json!({"data":{"info":[{"listid":1,"userid":11,"name":"我喜欢"}],"total":2}});
        let second = json!({"data":{"info":[{"listid":2,"userid":11,"name":"我喜欢"}]}});
        assert_eq!(state.append(&first, "11", 30), Ok(Some(1)));
        assert_eq!(state.append(&second, "11", 1), Ok(None));
        let duplicates = state.finish("");
        assert!(duplicates
            .iter()
            .all(|row| row.favorite_candidate && row.kind != "favorite" && !row.can_delete));
        let chosen = directory(
            json!([
                {"listid":1,"userid":11,"name":"我喜欢"},
                {"listid":2,"userid":11,"name":"我喜欢"}
            ]),
            "2",
        );
        assert_eq!(chosen[1].kind, "favorite");
        assert_eq!(
            verify_target(&chosen, &chosen[1], true),
            Err(ApiError::WriteRejected)
        );
        let marked = directory(
            json!([
                {"listid":1,"is_favorite":"1","name":"我喜欢的音乐"},
                {"listid":2,"userid":11,"name":"我喜欢"}
            ]),
            "2",
        );
        assert_eq!(marked[0].kind, "favorite");
        assert_eq!(marked[0].title, "我喜欢");
        assert!(marked[0].can_edit);
        assert!(!marked[1].can_delete);
        let stale = directory(json!([{"listid":1,"userid":11,"name":"个人"}]), "1");
        assert_eq!(stale[0].kind, "created");
        assert!(!stale[0].can_delete);
    }

    #[test]
    fn directory_uses_capped_page_size_until_the_nested_total_is_complete() {
        let mut state = Directory::default();
        let first = json!({"data":{"count":1,"data":{"info":[{"listid":1}],"total":2}}});
        assert_eq!(state.append(&first, "11", 30), Ok(Some(1)));
        let last = json!({"result":{"info":[{"listid":2}],"count":1},"total":2});
        assert_eq!(state.append(&last, "11", 1), Ok(None));
        assert_eq!(state.finish("").len(), 2);
    }

    #[test]
    fn partial_repeated_or_changing_directories_fail_closed() {
        for next in [
            json!({"data":{"info":[]}}),
            json!({"data":{"info":[{"listid":1}]}}),
            json!({"data":{"info":[{"listid":3}],"count":4}}),
            json!({"data":{"info":[{}]}}),
            json!({"data":{"info":{}}}),
        ] {
            let mut state = Directory::default();
            let data = json!({"data":{"info":[{"listid":1}],"count":2}});
            assert_eq!(state.append(&data, "11", 30), Ok(Some(1)));
            assert_eq!(state.append(&next, "11", 1), Err(ApiError::InvalidResponse));
        }
        let mut state = Directory::default();
        assert_eq!(
            state.append(&json!({"info":[{"listid":1}]}), "11", 1),
            Ok(Some(1))
        );
        assert_eq!(state.append(&json!({"info":[]}), "11", 1), Ok(None));
    }

    #[test]
    fn creation_and_collection_use_distinct_flags_and_creator_identifiers() {
        let private = creation_body("  新建  ", true).unwrap();
        assert_eq!(private["name"], "新建");
        assert_eq!(private["is_pri"], 1);
        assert_eq!(private["source"], 0);
        assert_eq!(private["type"], 0);
        assert!(needs_timestamp(ADD_LIST, &private));
        assert!(creation_body(" ", false).is_err());
        assert!(creation_body(&"音".repeat(201), false).is_err());
        let data = json!({"data":{"info":[{"listid":9,"list_create_listid":12,"userid":11,
            "list_create_userid":22,"global_collection_id":"g","name":"示例"}]}});
        let source = source_detail(&data, "g").unwrap();
        assert!(source_detail(&data, "wrong").is_err());
        assert!(source_detail(&json!({"data":[{"gid":"g","is_pri":1}]}), "g").is_err());
        assert!(source_detail(
            &json!({"data":[{"gid":"g","global_collection_id":"other"}]}),
            "g"
        )
        .is_err());
        assert!(source_detail(&json!({"data":{"info":[{},{}]}}), "g").is_err());
        let body = collection_body(&source, "11").unwrap();
        assert_eq!(body["type"], 1);
        assert_eq!(body["source"], 1);
        assert_eq!(body["list_create_listid"], "12");
        assert_eq!(body["list_create_userid"], "22");
        assert_eq!(body["list_create_gid"], "g");
        assert!(!needs_timestamp(ADD_LIST, &body));
        assert_eq!(collection_body(&source, "22"), Err(ApiError::WriteRejected));
        assert_eq!(created_id(&json!({"data":{"list_id":15}})), "15");
        assert_eq!(created_id(&json!({"listid":"16"})), "16");
        assert_eq!(created_id(&json!({"data":{"list_create_listid":12}})), "");
    }

    #[test]
    fn source_completion_preserves_origin_and_rejects_mixed_owners() {
        let preview = || {
            public_info(
                &json!({"list_create_gid":"origin","list_create_userid":11}),
                "g".into(),
                "示例".into(),
            )
        };
        let data = json!({"data":[{"list_create_listid":43}]});
        let detail = merge_source(source_detail(&data, "g").unwrap(), preview()).unwrap();
        assert_eq!(detail.source_gid, "origin");
        assert_eq!(detail.owner_id, "11");
        assert_eq!(detail.source_list_id, "43");
        let changed = json!({"data":[{"list_create_userid":12,"list_create_listid":43}]});
        assert!(matches!(
            merge_source(source_detail(&changed, "g").unwrap(), preview()),
            Err(ApiError::WriteRejected)
        ));
    }

    #[test]
    fn additions_preserve_delimiters_and_removals_require_entry_ids() {
        let a =
            track(&json!({"hash":"A","songname":"A, B | C","album_id":13,"mxid":99,"fileid":42}))
                .unwrap();
        let body = song_body("12", std::slice::from_ref(&a)).unwrap();
        assert_eq!(body["listid"], "12");
        assert_eq!(body["data"][0]["name"], "A, B | C");
        assert_eq!(body["data"][0]["mixsongid"], 99);
        assert_eq!(body["data"][0]["album_id"], 13);
        assert!(body["data"][0].get("fileid").is_none());
        let mut hidden = a.clone();
        hidden.unavailable = true;
        assert_eq!(
            song_body("12", &[a.clone(), hidden]),
            Err(ApiError::InvalidInput)
        );
        assert!(needs_timestamp(ADD_SONGS, &body));
        assert!(song_body("1", &[]).is_err());
        assert!(song_body("1", &vec![a; 1001]).is_err());
        assert!(removal_body("0", &["1".into()]).is_err());
        for bad in ["", "0", "-1", "1.5", "a_hash", "9007199254740992", "2,3"] {
            assert!(removal_body("12", &[bad.into()]).is_err());
        }
        let remove = removal_body("12", &["42".into(), "43".into()]).unwrap();
        assert_eq!(remove["data"], json!([{"fileid":42},{"fileid":43}]));
        assert!(!needs_timestamp(DELETE_SONGS, &remove));
    }

    #[test]
    fn playlist_deletion_sends_base64_and_receives_binary() {
        let data = json!({"listid":23,"total_ver":0,"type":1});
        assert!(needs_timestamp(DELETE_LIST, &data));
        let context = CloudEnvelope::new().unwrap();
        let base64_body = context.playlist_body(&data).unwrap();
        let binary = STANDARD.decode(base64_body).unwrap();
        let plain = context.response(&binary).unwrap();
        assert_eq!(serde_json::from_slice::<Value>(&plain).unwrap(), data);
        for failure in [
            ApiError::Network,
            ApiError::Timeout,
            ApiError::InvalidResponse,
        ] {
            assert_eq!(write_error(failure), ApiError::WriteUnknown);
        }
        assert_eq!(
            write_error(ApiError::SessionUnconfirmed),
            ApiError::SessionUnconfirmed
        );
    }

    #[test]
    fn guest_mutations_are_rejected_before_transport() {
        let client = BkClient::new("example".into());
        let target = directory(json!([{"listid":1,"userid":11,"name":"示例"}]), "")
            .pop()
            .unwrap();
        tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap()
            .block_on(async {
                assert_eq!(
                    client.create_playlist("示例".into(), false).await,
                    Err(ApiError::Denied)
                );
                assert_eq!(
                    client.collect_playlist(CollectionInfo::default()).await,
                    Err(ApiError::Denied)
                );
                assert_eq!(
                    client.delete_playlist(target.clone()).await,
                    Err(ApiError::Denied)
                );
                let song = track(&json!({"hash":"fixture","name":"示例"})).unwrap();
                assert_eq!(
                    client.add_playlist_songs(target.clone(), vec![song]).await,
                    Err(ApiError::Denied)
                );
                assert_eq!(
                    client.remove_playlist_songs(target, vec!["9".into()]).await,
                    Err(ApiError::Denied)
                );
            });
    }
}
