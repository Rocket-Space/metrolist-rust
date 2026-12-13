//! Metrolist native engine.
//!
//! Pure DSP functions shared by the Android JNI bridge and the host test/benchmark
//! binaries. Kotlin owns application state; this crate only computes.

mod base64;
mod crc32;
pub mod fingerprint;
pub mod resample;

#[cfg(target_os = "android")]
mod jni_bridge;

use std::fmt;

pub use fingerprint::fingerprint_samples;
pub use fingerprint::SAMPLE_RATE as FINGERPRINT_SAMPLE_RATE;
pub use resample::resample_pcm16_le;

/// Errors returned to the JNI boundary. The Kotlin side treats any error as
/// "native unavailable" and falls back to the Kotlin implementation.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum EngineError {
    /// Less than one 16-bit sample.
    EmptyInput,
    /// A zero sample rate cannot be resampled.
    InvalidSampleRate,
}

impl fmt::Display for EngineError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            EngineError::EmptyInput => {
                f.write_str("PCM input must contain at least one 16-bit sample")
            }
            EngineError::InvalidSampleRate => f.write_str("Sample rate must be greater than zero"),
        }
    }
}

impl std::error::Error for EngineError {}

/// Full pipeline: little-endian PCM16 mono at `input_rate` -> resample to 16 kHz -> fingerprint.
pub fn fingerprint_pcm16_le(pcm: &[u8], input_rate: u32) -> Result<String, EngineError> {
    if pcm.len() < 2 {
        return Err(EngineError::EmptyInput);
    }
    if input_rate == 0 {
        return Err(EngineError::InvalidSampleRate);
    }
    let resampled = resample_pcm16_le(pcm, input_rate, fingerprint::SAMPLE_RATE);
    let samples: Vec<i16> = resampled
        .as_chunks::<2>()
        .0
        .iter()
        .map(|chunk| i16::from_le_bytes(*chunk))
        .collect();
    if samples.is_empty() {
        return Err(EngineError::EmptyInput);
    }
    Ok(fingerprint_samples(&samples))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_empty_input() {
        assert_eq!(
            fingerprint_pcm16_le(&[], 44_100),
            Err(EngineError::EmptyInput)
        );
        assert_eq!(
            fingerprint_pcm16_le(&[0], 44_100),
            Err(EngineError::EmptyInput)
        );
    }

    #[test]
    fn rejects_zero_rate() {
        assert_eq!(
            fingerprint_pcm16_le(&[0, 0], 0),
            Err(EngineError::InvalidSampleRate)
        );
    }

    #[test]
    fn signature_has_shazam_prefix_and_is_deterministic() {
        let pcm: Vec<u8> = (0..32_000i32)
            .flat_map(|i| {
                let value = ((i as f64 * 0.1).sin() * 12_000.0) as i16;
                value.to_le_bytes()
            })
            .collect();
        let first = fingerprint_pcm16_le(&pcm, 16_000).unwrap();
        let second = fingerprint_pcm16_le(&pcm, 16_000).unwrap();
        assert!(first.starts_with("data:audio/vnd.shazam.sig;base64,"));
        assert_eq!(first, second);
    }
}
