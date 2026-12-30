/// Public artist identity paired with its own name. An empty ID permits name lookup only.
#[derive(Clone, Debug, PartialEq, uniffi::Record)]
pub struct ArtistCredit {
    pub name: String,
    #[uniffi(default = "")]
    pub id: String,
}

/// Ordered public genre and mood tags for one catalogue song. No listener state.
#[derive(Debug, PartialEq, uniffi::Record)]
pub struct GenreInfo {
    pub album_audio_id: String,
    pub names: Vec<String>,
}

/// Stable metadata that can be stored with a queue. The audio URL is deliberately absent.
#[derive(Clone, Debug, PartialEq, uniffi::Record)]
pub struct Track {
    pub hash: String,
    pub album_id: String,
    pub album_audio_id: String,
    pub title: String,
    pub artist: String,
    pub album: String,
    pub cover: String,
    pub duration_ms: i64,
    /// Song-level badge only. A signed-in user's entitlement is evaluated at resolve time.
    pub privilege: i32,
    /// Source entry ID. Never substitute an audio or playlist ID for this field.
    #[uniffi(default = "")]
    pub file_id: String,
    #[uniffi(default = [])]
    pub artist_credits: Vec<ArtistCredit>,
    /// A catalogue badge only. Never use this value as a playback or download decision.
    #[uniffi(default = false)]
    pub vip: bool,
    /// Explicitly hidden row in a public playlist. file_id identifies only its position in that list.
    #[uniffi(default = false)]
    pub unavailable: bool,
    /// Explicit canonical public song page only. Never an audio source or account URL.
    #[uniffi(default = "")]
    pub official_page: String,
}

/// A cloud recording keeps the original filename and owner separate from its display metadata.
#[derive(uniffi::Record)]
pub struct CloudTrack {
    pub track: Track,
    pub owner_id: String,
    pub audio_id: String,
    pub original_name: String,
}

#[derive(uniffi::Record)]
pub struct CloudPage {
    pub items: Vec<CloudTrack>,
    pub total: i32,
    #[uniffi(default = false)]
    pub estimated: bool,
}

#[derive(Debug, uniffi::Record)]
pub struct TrackPage {
    pub tracks: Vec<Track>,
    pub total: i32,
    #[uniffi(default = false)]
    pub estimated: bool,
    /// In-memory search hints only. Empty on all other pages.
    #[uniffi(default = [])]
    pub search_captions: Vec<String>,
    /// Only the public playlist's first page can confirm a complete empty snapshot.
    #[uniffi(default = false)]
    pub confirmed_empty: bool,
}

/// Both fields are issued by the same account's recommendation history service.
#[derive(uniffi::Record)]
pub struct DailyIssue {
    pub date: String,
    pub history_name: String,
}

/// The play history cursor is an opaque continuation token. Empty means there is no next page.
#[derive(uniffi::Record)]
pub struct HistoryPage {
    pub tracks: Vec<Track>,
    pub next_cursor: String,
}

/// New work by followed artists is a list of albums, not a list of playable tracks.
#[derive(uniffi::Record)]
pub struct ReleasePage {
    pub items: Vec<CollectionInfo>,
    pub next_album_id: String,
}

#[derive(Default, Debug, uniffi::Record)]
pub struct CollectionInfo {
    pub id: String,
    pub title: String,
    pub cover: String,
    /// Public playlist provenance. These IDs must never be used to edit the current account.
    #[uniffi(default = "")]
    pub owner_id: String,
    #[uniffi(default = "")]
    pub source_list_id: String,
    #[uniffi(default = "")]
    pub source_gid: String,
}

/// A complete account directory row. Only list_id addresses the current account's private list.
#[derive(Clone, uniffi::Record)]
pub struct AccountPlaylist {
    pub account_id: String,
    pub list_id: String,
    pub owner_id: String,
    pub global_id: String,
    pub title: String,
    pub cover: String,
    /// One of favorite, created, collected, unknown.
    pub kind: String,
    pub favorite_candidate: bool,
    pub can_edit: bool,
    pub can_delete: bool,
    /// Provenance of a distinct account copy. Neither ID is a write destination.
    #[uniffi(default = "")]
    pub copy_global_id: String,
    #[uniffi(default = "")]
    pub copy_source_list_id: String,
}

#[derive(Debug, uniffi::Record)]
pub struct CollectionPage {
    pub items: Vec<CollectionInfo>,
    pub total: i32,
    #[uniffi(default = false)]
    pub estimated: bool,
    /// Service rows before removing cards without the required identity. -1 for legacy callers.
    #[uniffi(default = -1)]
    pub raw_count: i32,
    /// Search-only captions are aligned with visible cards, never raw row indices.
    #[uniffi(default = [])]
    pub search_captions: Vec<String>,
}

/// Public catalogue metadata. Optional text is empty and an unavailable fan count is -1.
#[derive(Debug, Default, uniffi::Record)]
pub struct CatalogDetail {
    pub id: String,
    pub title: String,
    pub cover: String,
    pub intro: String,
    pub artist: String,
    pub publish_date: String,
    pub language: String,
    pub update_frequency: String,
    pub fans: i64,
    /// Only authors with an explicit artist identity are safe navigation targets.
    pub artists: Vec<CollectionInfo>,
}

/// Read-only fields only. No account identifiers or nested profile data enter the view.
#[derive(uniffi::Record)]
pub struct Comment {
    pub tid: String,
    pub special_id: String,
    pub author: String,
    pub content: String,
    pub time: String,
    pub reply_count: i32,
}

#[derive(uniffi::Record)]
pub struct CommentPage {
    pub items: Vec<Comment>,
    pub total: i32,
    #[uniffi(default = false)]
    pub estimated: bool,
    #[uniffi(default = [])]
    pub categories: Vec<CollectionInfo>,
    #[uniffi(default = [])]
    pub hot_words: Vec<String>,
    #[uniffi(default = "")]
    pub special_id: String,
    #[uniffi(default = None)]
    pub has_more: Option<bool>,
}

/// A short-lived login challenge. It is not a reusable session credential.
#[derive(uniffi::Record)]
pub struct QrCode {
    pub key: String,
    pub url: String,
}

/// Only a confirmed response contains bytes. The client must encrypt them before storage.
#[derive(uniffi::Record)]
pub struct QrResult {
    pub status: i32,
    pub session: Vec<u8>,
}

#[derive(Clone, uniffi::Record)]
pub struct Profile {
    pub user_id: String,
    pub nickname: String,
    pub avatar: String,
}

/// Live, editable fields of the current account. Do not log or store as a QR session.
#[derive(uniffi::Record)]
pub struct UserProfile {
    pub user_id: String,
    pub nickname: String,
    pub signature: String,
    pub sex: String,
    pub birthday: String,
    #[uniffi(default = false)]
    pub signature_known: bool,
    #[uniffi(default = false)]
    pub birthday_known: bool,
}

/// Catalogue metadata only. Even an offered variant requires an independent playback grant.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum QualityState {
    Offered,
    Restricted,
    Missing,
    Unknown,
}

/// A single preference tier. Unknown numeric fields are -1 and bitrate is in kbps.
/// No upstream messages, file hashes, access keys or URLs cross this boundary.
#[derive(Debug, PartialEq, uniffi::Record)]
pub struct QualityInfo {
    pub quality: String,
    pub state: QualityState,
    pub format: String,
    pub size_bytes: i64,
    pub bitrate: i32,
    pub privilege: i32,
    pub status: i32,
    pub pay_type: i32,
    pub fail_process: i32,
}

/// Ephemeral result for the player. Only a full grant carries a source.
#[derive(uniffi::Record)]
pub struct Playback {
    pub url: String,
    pub quality: String,
    pub access: String,
}

#[derive(uniffi::Record)]
pub struct Lyrics {
    pub id: String,
    pub lrc: String,
    /// True if the candidate supplied a matching recording ID or hash.
    pub exact_match: bool,
}

/// Keep errors safe to display. No URL, raw server message, identifier or HTTP body crosses FFI.
#[derive(Debug, PartialEq, thiserror::Error, uniffi::Error)]
pub enum ApiError {
    #[error("无法连接酷狗，请检查网络后重试")]
    Network,
    #[error("连接超时，请稍后重试")]
    Timeout,
    #[error("访问频繁，请稍后再试")]
    RateLimited,
    #[error("暂无完整播放权限，可能需要登录、会员或版权授权")]
    Denied,
    #[error("需要完成设备验证")]
    Challenge,
    #[error("暂时无法确认登录状态")]
    SessionUnconfirmed,
    #[error("登录已失效，请重新登录")]
    SessionExpired,
    #[error("操作结果未确认，请刷新核对，避免重复操作")]
    WriteUnknown,
    #[error("暂时无法修改或服务未接受此操作，请刷新核对")]
    WriteRejected,
    #[error("接口响应异常，请稍后重试")]
    InvalidResponse,
    #[error("请检查搜索词、页码或歌曲标识")]
    InvalidInput,
    #[error("暂无匹配歌词")]
    NoLyrics,
    #[error("此版本未配置在线接口")]
    Unconfigured,
    #[error("验证码不正确或已失效")]
    CodeInvalid,
    #[error("验证码已过期")]
    CodeExpired,
    #[error("手机号关联多个账号，请使用扫码登录")]
    MultipleAccounts,
    #[error("音源服务暂时不可用，请稍后重试")]
    PlaybackUnavailable,
    #[error("纯音乐，请欣赏")]
    Instrumental,
    #[error("音源连接中断，请稍后重试")]
    PlaybackConnectionInterrupted,
}

pub(crate) type Result<T> = std::result::Result<T, ApiError>;
