//! Minimal standard-alphabet Base64 encoder (with padding), matching Kotlin's `Base64.encode`.

const ALPHABET: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

pub fn encode_base64(input: &[u8]) -> String {
    let mut out = Vec::with_capacity(input.len().div_ceil(3) * 4);
    let (chunks, remainder) = input.as_chunks::<3>();
    for chunk in chunks {
        let triple = (chunk[0] as u32) << 16 | (chunk[1] as u32) << 8 | chunk[2] as u32;
        out.extend_from_slice(&[
            ALPHABET[((triple >> 18) & 0x3f) as usize],
            ALPHABET[((triple >> 12) & 0x3f) as usize],
            ALPHABET[((triple >> 6) & 0x3f) as usize],
            ALPHABET[(triple & 0x3f) as usize],
        ]);
    }
    match *remainder {
        [b0] => {
            let triple = (b0 as u32) << 16;
            out.extend_from_slice(&[
                ALPHABET[((triple >> 18) & 0x3f) as usize],
                ALPHABET[((triple >> 12) & 0x3f) as usize],
                b'=',
                b'=',
            ]);
        }
        [b0, b1] => {
            let triple = (b0 as u32) << 16 | (b1 as u32) << 8;
            out.extend_from_slice(&[
                ALPHABET[((triple >> 18) & 0x3f) as usize],
                ALPHABET[((triple >> 12) & 0x3f) as usize],
                ALPHABET[((triple >> 6) & 0x3f) as usize],
                b'=',
            ]);
        }
        _ => {}
    }
    // The alphabet and the padding are ASCII, so this never fails.
    String::from_utf8(out).expect("base64 output is ASCII")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn matches_rfc4648_vectors() {
        assert_eq!(encode_base64(b""), "");
        assert_eq!(encode_base64(b"f"), "Zg==");
        assert_eq!(encode_base64(b"fo"), "Zm8=");
        assert_eq!(encode_base64(b"foo"), "Zm9v");
        assert_eq!(encode_base64(b"foob"), "Zm9vYg==");
        assert_eq!(encode_base64(b"fooba"), "Zm9vYmE=");
        assert_eq!(encode_base64(b"foobar"), "Zm9vYmFy");
    }
}
