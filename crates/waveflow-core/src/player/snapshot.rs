use super::Snapshot;
use crate::Result;
use serde::Serialize;
use serde_json::{Map, Value};

/// 首次或基准不匹配时返回完整快照；同一会话可只返回变化字段。
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SnapshotReply {
    pub revision: u64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub base_revision: Option<u64>,
    #[serde(flatten)]
    pub fields: Map<String, Value>,
}

/// 保存上一次快照的序列化结果，用于比较变化和清理已消失的可选字段。
#[derive(Default)]
pub struct SnapshotCache {
    revision: u64,
    last: Option<Map<String, Value>>,
}

impl SnapshotCache {
    pub fn reply(&mut self, snapshot: &Snapshot, base: Option<u64>) -> Result<SnapshotReply> {
        let Value::Object(current) = serde_json::to_value(snapshot).map_err(|_| "storage")? else {
            return Err("storage".into());
        };
        if base.is_some_and(|revision| revision == self.revision)
            && let Some(last) = &self.last
        {
            if last == &current {
                return Ok(SnapshotReply {
                    revision: self.revision,
                    base_revision: base,
                    fields: Map::new(),
                });
            }
            let fields = diff(last, &current);
            self.revision = self.revision.saturating_add(1);
            self.last = Some(current);
            return Ok(SnapshotReply {
                revision: self.revision,
                base_revision: base,
                fields,
            });
        }
        self.revision = self.revision.saturating_add(1);
        self.last = Some(current.clone());
        Ok(SnapshotReply {
            revision: self.revision,
            base_revision: None,
            fields: current,
        })
    }
}

fn diff(old: &Map<String, Value>, new: &Map<String, Value>) -> Map<String, Value> {
    let mut fields = Map::new();
    for (key, value) in new {
        if old.get(key) != Some(value) {
            fields.insert(key.clone(), value.clone());
        }
    }
    for key in old.keys() {
        if !new.contains_key(key) {
            fields.insert(key.clone(), Value::Null);
        }
    }
    fields
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::player::Signal;

    fn snapshot(position: f64) -> Snapshot {
        Snapshot {
            loaded: true,
            position,
            tracks: vec![crate::player::Track {
                id: 1,
                stream_index: None,
                external: false,
                calibrated: false,
                kind: "audio".into(),
                lang: "zh".into(),
                title: "Main".into(),
                selected: true,
                forced: false,
                codec: "aac".into(),
                channels: Some(2),
            }],
            ..Default::default()
        }
    }

    #[test]
    fn full_snapshot_then_unchanged_delta_keeps_static_fields_out() {
        let mut cache = SnapshotCache::default();
        let full = cache.reply(&snapshot(0.0), None).unwrap();
        assert_eq!(full.revision, 1);
        assert!(full.base_revision.is_none());
        assert!(full.fields.contains_key("tracks"));
        let unchanged = cache.reply(&snapshot(0.0), Some(1)).unwrap();
        assert_eq!(unchanged.revision, 1);
        assert_eq!(unchanged.base_revision, Some(1));
        assert!(unchanged.fields.is_empty());
    }

    #[test]
    fn steady_state_delta_only_sends_changed_fields() {
        let mut cache = SnapshotCache::default();
        let full = cache.reply(&snapshot(0.0), None).unwrap();
        let full_bytes = serde_json::to_vec(&full).unwrap().len();
        let delta = cache.reply(&snapshot(0.5), Some(1)).unwrap();
        assert_eq!(delta.revision, 2);
        assert_eq!(delta.base_revision, Some(1));
        assert!(delta.fields.contains_key("position"));
        assert!(!delta.fields.contains_key("tracks"));
        assert!(!delta.fields.contains_key("duration"));
        let delta_bytes = serde_json::to_vec(&delta).unwrap().len();
        assert!(delta_bytes < full_bytes);
    }

    #[test]
    fn removed_optional_fields_are_serialized_as_null() {
        let mut cache = SnapshotCache::default();
        let first = Snapshot {
            source_fps: Some(24.0),
            signal: Some(Signal::default()),
            ..snapshot(0.0)
        };
        cache.reply(&first, None).unwrap();
        let delta = cache.reply(&snapshot(0.0), Some(1)).unwrap();
        assert_eq!(delta.fields.get("sourceFps"), Some(&Value::Null));
        assert_eq!(delta.fields.get("signal"), Some(&Value::Null));
    }

    #[test]
    fn mismatched_base_returns_complete_snapshot() {
        let mut cache = SnapshotCache::default();
        cache.reply(&snapshot(0.0), None).unwrap();
        let reply = cache.reply(&snapshot(0.5), Some(99)).unwrap();
        assert!(reply.base_revision.is_none());
        assert_eq!(reply.revision, 2);
        assert!(reply.fields.contains_key("tracks"));
        assert_eq!(reply.fields.get("position"), Some(&serde_json::json!(0.5)));
    }
}
