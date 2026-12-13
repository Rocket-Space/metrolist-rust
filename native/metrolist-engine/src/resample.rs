//! Linear-interpolation 16-bit mono resampler.
//!
//! Mirrors `RecognitionAudio.resample16BitMono` in
//! `shared/src/commonMain/kotlin/com/metrolist/shared/recognition/RecognitionAudio.kt`,
//! including its truncation and rounding behaviour.

/// Resamples little-endian PCM16 mono. A trailing odd byte is ignored, like the Kotlin code.
pub fn resample_pcm16_le(input: &[u8], input_rate: u32, output_rate: u32) -> Vec<u8> {
    if input_rate == output_rate {
        return input.to_vec();
    }
    if input_rate == 0 || output_rate == 0 {
        return Vec::new();
    }
    let input_samples: Vec<i16> = input
        .as_chunks::<2>()
        .0
        .iter()
        .map(|chunk| i16::from_le_bytes(*chunk))
        .collect();
    if input_samples.is_empty() {
        return Vec::new();
    }
    let last_index = input_samples.len() - 1;
    let ratio = output_rate as f64 / input_rate as f64;
    let output_len = (input_samples.len() as f64 * ratio) as usize;
    let mut output = Vec::with_capacity(output_len * 2);
    for index in 0..output_len {
        let source = index as f64 / ratio;
        let base = (source as usize).min(last_index);
        let next = (base + 1).min(last_index);
        let fraction = source - base as f64;
        let value =
            input_samples[base] as f64 * (1.0 - fraction) + input_samples[next] as f64 * fraction;
        let sample = (value as i32) as i16;
        output.extend_from_slice(&sample.to_le_bytes());
    }
    output
}
