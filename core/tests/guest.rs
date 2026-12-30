use bk_core::{ApiError, BkClient};

fn client() -> std::sync::Arc<BkClient> {
    let id = std::env::var("BK_TEST_INSTALLATION_ID").expect("supply a dedicated stable test UUID");
    assert!(!id.is_empty());
    BkClient::new(id)
}

/// Only metadata from the documented public chart. Never request a playback grant or audio data.
#[test]
#[ignore = "requires an explicit online run with protocol configuration"]
fn public_rank_period_metadata() {
    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap();
    runtime.block_on(async {
        let client = client();
        let id = "8888".to_owned();
        let periods = client
            .rank_periods(id.clone())
            .await
            .expect("chart periods");
        let period = periods.into_iter().next().expect("missing period");
        let tracks = client
            .rank_period(id, period.id, 1, 5)
            .await
            .expect("period tracks");
        let item = tracks
            .tracks
            .into_iter()
            .find(|item| !item.hash.is_empty())
            .expect("no identified recording");
        println!("periods=ok period_tracks=ok");
        let detail = client
            .audio(item.hash.clone())
            .await
            .expect("catalogue metadata");
        assert!(detail.hash.eq_ignore_ascii_case(&item.hash));
        // This route can return a recording with audio_id only. That is not an album_audio_id.
        assert!(!detail.title.is_empty());
        assert!(detail.duration_ms > 0);
        assert!(detail.album_audio_id.is_empty() || detail.album_audio_id.parse::<u64>().is_ok());
        println!("catalogue_metadata=ok");
    });
}

/// Manual metadata-only check. Never follow a returned media link or print catalogue identifiers.
#[test]
#[ignore = "requires an explicit online run with protocol configuration"]
fn guest_search_and_authorization() {
    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap();
    runtime.block_on(async {
        let client = client();
        let page = client
            .search("雨声".into(), 1, 20)
            .await
            .expect("catalogue lookup failed");
        let first = page
            .tracks
            .into_iter()
            .find(|v| v.privilege == 0)
            .expect("no unbadged candidate in this test sample");
        let outcome = match client.resolve(first, "128".into()).await {
            Ok(grant) => match grant.access.as_str() {
                "full" if grant.url.starts_with("https://") => "full",
                "preview" if grant.url.is_empty() => "preview",
                _ => panic!("invalid authorization contract"),
            },
            Err(ApiError::Denied) => "denied",
            Err(error) => panic!("authorization failed: {error}"),
        };
        println!("search=ok authorization={outcome}");
        let ranks = client.ranks().await.expect("ranking lookup failed");
        let rank = ranks.into_iter().next().expect("no public chart");
        let entries = client
            .rank(rank.id, 1, 5)
            .await
            .expect("ranking entries unavailable");
        assert!(!entries.tracks.is_empty());
        println!("ranks=ok rank_entries=ok");
    });
}

/// Check a single public page and its typed detail. Do not request media sources or lyrics here.
#[test]
#[ignore = "requires an explicit online run with protocol configuration"]
fn public_collections() {
    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap();
    runtime.block_on(async {
        let client = client();
        let albums = client
            .search_albums("夏日".into(), 1, 5)
            .await
            .expect("album lookup");
        let album = albums.items.into_iter().next().expect("album identity");
        let album = client.album(album.id, 1, 5).await.expect("album tracks");
        assert!(!album.tracks.is_empty());
        println!("album=ok");
        let artists = client
            .search_artists("乐团".into(), 1, 5)
            .await
            .expect("artist lookup");
        let artist = artists.items.into_iter().next().expect("artist identity");
        let artist = client.artist(artist.id, 1, 5).await.expect("artist tracks");
        assert!(!artist.tracks.is_empty());
        println!("artist=ok");
        let playlists = client
            .search_playlists("夏日".into(), 1, 5)
            .await
            .expect("playlist lookup");
        let playlist = playlists
            .items
            .into_iter()
            .next()
            .expect("playlist identity");
        let playlist = client
            .playlist(playlist.id, 1, 5)
            .await
            .expect("playlist tracks");
        assert!(!playlist.tracks.is_empty());
        println!("playlist=ok");
    })
}

/// Check only public region metadata. Empty regions are valid. Log counts, never item IDs.
#[test]
#[ignore = "requires an explicit online run with protocol configuration"]
fn new_album_regions() {
    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap();
    runtime.block_on(async {
        let client = client();
        for region in ["chn", "eur", "jpn", "kor"] {
            let page = client
                .new_albums_by_region(region.into(), 1, 30)
                .await
                .expect("new album region unavailable");
            let count = page.items.len() as i32;
            println!("region={region} received={} usable={count}", page.raw_count);
            assert!(page.raw_count >= count);
            if count == 0 {
                assert_eq!((page.raw_count, page.total), (0, 0));
            }
            assert!(page.items.iter().all(|item| {
                !item.title.is_empty()
                    && !item.id.starts_with('0')
                    && item.id.bytes().all(|b| b.is_ascii_digit())
                    && item.id.parse::<u64>().is_ok()
            }));
        }
    });
}

/// Verify that public discovery results have usable shapes. Report no returned text or user data.
#[test]
#[ignore = "requires an explicit online run with protocol configuration"]
fn discovery_pages() {
    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap();
    runtime.block_on(async {
        let client = client();
        let hot = client.hot_search().await.map(|v| !v.is_empty());
        let tips = client.suggest("春".into()).await.map(|v| !v.is_empty());
        let tags = client.playlist_tags().await.map(|v| !v.is_empty());
        let playlists = client.top_playlists("0".into(),1,30).await.map(|v| !v.items.is_empty());
        let albums = client.new_albums(1,30).await.map(|v| !v.items.is_empty());
        let tracks = client.new_songs(1,30).await;
        let comments = if let Some(id) = tracks.as_ref().ok().and_then(|p| p.tracks.first()).map(|t| &t.album_audio_id) {
            client.comments(id.clone(),1,5).await.map(|_| true)
        } else {Ok(false)};
        let songs = tracks.map(|v| !v.tracks.is_empty());
        println!("hot={hot:?} tips={tips:?} tags={tags:?} playlists={playlists:?} albums={albums:?} songs={songs:?} comments={comments:?}");
        assert!([hot,tips,tags,playlists,albums,songs,comments].into_iter().all(|r| r == Ok(true)));
    })
}
