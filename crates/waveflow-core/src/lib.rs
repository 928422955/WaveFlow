pub mod catalog;
pub mod fn_quality;
pub mod history;
pub mod library;
pub mod metadata;
pub mod player;
pub mod relay;
pub mod search;
pub mod segments;
pub mod sources;
pub mod subtitles;

pub type Result<T> = std::result::Result<T, String>;
