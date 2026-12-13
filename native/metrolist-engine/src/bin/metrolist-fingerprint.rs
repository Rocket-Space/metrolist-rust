//! Host CLI for manual checks and benchmarks.
//!
//! ```text
//! metrolist-fingerprint fingerprint <pcm16-le-file> --rate 44100
//! metrolist-fingerprint bench <pcm16-le-file> --rate 44100 --iterations 20
//! ```
//!
//! The file must be raw little-endian mono PCM16, the same bytes the Android recorder
//! produces. `bench` reports wall time and heap allocation counters; it is a host
//! measurement, not an Android device measurement.

use metrolist_engine::fingerprint_pcm16_le;
use std::alloc::{GlobalAlloc, Layout, System};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::time::Instant;

struct CountingAllocator;

static CURRENT: AtomicUsize = AtomicUsize::new(0);
static PEAK: AtomicUsize = AtomicUsize::new(0);
static TOTAL: AtomicUsize = AtomicUsize::new(0);

fn account_alloc(size: usize) {
    let current = CURRENT.fetch_add(size, Ordering::Relaxed) + size;
    TOTAL.fetch_add(size, Ordering::Relaxed);
    PEAK.fetch_max(current, Ordering::Relaxed);
}

unsafe impl GlobalAlloc for CountingAllocator {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        let ptr = System.alloc(layout);
        if !ptr.is_null() {
            account_alloc(layout.size());
        }
        ptr
    }

    unsafe fn dealloc(&self, ptr: *mut u8, layout: Layout) {
        System.dealloc(ptr, layout);
        CURRENT.fetch_sub(layout.size(), Ordering::Relaxed);
    }
}

#[global_allocator]
static ALLOCATOR: CountingAllocator = CountingAllocator;

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let Some(command) = args.first().map(String::as_str) else {
        eprintln!("usage: metrolist-fingerprint <fingerprint|bench> <pcm16-le-file> [--rate N] [--iterations N]");
        std::process::exit(2);
    };
    let file = args.get(1).unwrap_or_else(|| {
        eprintln!("missing PCM file");
        std::process::exit(2);
    });
    let rate = flag(&args, "--rate").unwrap_or(16_000);
    let pcm = std::fs::read(file).unwrap_or_else(|error| {
        eprintln!("cannot read {file}: {error}");
        std::process::exit(2);
    });

    match command {
        "fingerprint" => match fingerprint_pcm16_le(&pcm, rate) {
            Ok(signature) => println!("{signature}"),
            Err(error) => {
                eprintln!("fingerprint failed: {error}");
                std::process::exit(1);
            }
        },
        "bench" => {
            let iterations = flag(&args, "--iterations").unwrap_or(20).max(1);
            bench(&pcm, rate, iterations);
        }
        other => {
            eprintln!("unknown command: {other}");
            std::process::exit(2);
        }
    }
}

fn flag(args: &[String], name: &str) -> Option<u32> {
    args.iter()
        .position(|arg| arg == name)
        .and_then(|index| args.get(index + 1))
        .and_then(|value| value.parse().ok())
}

fn bench(pcm: &[u8], rate: u32, iterations: u32) {
    // Warm-up: page in the code and validate the input once.
    let warmup = fingerprint_pcm16_le(pcm, rate).expect("warm-up fingerprint failed");
    let mut durations_us = Vec::with_capacity(iterations as usize);
    let mut allocated = Vec::with_capacity(iterations as usize);
    let mut peak_live = Vec::with_capacity(iterations as usize);
    for _ in 0..iterations {
        let live_before = CURRENT.load(Ordering::Relaxed);
        let total_before = TOTAL.load(Ordering::Relaxed);
        PEAK.store(live_before, Ordering::Relaxed);
        let started = Instant::now();
        let signature = fingerprint_pcm16_le(pcm, rate).expect("fingerprint failed");
        durations_us.push(started.elapsed().as_micros() as u64);
        assert_eq!(signature.len(), warmup.len());
        allocated.push(TOTAL.load(Ordering::Relaxed) - total_before);
        peak_live.push(PEAK.load(Ordering::Relaxed) - live_before);
    }
    durations_us.sort_unstable();
    allocated.sort_unstable();
    peak_live.sort_unstable();
    let p50 = durations_us[durations_us.len() / 2];
    let p90 = durations_us[(durations_us.len() * 90 / 100).min(durations_us.len() - 1)];
    let p95 = durations_us[(durations_us.len() * 95 / 100).min(durations_us.len() - 1)];
    let mean = durations_us.iter().sum::<u64>() / durations_us.len() as u64;
    println!("input: {} bytes @ {} Hz", pcm.len(), rate);
    println!("signature: {} chars", warmup.len());
    println!("iterations: {iterations}");
    println!(
        "time us: min={} p50={p50} p90={p90} p95={p95} mean={mean} max={}",
        durations_us[0],
        durations_us[durations_us.len() - 1]
    );
    println!(
        "heap: allocated bytes p50={} max={}; peak live bytes p50={} max={}",
        allocated[allocated.len() / 2],
        allocated[allocated.len() - 1],
        peak_live[peak_live.len() / 2],
        peak_live[peak_live.len() - 1]
    );
}
