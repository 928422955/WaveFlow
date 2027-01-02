use super::*;
#[cfg(windows)]
use std::{
    io::Write,
    process::{Command, Stdio},
};

fn estimate(
    cues: &[Cue],
    duration: f64,
    read: impl FnMut(usize, usize) -> Option<Vec<i16>>,
) -> Option<f64> {
    analyze(cues, duration, read).and_then(Advice::fixed)
}

fn cue(start: f64, end: f64) -> Cue {
    Cue {
        start,
        end,
        text: "Dialogue".into(),
    }
}

#[test]
fn rejects_sparse_or_concentrated_subtitles_before_decoding() {
    for count in [0, 5, 30] {
        let cues = (0..count)
            .map(|index| cue(index as f64 * 2., index as f64 * 2. + 1.))
            .collect::<Vec<_>>();
        assert_eq!(
            estimate(&cues, 5400., |_, _| panic!("unnecessary decoder")),
            None
        );
    }
}

#[test]
fn rejects_silence_repeating_pulses_and_missing_samples() {
    let cues = (0..60)
        .map(|index| cue(index as f64 * 3., index as f64 * 3. + 1.5))
        .collect::<Vec<_>>();
    assert_eq!(estimate(&cues, 180., |_, _| None), None);
    assert_eq!(
        estimate(&cues, 180., |_, seconds| Some(vec![0; seconds * RATE])),
        None
    );
    assert_eq!(
        estimate(&cues, 180., |from, seconds| Some(
            (from * RATE..(from + seconds) * RATE)
                .map(|index| if index % (RATE * 3) < RATE * 3 / 2 {
                    6000
                } else {
                    0
                })
                .collect()
        )),
        None
    );
}

#[cfg(windows)]
fn speech(folder: &Path) -> Vec<Vec<i16>> {
    let script = r#"
$ErrorActionPreference='Stop'
Add-Type -AssemblyName System.Speech
$reader=New-Object System.Speech.Synthesis.SpeechSynthesizer
$sentences=@('明天有雨，出门别忘了带伞。','等一下。','你想先去哪儿？','好，车站见。','What is it?','We need to get back before dark.','The road is closed.','Did you find the letter I sent you?')
try {
  for ($index=0;$index -lt $sentences.Length;$index++) {
    if ($index -lt 4) { $reader.SelectVoice("Microsoft Huihui Desktop") }
    else { $reader.SelectVoice("Microsoft Zira Desktop") }
    $reader.Rate=($index % 5)-2
    $reader.SetOutputToWaveFile((Join-Path $env:SPEECH_FOLDER "$index.wav"))
    $reader.Speak($sentences[$index])
    $reader.SetOutputToNull()
  }
} finally { $reader.Dispose() }
"#;
    assert!(
        Command::new("powershell.exe")
            .args(["-NoProfile", "-NonInteractive", "-Command", script])
            .env("SPEECH_FOLDER", folder)
            .status()
            .unwrap()
            .success()
    );
    (0..8)
        .map(|index| {
            let result = Command::new("ffmpeg")
                .args(["-v", "error", "-nostdin", "-i"])
                .arg(folder.join(format!("{index}.wav")))
                .args(["-ac", "1", "-ar", "4000", "-f", "s16le", "pipe:1"])
                .output()
                .unwrap();
            assert!(result.status.success());
            let samples = result
                .stdout
                .chunks_exact(2)
                .map(|pair| i16::from_le_bytes([pair[0], pair[1]]))
                .collect::<Vec<_>>();
            let audible = |value: &i16| value.unsigned_abs() > 350;
            let start = samples.iter().position(audible).unwrap();
            let end = samples.iter().rposition(audible).unwrap();
            samples[start..=end].to_vec()
        })
        .collect()
}

#[cfg(windows)]
fn scene(bank: &[Vec<i16>], seed: usize, offset: f64) -> (Vec<i16>, Vec<Cue>) {
    let mut random = seed as u32 + 1;
    let mut sample = |range: u32| {
        random = random.wrapping_mul(1664525).wrapping_add(1013904223);
        (random >> 8) % range
    };
    let mut track = vec![0i16; 180 * RATE];
    let mut cues = Vec::new();
    let mut start = RATE * 8;
    while start < 170 * RATE {
        let voice = &bank[(sample(4) as usize) + (seed % 2) * 4];
        let end = start + voice.len();
        track[start..end].copy_from_slice(voice);
        let jitter = (sample(161) as f64 - 80.) / 1000.;
        cues.push(cue(
            start as f64 / RATE as f64 - offset + jitter,
            end as f64 / RATE as f64 - offset + sample(241) as f64 / 1000.,
        ));
        start = end + RATE / 2 + sample((2 * RATE) as u32) as usize;
    }
    let noise = 1 + seed as u32 % 6 * 70;
    for value in &mut track {
        *value = value.saturating_add(sample(2 * noise) as i16 - noise as i16);
    }
    (track, cues)
}

#[cfg(windows)]
#[test]
#[ignore = "Local Windows Chinese and English speech voices, FFmpeg"]
fn speech_offsets_and_bad_edits() {
    let folder = tempfile::tempdir().unwrap();
    let voices = speech(folder.path());
    let mut correct = 0;
    let mut errors = Vec::new();
    let mut false_positives = Vec::new();
    for seed in 0..24 {
        let shift = (seed as f64 - 11.5) * 0.51;
        let (track, mut cues) = scene(&voices, seed, shift);
        if seed == 15 {
            let media = folder.path().join("two-streams.mkv");
            let mut child = Command::new("ffmpeg")
                .args([
                    "-v",
                    "error",
                    "-f",
                    "lavfi",
                    "-i",
                    "anullsrc=d=180",
                    "-f",
                    "s16le",
                    "-ar",
                    "4000",
                    "-ac",
                    "1",
                    "-i",
                    "pipe:0",
                    "-map",
                    "0:a",
                    "-map",
                    "1:a",
                    "-ac",
                    "2",
                    "-ar",
                    "48000",
                    "-c:a",
                    "flac",
                ])
                .arg(&media)
                .stdin(Stdio::piped())
                .spawn()
                .unwrap();
            child
                .stdin
                .take()
                .unwrap()
                .write_all(
                    &track
                        .iter()
                        .flat_map(|sample| sample.to_le_bytes())
                        .collect::<Vec<_>>(),
                )
                .unwrap();
            assert!(child.wait().unwrap().success());
            assert_eq!(suggest(&media, 0, &cues, 180., || true), None);
            assert_eq!(suggest(&media, 1, &cues, 180., || false), None);
            let result = suggest(&media, 1, &cues, 180., || true).unwrap();
            assert!((result - shift).abs() <= 0.2, "{result} vs {shift}");
        }
        let run = |lines: &[Cue]| {
            estimate(lines, 180., |from, seconds| {
                Some(track[from * RATE..(from + seconds) * RATE].to_vec())
            })
        };
        let advice = run(&cues);
        if let Some(value) = advice {
            let error = (value - shift).abs();
            errors.push((error * 1000.).round() as u32);
            if error <= 0.2 {
                correct += 1;
            }
        }
        let kind = match seed % 6 {
            0 => {
                cues = scene(&voices, seed + 57, shift).1;
                "episode"
            }
            1 => {
                for line in &mut cues {
                    if line.start > 90. {
                        line.start += 1.4;
                        line.end += 1.4;
                    }
                }
                "cut"
            }
            2 => {
                for line in &mut cues {
                    line.start *= 1.008;
                    line.end *= 1.008;
                }
                "drift"
            }
            3 => {
                cues.truncate(6);
                "sparse"
            }
            4 => {
                for line in &mut cues {
                    if line.start > 125. {
                        line.start -= 2.2;
                        line.end -= 2.2;
                    }
                }
                "late-cut"
            }
            _ => {
                for line in &mut cues {
                    if (55.0..125.0).contains(&line.start) {
                        line.start += 1.;
                        line.end += 1.;
                    }
                }
                "middle-edit"
            }
        };
        let rejected = run(&cues);
        eprintln!("case={seed} shift={shift:.3} suggestion={advice:?} {kind}={rejected:?}");
        if rejected.is_some() {
            false_positives.push((seed, kind));
        }
    }
    errors.sort();
    eprintln!("correct={correct}/24 errors_ms={errors:?} false_positives={false_positives:?}");
    assert!(correct >= 22);
    assert!(false_positives.is_empty());
}
