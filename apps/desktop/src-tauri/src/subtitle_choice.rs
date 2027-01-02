use waveflow_core::Result;

#[derive(Default)]
pub struct SubtitleChoice {
    revision: u64,
    manual: bool,
}

impl SubtitleChoice {
    pub fn revision(&self) -> u64 {
        self.revision
    }

    /// 自动请求失败后允许下一个来源接手；手选或关闭后不再接受自动覆盖。
    pub fn begin(&mut self, automatic: bool) -> Result<u64> {
        if automatic && self.manual {
            return Err("cancelled".into());
        }
        self.manual = !automatic;
        self.revision += 1;
        Ok(self.revision)
    }

    /// 取消只影响在途自动匹配，迟到的取消不能撤销手选。
    pub fn cancel_auto(&mut self) {
        if !self.manual {
            self.cancel_pending();
        }
    }

    /// 副轨切换使在途请求失效，但不改变主轨是否由用户指定。
    pub fn cancel_pending(&mut self) {
        self.revision += 1;
    }

    /// 挂载前确认等待下载期间没有切换到其他字幕。
    pub fn current(&self, revision: u64) -> bool {
        self.revision == revision
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 缓存、片库、公开来源依次尝试，取消后仍可重新开启自动匹配。
    #[test]
    fn automatic_fallback() {
        let mut choice = SubtitleChoice::default();
        let cached = choice.begin(true).unwrap();
        let sidecar = choice.begin(true).unwrap();
        assert!(!choice.current(cached));
        choice.cancel_auto();
        assert!(!choice.current(sidecar));
        let public = choice.begin(true).unwrap();
        assert!(choice.current(public));
    }

    /// 用户的最后一次操作优先于旧请求、自动恢复和迟到的取消。
    #[test]
    fn manual_priority() {
        let mut choice = SubtitleChoice::default();
        let automatic = choice.begin(true).unwrap();
        let first = choice.begin(false).unwrap();
        let last = choice.begin(false).unwrap();
        choice.cancel_auto();
        assert!(choice.begin(true).is_err());
        assert!(!choice.current(automatic));
        assert!(!choice.current(first));
        assert!(choice.current(last));
    }
}
