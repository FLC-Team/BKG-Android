//! Native, device-scoped guest catalogue API. No local server or persistent URL cache.
mod account_actions;
mod account_protocol;
mod api;
mod client;
mod cooldown;
mod covers;
mod credits;
mod details;
mod discovery;
mod library;
mod lyric_language;
mod metadata;
mod model;
mod normalize;
mod personal;
mod playlists;
mod public_playlists;
mod quality;
mod registration;
mod session;
mod sms;

pub use client::BkClient;
pub use model::*;

uniffi::setup_scaffolding!();
