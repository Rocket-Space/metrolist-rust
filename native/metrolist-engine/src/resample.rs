//! Linear-interpolation 16-bit mono resampler.
//!
//! Mirrors `RecognitionAudio.resample16BitMono` in
//! `shared/src/commonMain/kotlin/com/metrolist/shared/recognition/RecognitionAudio.kt`,
//! including its truncation and rounding behaviour.

/// Resamples little-endian PCM16 mono straight to samples, without intermediate buffers.
/// A trailing odd byte is ignored, like the Kotlin code.
pub fn resample_pcm16_le_to_samples(input: &[u8], input_rate: u32, output_rate: u32) -> Vec<i16> {
    let input_samples = input.as_chunks::<2>().0;
    if input_rate == output_rate {
        return input_samples
            .iter()
            .map(|chunk| i16::from_le_bytes(*chunk))
            .collect();
    }
    if input_rate == 0 || output_rate == 0 || input_samples.is_empty() {
        return Vec::new();
    }
    let sample_at = |index: usize| i16::from_le_bytes(input_samples[index]) as f64;
    let last_index = input_samples.len() - 1;
    let ratio = output_rate as f64 / input_rate as f64;
    let output_len = (input_samples.len() as f64 * ratio) as usize;
    (0..output_len)
        .map(|index| {
            let source = index as f64 / ratio;
            let base = (source as usize).min(last_index);
            let next = (base + 1).min(last_index);
            let fraction = source - base as f64;
            let value = sample_at(base) * (1.0 - fraction) + sample_at(next) * fraction;
            (value as i32) as i16
        })
        .collect()
}

/// Same as [`resample_pcm16_le_to_samples`] but returns little-endian bytes.
pub fn resample_pcm16_le(input: &[u8], input_rate: u32, output_rate: u32) -> Vec<u8> {
    if input_rate == output_rate {
        return input.to_vec();
    }
    resample_pcm16_le_to_samples(input, input_rate, output_rate)
        .iter()
        .flat_map(|sample| sample.to_le_bytes())
        .collect()
}
