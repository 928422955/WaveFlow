#[cfg(feature = "desktop")]
pub mod catalog;
#[cfg(feature = "desktop")]
pub mod disc;
#[cfg(feature = "desktop")]
pub mod fnos;
#[cfg(feature = "desktop")]
pub use fnos::playback as fn_quality;
#[cfg(feature = "desktop")]
pub mod history;
#[cfg(feature = "desktop")]
pub mod library;
#[cfg(feature = "desktop")]
mod local_audio;
#[cfg(feature = "desktop")]
pub use local_audio::local as is_local_disk_path;
#[cfg(feature = "desktop")]
pub mod metadata;
#[cfg(feature = "desktop")]
pub mod player;
#[cfg(feature = "desktop")]
pub mod relay;
#[cfg(feature = "desktop")]
pub mod search;
#[cfg(feature = "desktop")]
pub mod segments;
pub mod sources;
#[cfg(feature = "desktop")]
pub mod subtitles;

pub type Result<T> = std::result::Result<T, String>;
