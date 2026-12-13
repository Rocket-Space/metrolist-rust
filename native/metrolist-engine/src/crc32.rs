//! CRC-32 (IEEE 802.3), matching the Kotlin reference implementation.

pub fn crc32(bytes: &[u8], offset: usize) -> u32 {
    let mut crc = 0xffff_ffffu32;
    for &byte in &bytes[offset.min(bytes.len())..] {
        crc ^= byte as u32;
        for _ in 0..8 {
            crc = if crc & 1 != 0 {
                (crc >> 1) ^ 0xedb8_8320
            } else {
                crc >> 1
            };
        }
    }
    crc ^ 0xffff_ffff
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn check_value() {
        assert_eq!(crc32(b"123456789", 0), 0xcbf4_3926);
    }

    #[test]
    fn honours_offset() {
        assert_eq!(crc32(b"xx123456789", 2), 0xcbf4_3926);
    }
}
