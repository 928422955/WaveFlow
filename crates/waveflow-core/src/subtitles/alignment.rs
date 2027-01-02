use super::Cue;
use crate::local_audio::local;
use crate::local_audio::{RATE, decode, decoder};
use crate::{local_audio::extract, relay::Sample};
use std::path::Path;

#[cfg(test)]
mod tests;

#[cfg(test)]
mod drift_tests;

#[derive(Debug, PartialEq)]
pub enum Advice {
    Fixed(f64),
    Drift { first: f64, last: f64 },
}

impl Advice {
    fn fixed(self) -> Option<f64> {
        match self {
            Self::Fixed(value) => Some(value),
            Self::Drift { .. } => None,
        }
    }
}

const TICKS: usize = 25;
const MARGIN: usize = 8;
const LIMIT: usize = MARGIN * TICKS;
const MIN_CUES: usize = 8;

fn activity(samples: &[i16]) -> Option<Vec<u32>> {
    let energy = samples
        .chunks_exact(RATE / TICKS)
        .map(|frame| {
            frame
                .iter()
                .map(|sample| i64::from(*sample).pow(2))
                .sum::<i64>()
                / frame.len() as i64
        })
        .collect::<Vec<_>>();
    if energy.len() < TICKS * 20 {
        return None;
    }
    let mut sorted = energy.clone();
    sorted.sort_unstable();
    let floor = sorted[sorted.len() / 5];
    let loud = sorted[sorted.len() * 9 / 10];
    if loud < 12 * floor || loud < 40 * 40 {
        return None;
    }
    let threshold = (floor * 4).max(loud / 120);
    let mut mask = vec![0; energy.len()];
    let mut last = None;
    for (index, value) in energy.iter().enumerate() {
        if *value > threshold {
            let start = last
                .filter(|previous| index - previous <= 5)
                .unwrap_or(index);
            mask[start..=index].fill(1);
            last = Some(index);
        }
    }
    Some(mask)
}

fn peak(lines: &[&Cue], from: usize, seconds: usize, samples: &[i16]) -> Option<i32> {
    let sound = activity(samples)?;
    let len = seconds * TICKS;
    if sound.len() < len {
        return None;
    }
    let tick = |time: f64| ((time - from as f64) * TICKS as f64).round() as usize;
    let mut intervals = Vec::<(usize, usize)>::new();
    for cue in lines {
        let start = tick(cue.start);
        let end = tick(cue.end);
        if start < LIMIT || end > len - LIMIT || end <= start {
            continue;
        }
        if let Some((_, prior)) = intervals.last_mut()
            && *prior >= start
        {
            *prior = (*prior).max(end);
        } else {
            intervals.push((start, end));
        }
    }
    if intervals.len() < MIN_CUES {
        return None;
    }
    let spoken = intervals
        .iter()
        .map(|(start, end)| end - start)
        .sum::<usize>() as f64;
    let span = (len - 2 * LIMIT) as f64;
    if !(0.15..=0.8).contains(&(spoken / span)) {
        return None;
    }
    let mut sum = vec![0u32];
    for bit in sound {
        sum.push(sum.last()? + bit);
    }
    let scores = (0..=2 * LIMIT)
        .map(|offset| {
            let voiced = (sum[len - 2 * LIMIT + offset] - sum[offset]) as f64;
            let hits = intervals
                .iter()
                .map(|(start, end)| sum[end - LIMIT + offset] - sum[start - LIMIT + offset])
                .sum::<u32>() as f64;
            let norm = (voiced * (span - voiced) * spoken * (span - spoken)).sqrt();
            if norm > 0. {
                (span * hits - spoken * voiced) / norm
            } else {
                0.
            }
        })
        .collect::<Vec<_>>();
    let (index, score) = scores
        .iter()
        .enumerate()
        .max_by(|left, right| left.1.total_cmp(right.1))?;
    if *score < 0.6
        || scores
            .iter()
            .enumerate()
            .any(|(other, value)| index.abs_diff(other) > TICKS / 2 && score - value < 0.15)
    {
        return None;
    }
    Some(index as i32 - LIMIT as i32)
}

fn analyze(
    cues: &[Cue],
    duration: f64,
    mut read: impl FnMut(usize, usize) -> Option<Vec<i16>>,
) -> Option<Advice> {
    if !(135.0..=86400.).contains(&duration) || cues.len() < 3 * MIN_CUES {
        return None;
    }
    let third = duration.floor() as usize / 3;
    let seconds = third.min(72);
    let mut windows = Vec::with_capacity(3);
    for index in 0..3 {
        let start = index * third;
        let last = start + third - seconds;
        let (from, window) = (start..=last)
            .step_by(12)
            .chain(std::iter::once(last))
            .map(|from| {
                let first = cues.partition_point(|cue| cue.start < (from + MARGIN) as f64);
                let stop =
                    cues.partition_point(|cue| cue.start <= (from + seconds - MARGIN) as f64);
                (from, &cues[first..stop])
            })
            .max_by_key(|(_, lines)| lines.len())?;
        let lines = window
            .iter()
            .filter(|cue| cue.end - cue.start >= 0.25 && cue.end - cue.start <= 8.)
            .collect::<Vec<_>>();
        if lines.len() < MIN_CUES {
            return None;
        }
        windows.push((from, lines));
    }
    let mut peaks = [0; 3];
    for (offset, (from, lines)) in peaks.iter_mut().zip(&windows) {
        *offset = peak(lines, *from, seconds, &read(*from, seconds)?)?;
    }
    let mut ranked = peaks;
    ranked.sort();
    let fixed = ranked[1] as f64 / TICKS as f64;
    if ranked[2] - ranked[0] <= 5 {
        return Some(Advice::Fixed(fixed));
    }
    if peaks[0].abs_diff(peaks[2]) < 15 || seconds < 60 {
        return None;
    }
    let center = |index: usize| windows[index].0 as f64 + seconds as f64 / 2.;
    let slope = f64::from(peaks[2] - peaks[0]) / TICKS as f64 / (center(2) - center(0));
    let predict = |time: f64| f64::from(peaks[0]) / TICKS as f64 + (time - center(0)) * slope;
    if slope.abs() > 0.006 || (predict(center(1)) - f64::from(peaks[1]) / TICKS as f64).abs() > 0.12
    {
        return None;
    }
    let mut linear_error = 0.;
    let mut fixed_error = 0.;
    for (index, pair) in windows.windows(2).enumerate() {
        let start = pair[0].0 + seconds;
        let gap = pair[1].0 - start;
        let length = gap.min(60);
        if length < 48 {
            return None;
        }
        let boundary = third * (index + 1);
        let from = (boundary - length / 2).clamp(start, pair[1].0 - length);
        let lines = cues
            .iter()
            .filter(|cue| {
                cue.start >= (from + MARGIN) as f64
                    && cue.end <= (from + length - MARGIN) as f64
                    && (0.25..=8.).contains(&(cue.end - cue.start))
            })
            .collect::<Vec<_>>();
        if lines.len() < MIN_CUES {
            return None;
        }
        let actual = f64::from(peak(&lines, from, length, &read(from, length)?)?) / TICKS as f64;
        let residual = (predict(from as f64 + length as f64 / 2.) - actual).abs();
        if residual > 0.12 {
            return None;
        }
        linear_error += residual;
        fixed_error += (actual - fixed).abs();
    }
    if fixed_error - linear_error < 0.2
        || linear_error * 2. > fixed_error
        || predict(0.).abs() > MARGIN as f64
        || predict(duration).abs() > MARGIN as f64
    {
        return None;
    }
    Some(Advice::Drift {
        first: predict(0.),
        last: predict(duration),
    })
}

pub fn available() -> bool {
    decoder().is_some()
}

pub fn suggest_network(
    media: &Sample,
    stream: u32,
    cues: &[Cue],
    duration: f64,
    active: impl Fn() -> bool,
) -> Option<f64> {
    analyze_network(media, stream, cues, duration, active).and_then(Advice::fixed)
}

pub fn analyze_network(
    media: &Sample,
    stream: u32,
    cues: &[Cue],
    duration: f64,
    active: impl Fn() -> bool,
) -> Option<Advice> {
    let binary = decoder()?;
    let start = std::time::Instant::now();
    let running = || start.elapsed().as_secs() < 20 && active();
    let guard = media.start()?;
    analyze(cues, duration, |from, seconds| {
        if !running() {
            return None;
        }
        extract(
            &binary,
            guard.path(),
            Some(stream),
            from,
            seconds,
            &running,
            true,
        )
    })
}

pub fn suggest(
    media: &Path,
    stream: u32,
    cues: &[Cue],
    duration: f64,
    active: impl Fn() -> bool,
) -> Option<f64> {
    analyze_file(media, stream, cues, duration, active).and_then(Advice::fixed)
}

pub fn analyze_file(
    media: &Path,
    stream: u32,
    cues: &[Cue],
    duration: f64,
    active: impl Fn() -> bool,
) -> Option<Advice> {
    if !local(media) {
        return None;
    }
    let binary = decoder()?;
    let start = std::time::Instant::now();
    let running = || start.elapsed().as_secs() < 20 && active();
    analyze(cues, duration, |from, seconds| {
        if !running() {
            return None;
        }
        decode(&binary, media, Some(stream), from, seconds, &running)
    })
}
