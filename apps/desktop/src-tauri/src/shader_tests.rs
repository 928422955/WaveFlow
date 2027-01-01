use super::shaders::*;
use std::fs;

#[test]
fn import_limits_and_failure_isolation_survive_restart() {
    let temp = tempfile::tempdir().unwrap();
    let managed = temp.path().join("managed");
    let mut store = Library::open(managed.clone());
    let file = temp.path().join("unsupported.glsl");
    let hook = "//!HOOK MAIN\n//!BIND HOOKED\n";
    for data in [
        format!("{hook}#include \"extra.glsl\""),
        format!("{hook}{}", "x".repeat(1048576)),
        format!("{hook}\0"),
    ] {
        fs::write(&file, data).unwrap();
        assert!(store.import(&file).is_err());
    }
    let folder = temp.path().join("pack");
    fs::create_dir(&folder).unwrap();
    for index in 0..18 {
        let path = folder.join(format!("{index:02}.glsl"));
        fs::write(
            path,
            format!("{hook}//!DESC Effect {index}\nvec4 hook() {{return HOOKED_tex(HOOKED_pos);}}"),
        )
        .unwrap();
    }
    store.import(&folder).unwrap();
    let active = store.active();
    assert_eq!(active.len(), 16);
    store.disable(&active[..2]);
    let restored = Library::open(managed);
    assert_eq!(restored.list().len(), 16);
    assert_eq!(restored.active(), active[2..]);
}

#[test]
fn managed_files_are_bounded_ordered_and_persistent() {
    let dir = tempfile::tempdir().unwrap();
    let mut store = Library::open(dir.path().join("managed"));
    let file = dir.path().join("一.glsl");
    fs::write(&file, "invalid").unwrap();
    assert!(store.import(&file).is_err());
    let source = "//!HOOK MAIN\n//!BIND HOOKED\nvec4 hook(){return HOOKED_tex(HOOKED_pos);}";
    fs::write(&file, source).unwrap();
    store.import(&file).unwrap();
    store.import(&file).unwrap();
    assert_eq!(store.list().len(), 1);
    fs::write(dir.path().join("B.hook"), format!("{source}\n")).unwrap();
    store.import(dir.path()).unwrap();
    assert_eq!(store.list().len(), 2);
    store.edit(1, "up").unwrap();
    store.edit(1, "toggle").unwrap();
    assert!(store.edit(2, "remove").is_err());
    let mut restored = Library::open(dir.path().join("managed"));
    assert_eq!(restored.list()[0].name, "B.hook");
    assert_eq!(restored.active().len(), 1);
    restored.edit(0, "remove").unwrap();
    assert_eq!(restored.active().len(), 0);
}
