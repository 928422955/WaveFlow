use super::*;

pub(super) fn equalizer(bands: &[i8; 10], rate: u32) -> Option<String> {
    let mut filters = Vec::new();
    let mut headroom = 0;
    for (frequency, gain) in [31, 63, 125, 250, 500, 1000, 2000, 4000, 8000, 16000]
        .into_iter()
        .zip(bands)
    {
        if *gain == 0 || frequency * 2 >= rate {
            continue;
        }
        headroom = headroom.max(*gain);
        filters.push(format!("equalizer=f={frequency}:t=o:w=1:g={gain}"));
    }
    if filters.is_empty() {
        return None;
    }
    if headroom > 0 {
        filters.insert(0, format!("volume=-{headroom}dB"));
        filters.push("alimiter=limit=0.96:level=0:latency=1".into());
    }
    Some(filters.join(","))
}

impl Player {
    pub(super) fn apply_effects(&mut self, profile: SoundProfile, mix: &str) -> Result<()> {
        let mut filters = Vec::new();
        if let Some((label, graph)) = profile.filter() {
            let graph = if profile.layout_dependent() {
                mix
            } else {
                graph
            };
            filters.push(format!("{label}:lavfi=[{graph}]"));
        }
        if self.route.eq != [0; 10] {
            let rate = self
                .read("audio-params/samplerate")
                .parse()
                .unwrap_or(48000);
            if let Some(graph) = equalizer(&self.route.eq, rate) {
                filters.push(format!("@waveflow-eq:lavfi=[{graph}]"));
            }
        }
        if self.route.night {
            filters.push(format!("@waveflow-night:lavfi=[{NIGHT_FILTER}]"));
        }
        let next = filters.join(",");
        let gain = if self.route.replay_gain && profile != SoundProfile::Level {
            "track"
        } else {
            "no"
        };
        let previous = self.read("replaygain");
        if previous != gain {
            self.write(self.api.set, "replaygain", gain)?;
        }
        if self.mix_graph != next {
            if let Err(error) = self.run(&["af", "set", &next]) {
                let _ = self.run(&["af", "set", &self.mix_graph]);
                let _ = self.write(self.api.set, "replaygain", &previous);
                return Err(error);
            }
            self.mix_graph = next;
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn flat_has_no_filter_or_latency() {
        assert!(equalizer(&[0; 10], 48000).is_none());
        let graph = equalizer(&[12; 10], 48000).unwrap();
        assert_eq!(graph.matches("equalizer=").count(), 10);
        assert!(graph.starts_with("volume=-12dB"));
    }
}
