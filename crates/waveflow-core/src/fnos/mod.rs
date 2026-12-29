mod client;
mod hls;
pub mod playback;
pub use client::{PlaybackOffer, compatible_manifest, compatible_quality, direct_offer};
