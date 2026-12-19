//! The JFR/VIREL varint: 7 bits per byte, low groups first; a 9th byte carries the top 8 bits
//! (spec §4.1: writers of 64-bit values must use the 9-byte form).

/// Writes `v` at the start of `out` (at least 9 bytes) and returns the number of bytes written.
#[inline]
pub fn put(out: &mut [u8], mut v: u64) -> usize {
    let mut i = 0;
    while i < 8 {
        if v < 0x80 {
            out[i] = v as u8;
            return i + 1;
        }
        out[i] = (v as u8 & 0x7f) | 0x80;
        v >>= 7;
        i += 1;
    }
    out[8] = v as u8;
    9
}

/// Reads a varint from the start of `b`: the value and the bytes it took, or `None` when `b`
/// ends inside it.
pub fn get(b: &[u8]) -> Option<(u64, usize)> {
    let mut v = 0u64;
    for (i, &x) in b.iter().enumerate().take(9) {
        if i == 8 {
            return Some((v | (x as u64) << 56, 9));
        }
        v |= ((x & 0x7f) as u64) << (7 * i);
        if x < 0x80 {
            return Some((v, i + 1));
        }
    }
    None
}

/// The largest value a 4-byte padded varint holds.
pub const PADDED_MAX: u64 = (1 << 28) - 1;

/// `v` as a 4-byte padded varint: every byte but the last carries the continuation bit.
#[inline]
pub fn padded4(v: u64) -> [u8; 4] {
    [
        (v & 0x7f) as u8 | 0x80,
        ((v >> 7) & 0x7f) as u8 | 0x80,
        ((v >> 14) & 0x7f) as u8 | 0x80,
        ((v >> 21) & 0x7f) as u8,
    ]
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trips_including_the_nine_byte_form() {
        for v in [0, 1, 127, 128, 300, 1 << 35, (1 << 56) - 1, 1 << 56, u64::MAX] {
            let mut b = [0u8; 9];
            let n = put(&mut b, v);
            assert_eq!(get(&b[..n]), Some((v, n)), "{v}");
        }
        let mut b = [0u8; 9];
        assert_eq!(put(&mut b, u64::MAX), 9);
    }

    #[test]
    fn padded_reads_as_an_ordinary_varint() {
        for v in [0, 3, 127, 128, PADDED_MAX] {
            assert_eq!(get(&padded4(v)), Some((v, 4)));
        }
    }
}
