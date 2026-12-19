//! VIREL containers (`VIRC`, spec §3): a 32-byte header, then self-describing CRC-checked records.
//!
//! [`ContainerSink`] wraps another sink and frames everything written to it as one container
//! stream: a STREAM record with the stream's descriptor, then one DATA record per write, and on
//! [`ContainerSink::finish`] an empty DATA record with STREAM_END and the END record. Records
//! carry a payload CRC. Readers recover past a damaged record (§3.7); a container cut short keeps
//! every record before the cut.
//!
//! A container stream is a byte stream without random access, so only streaming chunks
//! (`ChunkOptions::streaming`) go into one: [`Sink::can_patch`] is false.

use crate::sink::Sink;
use crate::varint;
use crate::writer::{Error, Result};

const SIGNATURE: &[u8; 8] = b"VIRC\r\n\x1a\n";
const CONTAINER_HEADER: usize = 32;
const RECORD_HEADER: usize = 56;
const KIND_STREAM: u16 = 1;
const KIND_DATA: u16 = 2;
const KIND_END: u16 = 4;
const F_STREAM_END: u8 = 1;
const F_PAYLOAD_CRC: u8 = 2;
const STATE_CLOSED: u8 = 0;

/// What a container stream declares about itself.
#[derive(Copy, Clone)]
pub struct ContainerOptions<'s> {
    /// The container id written into the container header.
    pub container_id: u64,
    /// The stream id (non-zero).
    pub stream_id: u32,
    /// The stream format: "virel" for native chunks (spec §3.4).
    pub format: &'s str,
    /// An optional human-readable label.
    pub label: Option<&'s str>,
}

/// Frames a sink's bytes as a one-stream VIREL container.
pub struct ContainerSink<S: Sink> {
    inner: S,
    stream_id: u32,
    sequence: u32,
    finished: bool,
}

impl<S: Sink> ContainerSink<S> {
    /// Writes the container header and the STREAM record to `inner`.
    pub fn new(mut inner: S, o: &ContainerOptions<'_>) -> Result<Self> {
        if o.stream_id == 0 || o.format.is_empty() {
            return Err(Error::Invalid);
        }
        let mut h = [0u8; CONTAINER_HEADER];
        h[..8].copy_from_slice(SIGNATURE);
        // major 0, minor 0 at 8..12
        h[12..14].copy_from_slice(&(CONTAINER_HEADER as u16).to_be_bytes());
        h[16..24].copy_from_slice(&o.container_id.to_be_bytes());
        let crc = crc32c(&h[..28]);
        h[28..32].copy_from_slice(&crc.to_be_bytes());
        inner.write(&h)?;

        // descriptor: count, then (len key len value)*
        let mut pieces: [&[u8]; 4] = [b"format", o.format.as_bytes(), b"label", b""];
        let count = match o.label {
            Some(l) => {
                pieces[3] = l.as_bytes();
                2
            }
            None => 1,
        };
        let mut lens = [[0u8; 9]; 5];
        let mut lens_n = [0usize; 5];
        lens_n[0] = varint::put(&mut lens[0], count as u64);
        for i in 0..2 * count {
            lens_n[i + 1] = varint::put(&mut lens[i + 1], pieces[i].len() as u64);
        }
        let mut length = lens_n[0];
        let mut payload_crc = crc32c_update(!0, &lens[0][..lens_n[0]]);
        for i in 0..2 * count {
            length += lens_n[i + 1] + pieces[i].len();
            payload_crc = crc32c_update(payload_crc, &lens[i + 1][..lens_n[i + 1]]);
            payload_crc = crc32c_update(payload_crc, pieces[i]);
        }
        let header = record_header(KIND_STREAM, o.stream_id, 0, 0, length as u64, !payload_crc);
        inner.write(&header)?;
        inner.write(&lens[0][..lens_n[0]])?;
        for i in 0..2 * count {
            inner.write(&lens[i + 1][..lens_n[i + 1]])?;
            inner.write(pieces[i])?;
        }
        Ok(ContainerSink { inner, stream_id: o.stream_id, sequence: 0, finished: false })
    }

    fn data(&mut self, bytes: &[u8], flags: u8) -> Result<()> {
        if self.finished {
            return Err(Error::State);
        }
        let header = record_header(
            KIND_DATA,
            self.stream_id,
            self.sequence,
            flags,
            bytes.len() as u64,
            crc32c(bytes),
        );
        self.inner.write(&header)?;
        self.inner.write(bytes)?;
        self.sequence = self.sequence.checked_add(1).ok_or(Error::Invalid)?;
        Ok(())
    }

    /// Ends the stream (an empty DATA record with STREAM_END) and the container (an END record
    /// without a manifest). Nothing may be written afterwards.
    pub fn finish(&mut self) -> Result<()> {
        self.data(&[], F_STREAM_END)?;
        self.finished = true;
        let end = [0u8; 8]; // manifest offset: none
        let header = record_header(KIND_END, 0, 0, 0, end.len() as u64, crc32c(&end));
        self.inner.write(&header)?;
        self.inner.write(&end)
    }

    pub fn inner(&self) -> &S {
        &self.inner
    }

    pub fn into_inner(self) -> S {
        self.inner
    }
}

impl<S: Sink> Sink for ContainerSink<S> {
    fn write(&mut self, bytes: &[u8]) -> Result<()> {
        if bytes.is_empty() {
            return Ok(());
        }
        self.data(bytes, 0)
    }
    fn can_patch(&self) -> bool {
        false
    }
    fn patch(&mut self, _: u64, _: &[u8]) -> Result<()> {
        Err(Error::NotSeekable)
    }
}

/// A CLOSED record header (§3.3): static part with its CRC, dynamic part with its CRC.
fn record_header(
    kind: u16,
    stream: u32,
    seq: u32,
    flags: u8,
    len: u64,
    payload_crc: u32,
) -> [u8; RECORD_HEADER] {
    let mut h = [0u8; RECORD_HEADER];
    h[..4].copy_from_slice(b"VREC");
    h[4..6].copy_from_slice(&kind.to_be_bytes());
    h[6..8].copy_from_slice(&(RECORD_HEADER as u16).to_be_bytes());
    h[8..12].copy_from_slice(&stream.to_be_bytes());
    h[12..16].copy_from_slice(&seq.to_be_bytes());
    let s = crc32c(&h[..16]);
    h[16..20].copy_from_slice(&s.to_be_bytes());
    h[20] = STATE_CLOSED;
    h[21] = flags | F_PAYLOAD_CRC;
    h[24..32].copy_from_slice(&len.to_be_bytes());
    // t0, t1 (32..48) unknown: 0
    h[48..52].copy_from_slice(&payload_crc.to_be_bytes());
    let d = crc32c(&h[20..52]);
    h[52..56].copy_from_slice(&d.to_be_bytes());
    h
}

const CRC_TABLE: [u32; 256] = {
    let mut t = [0u32; 256];
    let mut i = 0;
    while i < 256 {
        let mut c = i as u32;
        let mut k = 0;
        while k < 8 {
            c = if c & 1 != 0 { (c >> 1) ^ 0x82F6_3B78 } else { c >> 1 };
            k += 1;
        }
        t[i] = c;
        i += 1;
    }
    t
};

fn crc32c_update(mut crc: u32, b: &[u8]) -> u32 {
    for &x in b {
        crc = CRC_TABLE[((crc ^ x as u32) & 0xff) as usize] ^ (crc >> 8);
    }
    crc
}

/// CRC-32C (Castagnoli, reflected polynomial 0x82F63B78), as VIREL containers use it.
pub fn crc32c(b: &[u8]) -> u32 {
    !crc32c_update(!0, b)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn crc32c_check_value() {
        // the standard check value for CRC-32C over "123456789" (RFC 3720, B.4)
        assert_eq!(crc32c(b"123456789"), 0xE306_9283);
    }
}
