pub(crate) mod client {
    #![allow(dead_code, unexpected_cfgs)]
    include!("../../../../crates/waveflow-core/src/fnos/client.rs");
}

pub(crate) mod hls {
    #![allow(dead_code, unexpected_cfgs)]
    include!("../../../../crates/waveflow-core/src/fnos/hls.rs");
}

pub mod playback {
    #![allow(dead_code, unexpected_cfgs)]
    include!("../../../../crates/waveflow-core/src/fnos/playback.rs");
}

pub(crate) use client::{artwork_tag, native_image_request, native_logo_path};
