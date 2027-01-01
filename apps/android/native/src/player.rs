#[allow(dead_code)]
pub struct Track {
    pub stream_index: Option<u32>,
    pub external: bool,
    pub kind: String,
    pub selected: bool,
}

#[allow(dead_code)]
pub struct Snapshot {
    pub loaded: bool,
    pub seeking: bool,
    pub duration: f64,
    pub sub_enabled: bool,
    pub tracks: Vec<Track>,
    pub width: u32,
    pub height: u32,
}
