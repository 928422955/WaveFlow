use super::*;
use std::fs;

pub(super) const STYLED:&str="[Script Info]
ScriptType: v4.00+
PlayResX: 1280
PlayResY: 720
[V4+ Styles]
Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
Style: Default,Arial,40,&H0000FF00,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,1,0,2,10,10,10,1
[Events]
Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
Dialogue: 0,0:00:00.00,0:00:09.00,Default,,0,0,0,,Styled caption
";

#[test]
#[ignore = "Windows system video and local libmpv"]
fn real_video_caption_tracks() {
    let media = PathBuf::from(std::env::var_os("WINDIR").unwrap()).join(
        "SystemApps/Microsoft.Windows.CloudExperienceHost_cw5n1h2txyewy/media/oobe-intro.mp4",
    );
    let dll = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../.local/libmpv-2.dll")
        .canonicalize()
        .unwrap();
    let mut player = Player::new(&dll, None).unwrap();
    let temp = tempfile::tempdir().unwrap();
    let plain = temp.path().join("test.srt");
    let styled = temp.path().join("test.ass");
    fs::write(&plain, "1\n00:00:00,000 --> 00:00:09,000\nPlain caption\n").unwrap();
    fs::write(&styled, STYLED).unwrap();
    player
        .open_with_pause(media.to_str().unwrap(), true)
        .unwrap();
    let start = Instant::now();
    while !player.snapshot().loaded {
        assert!(start.elapsed() < Duration::from_secs(8));
        std::thread::sleep(Duration::from_millis(20));
    }
    let text = player
        .attach_named(plain.to_str().unwrap(), "SRT", "eng")
        .unwrap();
    let ass = player
        .attach_named(styled.to_str().unwrap(), "ASS", "eng")
        .unwrap();
    assert_ne!(text, ass);
    player.control(Control::Mute(true)).unwrap();
    player.control(Control::Pause(false)).unwrap();
    for (track, expected, force) in [
        (text, "Plain caption", false),
        (ass, "Styled caption", false),
        (ass, "Styled caption", true),
        (text, "Plain caption", false),
    ] {
        player.control(Control::Subtitle(track)).unwrap();
        let action=serde_json::from_value(serde_json::json!({"type":"subStyle","value":{
            "font":"WaveFlow Missing Font","color":"#ffdd88","bold":true,"outline":2.5,"border":"#112233",
            "shadow":"#332211","offset":3,"background":"#00000000","force":force
        }})).unwrap();
        player.control(action).unwrap();
        while !player.read("sub-text").contains(expected) {
            let state = player.snapshot();
            assert!(
                !state.failed && start.elapsed() < Duration::from_secs(8),
                "{expected}: {}",
                player.read("sub-text")
            );
            std::thread::sleep(Duration::from_millis(20));
        }
        assert_eq!(
            player.read("sub-ass-override"),
            if force { "force" } else { "scale" }
        );
        assert_eq!(player.read("sid"), track.to_string());
    }
}

#[test]
#[ignore = "local libmpv"]
fn custom_caption_round_trip() {
    let dll = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../.local/libmpv-2.dll")
        .canonicalize()
        .unwrap();
    let mut player = Player::new(&dll, None).unwrap();
    let keys = caption::KEYS;
    let defaults = keys.map(|key| player.read(key));
    for force in [false, true] {
        let action = serde_json::from_value(serde_json::json!({"type":"subStyle","value":{
            "font":"Microsoft YaHei","color":"#ffdd88","bold":true,"outline":2.5,"border":"#112233",
            "shadow":"#332211","offset":3,"background":"#80000000","force":force
        }}))
        .unwrap();
        player.control(action).unwrap();
        assert_eq!(
            player.read("sub-ass-override"),
            if force { "force" } else { "scale" }
        );
        assert_eq!(player.read("sub-font"), "Microsoft YaHei");
        assert_eq!(player.read("sub-back-color"), "#80000000");
        assert_eq!(player.read("sub-outline-size").parse::<f32>().unwrap(), 2.5);
        assert_eq!(player.read("sub-shadow-offset").parse::<f32>().unwrap(), 3.);
    }
    player
        .control(Control::SubPreset(SubtitlePreset::Standard))
        .unwrap();
    assert_eq!(keys.map(|key| player.read(key)), defaults);
}
