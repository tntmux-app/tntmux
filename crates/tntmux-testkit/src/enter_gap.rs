use tntmux_core::control::frame::PaneId;

// Both tmux's server trace and Bash's EPOCHREALTIME print six fractional digits.
fn timestamp_micros(timestamp: &str) -> i64 {
    let (seconds, micros) = timestamp.split_once('.').unwrap();
    assert_eq!(micros.len(), 6, "expected microseconds in {timestamp}");
    seconds.parse::<i64>().unwrap() * 1_000_000 + micros.parse::<i64>().unwrap()
}

fn summary(gaps: &mut [i64]) -> String {
    gaps.sort_unstable();
    let count = gaps.len();
    let median = (gaps[(count - 1) / 2] + gaps[count / 2]) as f64 / 2.0;
    format!("min {}, median {median}, max {}", gaps[0], gaps[count - 1])
}

pub fn assert_enter_gaps(
    pane: PaneId,
    trace: &str,
    reads: &str,
    phases: &[(&str, usize)],
    context: &str,
) {
    let reads: Vec<(i64, u32)> = reads
        .lines()
        .map(|line| {
            let (time, byte) = line.split_once(' ').unwrap();
            (timestamp_micros(time), byte.parse().unwrap())
        })
        .collect();
    let target = format!(" to %{}", pane.0);
    let dispatches: Vec<_> = trace
        .lines()
        .filter_map(|line| {
            let (timestamp, write) = line.split_once(" writing key 0x")?;
            let (key, _) = write.strip_suffix(&target)?.split_once(' ')?;
            Some((timestamp_micros(timestamp), key))
        })
        .collect();
    let samples: usize = phases.iter().map(|(_, count)| count).sum();
    assert_eq!(reads.len(), 3 * samples, "{context}: pane reads");
    assert_eq!(
        dispatches.len(),
        3 * samples,
        "{context}: server dispatches"
    );
    let (dispatches, _) = dispatches.as_chunks::<3>();
    let (reads, _) = reads.as_chunks::<3>();
    let mut triples = dispatches.iter().zip(reads);
    for &(phase, count) in phases {
        let mut dispatch_gaps = Vec::with_capacity(count);
        let mut reader_gaps = Vec::with_capacity(count);
        for (sample, (dispatch, read)) in triples.by_ref().take(count).enumerate() {
            // Bash can report CR as LF. tmux logs send-keys -H with KEYC_LITERAL set.
            let bytes = [read[0].1, read[1].1, read[2].1];
            assert!(
                matches!(bytes, [104, 105, 10 | 13]),
                "{context} {phase} sample {sample}: {bytes:?}"
            );
            assert_eq!(
                [dispatch[0].1, dispatch[1].1, dispatch[2].1],
                ["1000000000068", "1000000000069", "100000000000d"],
                "{context} {phase} sample {sample}: key dispatch"
            );
            let gap = dispatch[2].0 - dispatch[1].0;
            let reader_gap = read[2].0 - read[1].0;
            assert!(
                gap >= 45_000,
                "{context} {phase} sample {sample}: dispatch gap {gap} us, reader gap {reader_gap} us"
            );
            dispatch_gaps.push(gap);
            reader_gaps.push(reader_gap);
        }
        eprintln!(
            "{context} {phase}: {count} gaps (us), dispatch [{}], reader [{}]",
            summary(&mut dispatch_gaps),
            summary(&mut reader_gaps)
        );
    }
}
