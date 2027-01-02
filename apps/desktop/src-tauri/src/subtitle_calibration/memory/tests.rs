use super::*;
use std::fs;

#[test]
fn persists_parameters_only_and_matches_exact_inputs() {
    let dir = tempfile::tempdir().unwrap();
    let file = dir.path().join("episode.mkv");
    let subtitle = dir.path().join("episode.srt");
    fs::write(&file, vec![1; 256_000]).unwrap();
    fs::write(&subtitle, "original cue").unwrap();
    let mut session = Session {
        owner: Some("home".into()),
        media_key: "episode-1".into(),
        local_file: Some(file.clone()),
        ..Default::default()
    };
    let key = || {
        Input::new(&session, subtitle.clone())
            .unwrap()
            .key()
            .unwrap()
    };
    let id = key();
    let path = dir.path().join("timelines.json");
    let step = serde_json::from_str(r#"{"first":{"start":10.0,"offset":1.5}}"#).unwrap();
    Store::open(path.clone()).update(&id, &[step]).unwrap();
    let stored = fs::read_to_string(&path).unwrap();
    assert!(!stored.contains("original cue") && !stored.contains("episode"));
    let mut reopened = Store::open(path.clone());
    assert_eq!(reopened.get(&id).unwrap().len(), 1);
    fs::write(&subtitle, "modified cue").unwrap();
    assert!(reopened.get(&key()).is_none());
    fs::write(&subtitle, "original cue").unwrap();
    assert_eq!(key(), id);
    session.media_key = "episode-2".into();
    let next = Input::new(&session, subtitle.clone())
        .unwrap()
        .key()
        .unwrap();
    assert_ne!(id, next);
    session.media_key = "episode-1".into();
    session.owner = Some("travel".into());
    assert_ne!(
        id,
        Input::new(&session, subtitle.clone())
            .unwrap()
            .key()
            .unwrap()
    );
    session.owner = Some("home".into());
    fs::write(file, vec![2; 256_000]).unwrap();
    assert_ne!(
        id,
        Input::new(&session, subtitle.clone())
            .unwrap()
            .key()
            .unwrap()
    );
    session.local_file = None;
    assert!(Input::new(&session, subtitle).is_none());
    reopened.update(&id, &[]).unwrap();
    assert!(Store::open(path).get(&id).is_none());
}
