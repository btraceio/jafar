//! VIREL containers (`VIRC`, spec §3): a 32-byte header, then self-describing CRC-checked records.
//!
//! [`ContainerSink`] wraps another sink and frames everything written to it as one container
//! stream: a STREAM record with the stream's descriptor, then DATA records, and on
//! [`ContainerSink::finish`] an empty DATA record with STREAM_END, a MANIFEST and the END record.
//! Records carry a payload CRC. Readers recover past a damaged record (§3.7); a container cut
//! short keeps every record before the cut.
//!
//! The writer hands a small chunk over in one write, so it becomes one DATA record; a chunk
//! larger than the writer's buffer is split at event boundaries. The record that starts a chunk
//! is marked RESYNC, the place a decoder may start (§3.3, §3.4.3: "one chunk" per record,
//! "resync every chunk"). Records carry the chunk's start time and, on its last record, its end
//! time, when the writer knows them.
//!
//! A container stream is a byte stream without random access, so only streaming chunks
//! (`ChunkOptions::streaming`) go into one: [`Sink::can_patch`] is false.

use crate::sink::{Mark, Sink};
use crate::varint;
use crate::writer::{Error, Result};

const SIGNATURE: &[u8; 8] = b"VIRC\r\n\x1a\n";
const CONTAINER_HEADER: usize = 32;
const RECORD_HEADER: usize = 56;
const KIND_STREAM: u16 = 1;
const KIND_DATA: u16 = 2;
const KIND_MANIFEST: u16 = 3;
const KIND_END: u16 = 4;
const F_STREAM_END: u8 = 1;
const F_PAYLOAD_CRC: u8 = 2;
const F_RESYNC: u8 = 8;
const STATE_CLOSED: u8 = 0;
const MAX_PARTS: usize = 7;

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
    /// The STREAM_END record is written; the MANIFEST and END records may still be missing.
    stream_ended: bool,
    /// Bytes written to `inner`: the container-relative offset of the next record.
    offset: u64,
    payload_bytes: u64,
    resync: bool,
    record_start: u64,
    record_end: u64,
    stream_start: u64,
    stream_end: u64,
    times_known: bool,
    /// Part of a record reached `inner` and stays there: nothing may follow it.
    torn: bool,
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

        // descriptor: count, then (len key len value)*
        let mut pieces: [&[u8]; 4] = [b"format", o.format.as_bytes(), b"label", b""];
        let count = match o.label {
            Some(l) => {
                pieces[3] = l.as_bytes();
                2
            }
            None => 1,
        };
        let mut lens = [[0u8; 10]; 5];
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
        let header =
            record_header(KIND_STREAM, o.stream_id, 0, 0, length as u64, !payload_crc, 0, 0);
        // the container header, the record header and the descriptor, as one write
        let mut seq: [&[u8]; 11] = [&[]; 11];
        seq[0] = &h;
        seq[1] = &header;
        seq[2] = &lens[0][..lens_n[0]];
        for i in 0..2 * count {
            seq[3 + 2 * i] = &lens[i + 1][..lens_n[i + 1]];
            seq[4 + 2 * i] = pieces[i];
        }
        inner.write_parts(&seq[..3 + 4 * count])?;
        Ok(ContainerSink {
            inner,
            stream_id: o.stream_id,
            sequence: 0,
            finished: false,
            stream_ended: false,
            offset: (CONTAINER_HEADER + RECORD_HEADER + length) as u64,
            payload_bytes: 0,
            resync: false,
            record_start: 0,
            record_end: 0,
            stream_start: 0,
            stream_end: 0,
            times_known: true,
            torn: false,
        })
    }

    /// Hands `parts` to the inner sink as one write.
    fn put(&mut self, parts: &[&[u8]]) -> Result<()> {
        if self.torn {
            return Err(Error::Torn);
        }
        let r = self.inner.write_parts(parts);
        self.torn = r == Err(Error::Torn);
        r
    }

    fn data(&mut self, parts: &[&[u8]], mut flags: u8) -> Result<()> {
        if self.stream_ended {
            return Err(Error::State);
        }
        if parts.len() > MAX_PARTS {
            return Err(Error::Invalid);
        }
        let mut len = 0u64;
        let mut crc = !0;
        for p in parts {
            len += p.len() as u64;
            crc = crc32c_update(crc, p);
        }
        let resync = self.resync && len > 0;
        if resync {
            flags |= F_RESYNC;
        }
        let (t0, t1) = if len > 0 { (self.record_start, self.record_end) } else { (0, 0) };
        let header =
            record_header(KIND_DATA, self.stream_id, self.sequence, flags, len, !crc, t0, t1);
        let mut all: [&[u8]; MAX_PARTS + 1] = [&[]; MAX_PARTS + 1];
        all[0] = &header;
        all[1..=parts.len()].copy_from_slice(parts);
        self.put(&all[..=parts.len()])?;
        if resync {
            self.resync = false; // only once written: a retried record keeps it
        }
        self.sequence = self.sequence.checked_add(1).ok_or(Error::Invalid)?;
        self.offset += RECORD_HEADER as u64 + len;
        self.payload_bytes += len;
        if t1 != 0 {
            self.record_end = 0; // the chunk ended with this record
        }
        Ok(())
    }

    /// Ends the stream (an empty DATA record with STREAM_END) and the container (a MANIFEST,
    /// then the END record naming it). Nothing may be written afterwards; finishing again does
    /// nothing once it succeeded, and after a failure writes what is missing.
    pub fn finish(&mut self) -> Result<()> {
        if self.finished {
            return Ok(());
        }
        if !self.stream_ended {
            self.data(&[], F_STREAM_END)?;
            self.stream_ended = true;
        }
        // manifest (§3.5): one stream, no record index
        let (t0, t1) = if self.times_known { (self.stream_start, self.stream_end) } else { (0, 0) };
        let mut m = [0u8; 96];
        let mut n = 0;
        for v in [
            1, // version
            1, // stream count
            self.stream_id as u64,
            CONTAINER_HEADER as u64, // the stream's STREAM record
            self.sequence as u64,    // DATA records, the STREAM_END one included
            self.payload_bytes,
            t0,
            t1,
            1, // ENDED
            0, // no record index
        ] {
            n += varint::put(&mut m[n..], v);
        }
        let manifest_at = self.offset;
        let mh = record_header(KIND_MANIFEST, 0, 0, 0, n as u64, crc32c(&m[..n]), 0, 0);
        let end = manifest_at.to_be_bytes();
        let eh = record_header(KIND_END, 0, 0, 0, end.len() as u64, crc32c(&end), 0, 0);
        self.put(&[&mh, &m[..n], &eh, &end])?;
        self.offset += (2 * RECORD_HEADER + n + end.len()) as u64;
        self.finished = true;
        Ok(())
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
        self.data(&[bytes], 0)
    }
    fn write_parts(&mut self, parts: &[&[u8]]) -> Result<()> {
        if parts.iter().all(|p| p.is_empty()) {
            return Ok(());
        }
        self.data(parts, 0)
    }
    fn can_patch(&self) -> bool {
        false
    }
    fn patch(&mut self, _: u64, _: &[u8]) -> Result<()> {
        Err(Error::NotSeekable)
    }
    fn mark(&mut self, mark: Mark) {
        match mark {
            Mark::ChunkStart { start_nanos } => {
                self.resync = true;
                self.record_start = start_nanos;
                self.record_end = 0;
                if start_nanos == 0 {
                    self.times_known = false;
                } else if self.stream_start == 0 || start_nanos < self.stream_start {
                    self.stream_start = start_nanos;
                }
            }
            Mark::ChunkEnd { end_nanos } => {
                self.record_end = end_nanos;
                if end_nanos == 0 {
                    self.times_known = false;
                } else if end_nanos > self.stream_end {
                    self.stream_end = end_nanos;
                }
            }
        }
    }
}

/// A CLOSED record header (§3.3): static part with its CRC, dynamic part with its CRC.
#[allow(clippy::too_many_arguments)]
fn record_header(
    kind: u16,
    stream: u32,
    seq: u32,
    flags: u8,
    len: u64,
    payload_crc: u32,
    time_start: u64,
    time_end: u64,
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
    h[32..40].copy_from_slice(&time_start.to_be_bytes()); // 0 = unknown
    h[40..48].copy_from_slice(&time_end.to_be_bytes());
    h[48..52].copy_from_slice(&payload_crc.to_be_bytes());
    let d = crc32c(&h[20..52]);
    h[52..56].copy_from_slice(&d.to_be_bytes());
    h
}

/// Slice-by-8 tables for CRC-32C (reflected polynomial 0x82F63B78): table 0 is the bytewise
/// table, table k advances a byte through k more zero bytes.
const CRC_TABLES: [[u32; 256]; 8] = {
    let mut t = [[0u32; 256]; 8];
    let mut i = 0;
    while i < 256 {
        let mut c = i as u32;
        let mut k = 0;
        while k < 8 {
            c = if c & 1 != 0 { (c >> 1) ^ 0x82F6_3B78 } else { c >> 1 };
            k += 1;
        }
        t[0][i] = c;
        i += 1;
    }
    let mut k = 1;
    while k < 8 {
        let mut i = 0;
        while i < 256 {
            let prev = t[k - 1][i];
            t[k][i] = (prev >> 8) ^ t[0][(prev & 0xff) as usize];
            i += 1;
        }
        k += 1;
    }
    t
};

fn crc32c_update(mut crc: u32, b: &[u8]) -> u32 {
    let t = &CRC_TABLES;
    let mut blocks = b.chunks_exact(8);
    for c in &mut blocks {
        let lo = u32::from_le_bytes([c[0], c[1], c[2], c[3]]) ^ crc;
        let hi = u32::from_le_bytes([c[4], c[5], c[6], c[7]]);
        crc = t[7][(lo & 0xff) as usize]
            ^ t[6][((lo >> 8) & 0xff) as usize]
            ^ t[5][((lo >> 16) & 0xff) as usize]
            ^ t[4][(lo >> 24) as usize]
            ^ t[3][(hi & 0xff) as usize]
            ^ t[2][((hi >> 8) & 0xff) as usize]
            ^ t[1][((hi >> 16) & 0xff) as usize]
            ^ t[0][(hi >> 24) as usize];
    }
    for &x in blocks.remainder() {
        crc = t[0][((crc ^ x as u32) & 0xff) as usize] ^ (crc >> 8);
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

    #[test]
    fn slice_by_8_matches_the_bytewise_crc() {
        let bytewise = |b: &[u8]| {
            let mut c = !0u32;
            for &x in b {
                c = CRC_TABLES[0][((c ^ x as u32) & 0xff) as usize] ^ (c >> 8);
            }
            !c
        };
        let data: [u8; 300] = core::array::from_fn(|i| (i * 31 + 7) as u8);
        for len in 0..data.len() {
            for start in 0..9.min(data.len() - len) {
                let b = &data[start..start + len];
                assert_eq!(crc32c(b), bytewise(b), "len {len} at {start}");
            }
        }
    }
}
