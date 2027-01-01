#[cfg(feature = "desktop")]
pub mod discovery;
#[path = "sources/http.rs"]
mod http;
#[path = "sources/model.rs"]
mod model;
#[path = "sources/parse.rs"]
mod parse;
#[path = "sources/playback.rs"]
mod playback;
#[cfg(all(feature = "desktop", windows))]
mod share;
#[path = "sources/source.rs"]
mod source;
#[cfg(test)]
#[path = "sources/tests.rs"]
mod tests;

use crate::Result;
#[cfg(any(feature = "desktop", feature = "mobile-streaming"))]
#[path = "sources/dlna.rs"]
pub(crate) mod dlna;

use http::endpoint;

pub(crate) use http::{checked_artwork, document, identifier, json_body, local_media, local_path};
pub use http::{client, media, send};
pub use model::{
    CheckIn, Credit, Feature, Input, Item, Kind, Logo, MediaInfo, MovieIds, RemoteProgress,
    Sidecar, Source, Target, Version,
};
pub(crate) use parse::{choose_version, subtitle_format};

#[cfg(test)]
use http::{dav_items, dav_url, local_items, local_target};
#[cfg(test)]
use parse::{dav_sidecar, display_names, fn_subtitles, item_detail, media_info};
