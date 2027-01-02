use super::*;

fn trial(seed: u32, slope: f64, mode: &str) -> Option<Advice> {
    let mut random = seed + 101;
    let mut next = |limit| {
        random = random.wrapping_mul(1664525).wrapping_add(1013904223);
        (random >> 8) % limit
    };
    let mut sound = vec![0i16; 540 * RATE];
    let mut cues = Vec::new();
    let mut start = 2.;
    while start < 535. {
        let end = start + 0.8 + f64::from(next(1200)) / 1000.;
        let offset = match mode {
            "cut" if start > 240. => 1.6,
            "middle" if (170.0..215.0).contains(&start) => 1.2,
            "wrong" => f64::from(next(12000)) / 1000. - 6.,
            _ => 0.,
        };
        let time = |value: f64| (value - 0.7 - offset) / (1. + slope);
        cues.push(Cue {
            start: time(start),
            end: time(end),
            text: "Cue".into(),
        });
        sound[(start * RATE as f64) as usize..(end * RATE as f64) as usize].fill(4000);
        start = end + 0.6 + f64::from(next(1900)) / 1000.;
    }
    if mode == "music" {
        for (index, sample) in sound.iter_mut().enumerate() {
            *sample = if index % RATE < RATE / 2 { 4300 } else { 3500 };
        }
    }
    analyze(&cues, 540., |from, seconds| {
        Some(sound[from * RATE..(from + seconds) * RATE].to_vec())
    })
}

#[test]
fn linear_alignment_must_predict_unseen_windows() {
    let mut errors = Vec::new();
    for seed in 0..12 {
        let slope = if seed % 2 == 0 { 0.003 } else { -0.003 };
        if let Some(Advice::Drift { first, last }) = trial(seed, slope, "drift") {
            let error = (first - 0.7).abs().max((last - 0.7 - 540. * slope).abs());
            errors.push((error * 1000.).round() as u32);
            assert!(error < 0.16);
        }
        assert!(
            matches!(trial(seed,0., "fixed"),Some(Advice::Fixed(offset)) if (offset-0.7).abs()<0.08)
        );
        for kind in ["cut", "middle", "music", "wrong"] {
            let rate = if kind == "middle" { slope } else { 0. };
            assert_eq!(trial(seed, rate, kind), None, "{kind}, seed {seed}");
        }
    }
    eprintln!("drift errors_ms={errors:?}");
    assert!(errors.len() >= 10);
}
