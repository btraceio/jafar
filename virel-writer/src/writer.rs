//! The writer core: chunk framing, metadata, events, state snapshots.

use crate::sink::Sink;
use crate::varint::{self, padded4, PADDED_MAX};

/// Errors. The C ABI returns them as negative numbers (`-(code)`).
#[derive(Copy, Clone, Debug, PartialEq, Eq)]
#[repr(i32)]
pub enum Error {
    /// The sink failed to write.
    Io = 1,
    /// An event or snapshot does not fit the output buffer.
    EventTooLarge = 2,
    /// The metadata does not fit the metadata buffer.
    MetadataFull = 3,
    /// A call out of sequence (an event outside a chunk, a chunk inside a chunk, ...).
    State = 4,
    /// A finalized (non-streaming) chunk needs a sink that can patch its header.
    NotSeekable = 5,
    /// A value out of range (a size past 2^28, an empty name, ...).
    Invalid = 6,
}

pub type Result<T> = core::result::Result<T, Error>;

/// Field flags for [`Writer::define_class`].
pub const FIELD_POOLED: u32 = 1;
pub const FIELD_ARRAY: u32 = 2;

/// One field of a class definition.
#[derive(Copy, Clone)]
pub struct FieldDef<'n> {
    pub name: &'n str,
    pub class_id: u64,
    pub flags: u32,
}

/// Chunk options.
#[derive(Copy, Clone)]
pub struct ChunkOptions {
    pub start_nanos: i64,
    /// The producer's tick counter at the chunk start (informational: native event ticks are
    /// chunk-relative, spec §4.2).
    pub start_ticks: i64,
    pub ticks_per_second: i64,
    pub writer_id: u64,
    /// Streaming: the header is written once with size 0 and never needs patching; readers find
    /// the chunk's extent by walking to END_OF_PARTITION (spec §3.9.6). Works on any sink.
    pub streaming: bool,
}

const HEADER: usize = 76;
const PAD: usize = 4; // padded varint width for sizes and counts patched later

/// The registered END_OF_PARTITION event type id (spec §4.4). Declare it as an event type
/// without fields (the reference writer names it `virel.eos`).
pub const TYPE_END_OF_PARTITION: u64 = 8;
const FLAG_FINAL: u8 = 0x02;
const FLAG_STREAMING: u8 = 0x04;
const FLAG_VARINT: u8 = 0x01; // as the reference writer sets it
const SIGNATURE: u8 = 0x80;

// Strings the metadata tree itself needs, interned first so their indexes are fixed.
const S_ROOT: u64 = 0;
const S_METADATA: u64 = 1;
const S_REGION: u64 = 2;
const S_CLASS: u64 = 3;
const S_FIELD: u64 = 4;
const S_NAME: u64 = 5;
const S_ID: u64 = 6;
const S_SUPER: u64 = 7;
const S_POOL: u64 = 8;
const S_DIMENSION: u64 = 9;
const FIXED: [&str; 10] = [
    "root",
    "metadata",
    "region",
    "class",
    "field",
    "name",
    "id",
    "superType",
    "constantPool",
    "dimension",
];

#[derive(Copy, Clone, PartialEq, Eq)]
enum Frame {
    None,
    Event,
    Snapshot,
    Pool,
}

/// Writes VIRL native chunks to a sink.
pub struct Writer<'a, S: Sink> {
    sink: S,
    out: &'a mut [u8],
    used: usize,
    /// The metadata buffer: encoded string table from the front, class elements from the middle.
    meta: &'a mut [u8],
    strings_len: usize,
    string_count: u64,
    tree_start: usize,
    tree_len: usize,
    class_count: u64,
    /// Bytes handed to the sink so far.
    flushed: u64,
    in_chunk: bool,
    streaming: bool,
    chunk_start: u64,
    header: [u8; HEADER],
    last_snapshot: u64,
    frame: Frame,
    event_start: usize,
    snapshot_start: usize,
    pool_count_at: usize,
    pools: u64,
    entry_count_at: usize,
    entries: u64,
    error: Option<Error>,
}

impl<'a, S: Sink> Writer<'a, S> {
    /// `out` buffers output (events are written whole into it, so it bounds an event's size);
    /// `meta` holds the class definitions until the chunk starts.
    pub fn new(sink: S, out: &'a mut [u8], meta: &'a mut [u8]) -> Result<Self> {
        if out.len() < 256 || meta.len() < 256 {
            return Err(Error::Invalid);
        }
        let tree_start = meta.len() / 2;
        let mut w = Writer {
            sink,
            out,
            used: 0,
            meta,
            strings_len: 0,
            string_count: 0,
            tree_start,
            tree_len: 0,
            class_count: 0,
            flushed: 0,
            in_chunk: false,
            streaming: false,
            chunk_start: 0,
            header: [0; HEADER],
            last_snapshot: 0,
            frame: Frame::None,
            event_start: 0,
            snapshot_start: 0,
            pool_count_at: 0,
            pools: 0,
            entry_count_at: 0,
            entries: 0,
            error: None,
        };
        for s in FIXED {
            w.intern(s)?;
        }
        Ok(w)
    }

    pub fn sink(&self) -> &S {
        &self.sink
    }

    pub fn sink_mut(&mut self) -> &mut S {
        &mut self.sink
    }

    pub fn into_sink(self) -> S {
        self.sink
    }

    // ---------------------------------------------------------------- metadata

    fn intern(&mut self, s: &str) -> Result<u64> {
        // linear scan of the encoded table: definitions are a one-time cost
        let mut p = 0;
        let mut i = 0;
        while p < self.strings_len {
            let (len, n) = varint::get(&self.meta[p + 1..self.strings_len]).unwrap_or((0, 1));
            let start = p + 1 + n;
            if &self.meta[start..start + len as usize] == s.as_bytes() {
                return Ok(i);
            }
            p = start + len as usize;
            i += 1;
        }
        let mut tmp = [0u8; 10];
        let n = varint::put(&mut tmp, s.len() as u64);
        let need = 1 + n + s.len();
        if self.strings_len + need > self.tree_start {
            return Err(Error::MetadataFull);
        }
        let at = self.strings_len;
        self.meta[at] = 3; // UTF-8
        self.meta[at + 1..at + 1 + n].copy_from_slice(&tmp[..n]);
        self.meta[at + 1 + n..at + need].copy_from_slice(s.as_bytes());
        self.strings_len += need;
        self.string_count += 1;
        Ok(self.string_count - 1)
    }

    fn intern_number(&mut self, v: u64) -> Result<u64> {
        let mut buf = [0u8; 20];
        let s = decimal(&mut buf, v);
        self.intern(s)
    }

    fn tree_put(&mut self, v: u64) -> Result<()> {
        let mut tmp = [0u8; 10];
        let n = varint::put(&mut tmp, v);
        let at = self.tree_start + self.tree_len;
        let dst = self.meta.get_mut(at..at + n).ok_or(Error::MetadataFull)?;
        dst.copy_from_slice(&tmp[..n]);
        self.tree_len += n;
        Ok(())
    }

    /// Declares a type. Primitive types are classes without fields (`long`, `int`, ...); use
    /// `virel.String` for strings. Event types have super type `jdk.jfr.Event`. Must precede
    /// the chunk that uses it; definitions apply to every later chunk.
    pub fn define_class(
        &mut self,
        name: &str,
        id: u64,
        super_type: Option<&str>,
        fields: &[FieldDef<'_>],
    ) -> Result<()> {
        if self.in_chunk {
            return Err(Error::State);
        }
        if name.is_empty() {
            return Err(Error::Invalid);
        }
        // intern everything first, so the tree is written in one go
        let name_i = self.intern(name)?;
        let id_i = self.intern_number(id)?;
        let super_i = match super_type {
            Some(s) => Some(self.intern(s)?),
            None => None,
        };
        let zero = self.intern("0")?;
        let one = self.intern("1")?;
        let mark = self.tree_len;
        let r = (|| {
            self.tree_put(S_CLASS)?;
            self.tree_put(2 + super_i.is_some() as u64)?;
            self.tree_put(S_NAME)?;
            self.tree_put(name_i)?;
            self.tree_put(S_ID)?;
            self.tree_put(id_i)?;
            if let Some(s) = super_i {
                self.tree_put(S_SUPER)?;
                self.tree_put(s)?;
            }
            self.tree_put(fields.len() as u64)?;
            for f in fields {
                let fname = self.intern(f.name)?;
                let class = self.intern_number(f.class_id)?;
                let pooled = f.flags & FIELD_POOLED != 0;
                let array = f.flags & FIELD_ARRAY != 0;
                self.tree_put(S_FIELD)?;
                self.tree_put(2 + pooled as u64 + array as u64)?;
                self.tree_put(S_NAME)?;
                self.tree_put(fname)?;
                self.tree_put(S_CLASS)?;
                self.tree_put(class)?;
                if pooled {
                    // the reference writer writes "0"; readers take the attribute's presence
                    self.tree_put(S_POOL)?;
                    self.tree_put(zero)?;
                }
                if array {
                    self.tree_put(S_DIMENSION)?;
                    self.tree_put(one)?;
                }
                self.tree_put(0)?; // no children
            }
            Ok(())
        })();
        if r.is_err() {
            self.tree_len = mark;
            return r;
        }
        self.class_count += 1;
        Ok(())
    }

    // ---------------------------------------------------------------- output

    fn flush_out(&mut self) -> Result<()> {
        if self.used > 0 {
            self.sink.write(&self.out[..self.used])?;
            self.flushed += self.used as u64;
            self.used = 0;
        }
        Ok(())
    }

    /// Hands buffered output to the sink.
    pub fn flush(&mut self) -> Result<()> {
        if self.frame != Frame::None {
            return Err(Error::State);
        }
        self.flush_out()
    }

    /// The chunk-relative offset of the next byte.
    fn chunk_pos(&self) -> u64 {
        self.flushed + self.used as u64 - self.chunk_start
    }

    #[inline]
    fn put_raw(&mut self, b: &[u8]) {
        let end = self.used + b.len();
        match self.out.get_mut(self.used..end) {
            Some(dst) => {
                dst.copy_from_slice(b);
                self.used = end;
            }
            None => self.error = Some(Error::EventTooLarge),
        }
    }

    #[inline]
    fn put_u64(&mut self, v: u64) {
        if self.out.len() - self.used >= 10 {
            let n = varint::put(&mut self.out[self.used..], v);
            self.used += n;
        } else {
            self.error = Some(Error::EventTooLarge);
        }
    }

    fn reserve_padded(&mut self) -> usize {
        let at = self.used;
        self.put_raw(&[0x80, 0x80, 0x80, 0x00]);
        at
    }

    fn patch_padded(&mut self, at: usize, v: u64) -> Result<()> {
        if v > PADDED_MAX {
            return Err(Error::Invalid);
        }
        self.out[at..at + PAD].copy_from_slice(&padded4(v));
        Ok(())
    }

    fn take_error(&mut self) -> Result<()> {
        match self.error.take() {
            Some(e) => Err(e),
            None => Ok(()),
        }
    }

    // ---------------------------------------------------------------- chunks

    /// Starts a chunk: writes its header and the metadata event.
    pub fn begin_chunk(&mut self, o: &ChunkOptions) -> Result<()> {
        if self.in_chunk || self.frame != Frame::None {
            return Err(Error::State);
        }
        if o.ticks_per_second <= 0 {
            return Err(Error::Invalid);
        }
        if !o.streaming && !self.sink.can_patch() {
            return Err(Error::NotSeekable);
        }
        self.flush_out()?;
        self.chunk_start = self.flushed;
        self.streaming = o.streaming;
        self.last_snapshot = 0;
        let h = &mut self.header;
        *h = [0; HEADER];
        h[0..4].copy_from_slice(b"VIRL");
        h[4..6].copy_from_slice(&0u16.to_be_bytes()); // native major 0
        h[6..8].copy_from_slice(&1u16.to_be_bytes()); // draft 0.1
                                                      // size (8) stays 0 until finalized; the metadata follows the header
        h[24..32].copy_from_slice(&(HEADER as u64).to_be_bytes());
        h[32..40].copy_from_slice(&o.start_nanos.to_be_bytes());
        h[48..56].copy_from_slice(&o.start_ticks.to_be_bytes());
        h[56..64].copy_from_slice(&o.ticks_per_second.to_be_bytes());
        h[64] = if o.streaming { 0 } else { 1 }; // a finalized chunk is "being written" until closed
        h[66] = SIGNATURE;
        h[67] = FLAG_VARINT | if o.streaming { FLAG_STREAMING } else { 0 };
        h[68..76].copy_from_slice(&o.writer_id.to_be_bytes());
        let header = self.header;
        self.put_raw(&header);
        self.in_chunk = true;
        self.write_metadata()
    }

    fn write_metadata(&mut self) -> Result<()> {
        // [size][type 0][start 0][duration 0][metadata id 1][encoding 0][strings][tree]
        let mut prefix = [0u8; 64];
        let mut n = 0;
        for v in [0u64, 0, 0, 1, 0, self.string_count] {
            n += varint::put(&mut prefix[n..], v);
        }
        let mut tree_head = [0u8; 64];
        let mut t = 0;
        for v in [S_ROOT, 0, 2, S_METADATA, 0, self.class_count] {
            t += varint::put(&mut tree_head[t..], v);
        }
        let tail = [S_REGION as u8, 0, 0];
        let body = n + self.strings_len + t + self.tree_len + tail.len();
        let total = (PAD + body) as u64;
        if total > PADDED_MAX {
            return Err(Error::MetadataFull);
        }
        self.put_raw(&padded4(total));
        self.put_raw(&prefix[..n]);
        self.take_error()?;
        // the string table and tree go straight to the sink: they may exceed the out buffer
        self.flush_out()?;
        self.sink.write(&self.meta[..self.strings_len])?;
        self.sink.write(&tree_head[..t])?;
        let (s, e) = (self.tree_start, self.tree_start + self.tree_len);
        self.sink.write(&self.meta[s..e])?;
        self.sink.write(&tail)?;
        self.flushed += (self.strings_len + t + self.tree_len + tail.len()) as u64;
        Ok(())
    }

    /// Ends the chunk: writes END_OF_PARTITION and flushes. A finalized chunk, or a streaming
    /// one when `finalize` is set and the sink can patch, gets its header patched (size, last
    /// snapshot, duration; STREAMING cleared; FINAL-CHUNK if `final_chunk`).
    pub fn end_chunk(
        &mut self,
        duration_nanos: i64,
        finalize: bool,
        final_chunk: bool,
    ) -> Result<()> {
        if !self.in_chunk || self.frame != Frame::None {
            return Err(Error::State);
        }
        self.put_raw(&[0x83, 0x00, TYPE_END_OF_PARTITION as u8]); // size 3 (padded), type 8
        self.take_error()?;
        self.flush_out()?;
        self.in_chunk = false;
        if self.streaming && !(finalize && self.sink.can_patch()) {
            return Ok(());
        }
        let size = self.flushed - self.chunk_start;
        let h = &mut self.header;
        h[8..16].copy_from_slice(&size.to_be_bytes());
        h[16..24].copy_from_slice(&self.last_snapshot.to_be_bytes());
        h[40..48].copy_from_slice(&duration_nanos.to_be_bytes());
        h[64] = 0;
        h[67] = (h[67] & !FLAG_STREAMING) | if final_chunk { FLAG_FINAL } else { 0 };
        // posthoc fields first, then the flags byte, so a concurrent reader never sees size 0
        // with STREAMING clear (spec §3.9.6)
        let header = self.header;
        self.sink.patch(self.chunk_start + 8, &header[8..67])?;
        self.sink.patch(self.chunk_start + 67, &header[67..68])?;
        Ok(())
    }

    // ---------------------------------------------------------------- events

    /// Starts an event of type `type_id`. Write its fields with the `put_*` methods, in
    /// declaration order; the first is usually `startTime`, in ticks since the chunk start.
    #[inline]
    pub fn begin_event(&mut self, type_id: u64) -> Result<()> {
        if !self.in_chunk || self.frame != Frame::None {
            return Err(Error::State);
        }
        if self.used > self.out.len() / 2 {
            self.flush_out()?;
        }
        self.frame = Frame::Event;
        self.event_start = self.reserve_padded();
        self.put_u64(type_id);
        Ok(())
    }

    #[inline]
    pub fn end_event(&mut self) -> Result<()> {
        if self.frame != Frame::Event {
            return Err(Error::State);
        }
        self.frame = Frame::None;
        if let Err(e) = self.take_error() {
            self.used = self.event_start; // drop the partial event
            return Err(e);
        }
        let size = (self.used - self.event_start) as u64;
        self.patch_padded(self.event_start, size)
    }

    /// Drops the event being written.
    pub fn abort_event(&mut self) {
        if self.frame == Frame::Event {
            self.used = self.event_start;
            self.frame = Frame::None;
            self.error = None;
        }
    }

    /// A `long`, `int`, `short`, `char`, a pool key, an array length.
    #[inline]
    pub fn put_long(&mut self, v: i64) {
        self.put_u64(v as u64)
    }
    #[inline]
    pub fn put_byte(&mut self, v: i8) {
        self.put_raw(&[v as u8])
    }
    #[inline]
    pub fn put_boolean(&mut self, v: bool) {
        self.put_raw(&[v as u8])
    }
    #[inline]
    pub fn put_float(&mut self, v: f32) {
        self.put_raw(&v.to_bits().to_be_bytes())
    }
    #[inline]
    pub fn put_double(&mut self, v: f64) {
        self.put_raw(&v.to_bits().to_be_bytes())
    }
    /// A UTF-8 string field, inline.
    #[inline]
    pub fn put_string(&mut self, s: &str) {
        self.put_string_bytes(s.as_bytes())
    }
    /// A string field given as UTF-8 bytes, inline. The bytes are not validated.
    #[inline]
    pub fn put_string_bytes(&mut self, b: &[u8]) {
        self.put_raw(&[3]);
        self.put_u64(b.len() as u64);
        self.put_raw(b)
    }
    /// A null string.
    #[inline]
    pub fn put_null_string(&mut self) {
        self.put_raw(&[0])
    }
    /// A string field holding raw bytes (VIREL BYTES, tag 6).
    #[inline]
    pub fn put_bytes(&mut self, b: &[u8]) {
        self.put_raw(&[6]);
        self.put_u64(b.len() as u64);
        self.put_raw(b)
    }
    /// A pooled string field: a key into the `virel.String` pool (0 = null).
    #[inline]
    pub fn put_string_ref(&mut self, key: u64) {
        self.put_raw(&[2]);
        self.put_u64(key)
    }
    /// A pooled non-string field: the key (0 = null).
    #[inline]
    pub fn put_ref(&mut self, key: u64) {
        self.put_u64(key)
    }

    // ---------------------------------------------------------------- state snapshots

    /// Starts a state snapshot (constant pools). Add pools with [`Writer::begin_pool`].
    pub fn begin_snapshot(&mut self, flush: bool) -> Result<()> {
        if !self.in_chunk || self.frame != Frame::None {
            return Err(Error::State);
        }
        if self.used > self.out.len() / 2 {
            self.flush_out()?;
        }
        let pos = self.chunk_pos();
        self.frame = Frame::Snapshot;
        self.snapshot_start = self.reserve_padded();
        self.put_u64(1);
        self.put_u64(0); // start
        self.put_u64(0); // duration
        let delta = if self.last_snapshot == 0 {
            0
        } else {
            self.last_snapshot.wrapping_sub(pos) // backwards to the previous snapshot
        };
        self.put_u64(delta);
        self.put_raw(&[flush as u8]);
        self.pool_count_at = self.reserve_padded();
        self.pools = 0;
        Ok(())
    }

    /// Starts the pool of type `type_id` in the snapshot. Each entry is [`Writer::pool_entry`]
    /// with its key, then the entry's fields with the `put_*` methods.
    pub fn begin_pool(&mut self, type_id: u64) -> Result<()> {
        match self.frame {
            Frame::Snapshot => {}
            Frame::Pool => self.close_pool()?,
            _ => return Err(Error::State),
        }
        self.put_u64(type_id);
        self.entry_count_at = self.reserve_padded();
        self.entries = 0;
        self.pools += 1;
        self.frame = Frame::Pool;
        Ok(())
    }

    /// Starts a pool entry with key `key` (non-zero).
    #[inline]
    pub fn pool_entry(&mut self, key: u64) -> Result<()> {
        if self.frame != Frame::Pool || key == 0 {
            return Err(Error::State);
        }
        self.put_u64(key);
        self.entries += 1;
        Ok(())
    }

    fn close_pool(&mut self) -> Result<()> {
        self.frame = Frame::Snapshot;
        if self.error.is_some() {
            return Ok(()); // reported at end_snapshot
        }
        self.patch_padded(self.entry_count_at, self.entries)
    }

    pub fn end_snapshot(&mut self) -> Result<()> {
        match self.frame {
            Frame::Snapshot => {}
            Frame::Pool => self.close_pool()?,
            _ => return Err(Error::State),
        }
        self.frame = Frame::None;
        if let Err(e) = self.take_error() {
            self.used = self.snapshot_start;
            return Err(e);
        }
        self.patch_padded(self.pool_count_at, self.pools)?;
        let size = (self.used - self.snapshot_start) as u64;
        self.patch_padded(self.snapshot_start, size)?;
        self.last_snapshot = self.chunk_pos() - size;
        Ok(())
    }
}

fn decimal(buf: &mut [u8; 20], mut v: u64) -> &str {
    let mut i = buf.len();
    loop {
        i -= 1;
        buf[i] = b'0' + (v % 10) as u8;
        v /= 10;
        if v == 0 {
            break;
        }
    }
    // only ASCII digits were written
    core::str::from_utf8(&buf[i..]).unwrap_or("0")
}
