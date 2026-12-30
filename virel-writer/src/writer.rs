//! The writer core: chunk framing, metadata, events, state snapshots.

use crate::sink::{Mark, Sink};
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
    /// A call out of sequence (an event outside a chunk, a chunk inside a chunk, a field value
    /// outside an event or pool entry, a call on a closed writer, ...).
    State = 4,
    /// A finalized (non-streaming) chunk needs a sink that can patch its header.
    NotSeekable = 5,
    /// A value out of range (a size past 2^28, an empty name, an undeclared or duplicate type
    /// id, ...).
    Invalid = 6,
    /// The sink took part of a write and cannot take it back (a pipe, a socket, an append-only
    /// file, a container over a callback): writing on would corrupt what it holds, so the writer
    /// takes no more. What was written before that write reads back.
    Torn = 7,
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
    /// Wall clock at the chunk start, in UNIX epoch nanoseconds.
    pub start_nanos: i64,
    /// The producer's tick counter at the chunk start (informational: native event ticks are
    /// chunk-relative, spec §4.2).
    pub start_ticks: i64,
    pub ticks_per_second: i64,
    pub writer_id: u64,
    /// Streaming: the header is written once with size 0 and STREAMING set; readers find the
    /// chunk's extent by walking to END_OF_PARTITION (spec §3.9.6). Works on any sink. Without
    /// it the chunk is finalized when it ends, which needs a sink that can patch.
    pub streaming: bool,
}

const HEADER: usize = 76;
const PAD: usize = 4; // padded varint width for sizes and counts patched later

/// The registered END_OF_PARTITION event type id (spec §4.4). The writer declares it as
/// `virel.eos` (an event type without fields) when a chunk starts and it is not declared yet.
pub const TYPE_END_OF_PARTITION: u64 = 8;
/// The first id of the SYSTEM/RESERVED range (spec §5.3): ids from here up are format-internal.
pub const TYPE_RESERVED_FROM: u64 = 1 << 62;
const EVENT_SUPER: &str = "jdk.jfr.Event";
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
    chunk_start_nanos: i64,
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
    /// A field value was written outside an event or pool entry (and ignored); reported as
    /// [`Error::State`] by the next call that returns a result.
    misuse: bool,
    /// The sink failed with [`Error::Torn`]: it is sent nothing more.
    torn: bool,
    /// A chunk was ended as the final one: no chunk may follow.
    ended_final: bool,
    /// END_OF_PARTITION of the open chunk is written: no record may follow it, and a retried
    /// `end_chunk` does not write it again.
    end_written: bool,
    /// The last chunk ended has a finalized header (STREAMING cleared) that `close` can mark
    /// FINAL-CHUNK.
    last_finalized: bool,
    closed: bool,
    /// `close` succeeded; until then a failed `close` may be called again.
    close_done: bool,
    /// Type ids already checked against the declarations, direct-mapped by their low bits.
    known: [u64; 16],
    known_valid: u16,
}

fn rd(t: &[u8], p: &mut usize) -> u64 {
    match varint::get(&t[*p..]) {
        Some((v, n)) => {
            *p += n;
            v
        }
        None => {
            *p = t.len();
            0
        }
    }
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
            chunk_start_nanos: 0,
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
            misuse: false,
            torn: false,
            ended_final: false,
            end_written: false,
            last_finalized: false,
            closed: false,
            close_done: false,
            known: [0; 16],
            known_valid: 0,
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

    /// Whether a chunk is open.
    pub fn in_chunk(&self) -> bool {
        self.in_chunk
    }

    /// Fails a call on a closed writer, and reports field values that were written outside an
    /// event or pool entry since the last call.
    #[inline(always)]
    fn check(&mut self) -> Result<()> {
        if !(self.closed | self.misuse) {
            return Ok(());
        }
        self.check_slow()
    }

    #[cold]
    #[inline(never)]
    fn check_slow(&mut self) -> Result<()> {
        if self.closed {
            return Err(Error::State);
        }
        if self.misuse {
            self.misuse = false;
            return Err(Error::State);
        }
        Ok(())
    }

    // ---------------------------------------------------------------- metadata

    fn find(&self, s: &str) -> Option<u64> {
        // linear scan of the encoded table: definitions are a one-time cost
        let mut p = 0;
        let mut i = 0;
        while p < self.strings_len {
            let (len, n) = varint::get(&self.meta[p + 1..self.strings_len]).unwrap_or((0, 1));
            let start = p + 1 + n;
            if &self.meta[start..start + len as usize] == s.as_bytes() {
                return Some(i);
            }
            p = start + len as usize;
            i += 1;
        }
        None
    }

    fn intern(&mut self, s: &str) -> Result<u64> {
        if let Some(i) = self.find(s) {
            return Ok(i);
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

    /// Walks the class elements: `f(true, id)` for each class id, `f(false, class)` for each
    /// field's class (both as string table indexes). Stops when `f` returns true.
    fn walk(&self, f: &mut dyn FnMut(bool, u64) -> bool) -> bool {
        let t = &self.meta[self.tree_start..self.tree_start + self.tree_len];
        let mut p = 0;
        while p < t.len() {
            rd(t, &mut p); // "class"
            for _ in 0..rd(t, &mut p) {
                let (k, v) = (rd(t, &mut p), rd(t, &mut p));
                if k == S_ID && f(true, v) {
                    return true;
                }
            }
            for _ in 0..rd(t, &mut p) {
                rd(t, &mut p); // "field"
                for _ in 0..rd(t, &mut p) {
                    let (k, v) = (rd(t, &mut p), rd(t, &mut p));
                    if k == S_CLASS && f(false, v) {
                        return true;
                    }
                }
                rd(t, &mut p); // no children
            }
        }
        false
    }

    fn class_declared(&self, id_index: u64) -> bool {
        self.walk(&mut |class, v| class && v == id_index)
    }

    /// Whether type `id` is declared.
    pub fn is_declared(&self, id: u64) -> bool {
        let mut buf = [0u8; 20];
        match self.find(decimal(&mut buf, id)) {
            Some(i) => self.class_declared(i),
            None => false,
        }
    }

    /// Type `id` is declared; checked once per id through a small cache, so the event path
    /// rarely walks the definitions.
    #[inline(always)]
    fn check_type(&mut self, id: u64) -> Result<()> {
        let slot = (id & 15) as usize;
        if self.known_valid & (1 << slot) != 0 && self.known[slot] == id {
            return Ok(());
        }
        self.check_type_slow(id)
    }

    #[cold]
    #[inline(never)]
    fn check_type_slow(&mut self, id: u64) -> Result<()> {
        let slot = (id & 15) as usize;
        if !self.is_declared(id) {
            return Err(Error::Invalid);
        }
        self.known[slot] = id;
        self.known_valid |= 1 << slot;
        Ok(())
    }

    /// Declares a type. Primitive types are classes without fields (`long`, `int`, ...); use
    /// `virel.String` for strings. Event types have super type `jdk.jfr.Event`. Must precede
    /// the chunk that uses it; definitions apply to every later chunk. A type id is declared
    /// once ([`Error::Invalid`] otherwise, spec §5.1). A field may name a type declared later;
    /// every field's type must be declared when a chunk starts.
    pub fn define_class(
        &mut self,
        name: &str,
        id: u64,
        super_type: Option<&str>,
        fields: &[FieldDef<'_>],
    ) -> Result<()> {
        self.check()?;
        if self.in_chunk {
            return Err(Error::State);
        }
        if name.is_empty() || fields.iter().any(|f| f.name.is_empty()) {
            return Err(Error::Invalid);
        }
        if self.is_declared(id) || !id_allowed(name, id, fields.len()) {
            return Err(Error::Invalid);
        }
        // intern everything first, so the tree is written in one go; a definition that does
        // not fit leaves at most unused strings behind, never part of a class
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

    /// The number of classes declared.
    pub fn class_count(&self) -> u64 {
        self.class_count
    }

    // ---------------------------------------------------------------- output

    fn flush_out(&mut self) -> Result<()> {
        if self.torn {
            return Err(Error::Torn);
        }
        if self.used > 0 {
            let r = self.sink.write(&self.out[..self.used]);
            self.torn = r == Err(Error::Torn);
            r?;
            self.flushed += self.used as u64;
            self.used = 0;
        }
        Ok(())
    }

    /// Hands buffered output to the sink.
    pub fn flush(&mut self) -> Result<()> {
        self.check()?;
        if self.frame != Frame::None {
            return Err(Error::State);
        }
        self.flush_out()
    }

    /// The chunk-relative offset of the next byte.
    fn chunk_pos(&self) -> u64 {
        self.flushed + self.used as u64 - self.chunk_start
    }

    #[inline(always)]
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

    #[inline(always)]
    fn put_u64(&mut self, v: u64) {
        if self.out.len() - self.used >= 10 {
            let n = varint::put(&mut self.out[self.used..], v);
            self.used += n;
        } else {
            self.error = Some(Error::EventTooLarge);
        }
    }

    /// Whether a field value may be written now: inside an event, or inside a pool entry.
    /// Otherwise the value is ignored and the next call that returns a result fails with
    /// [`Error::State`].
    #[inline]
    fn value_ok(&mut self) -> bool {
        let ok = match self.frame {
            Frame::Event => true,
            Frame::Pool => self.entries > 0,
            _ => false,
        };
        if !ok {
            self.misuse = true;
        }
        ok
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
    ///
    /// Every chunk's header is first written in the streaming state (size 0, STREAMING set,
    /// spec §3.9.6), so a reader of a chunk cut short by a crash walks its events. A finalized
    /// chunk is finalized when it ends (finalize-on-close).
    pub fn begin_chunk(&mut self, o: &ChunkOptions) -> Result<()> {
        self.check()?;
        if self.in_chunk || self.frame != Frame::None || self.ended_final {
            return Err(Error::State);
        }
        if o.ticks_per_second <= 0 {
            return Err(Error::Invalid);
        }
        if !o.streaming && !self.sink.can_patch() {
            return Err(Error::NotSeekable);
        }
        if !self.is_declared(TYPE_END_OF_PARTITION) {
            self.define_class("virel.eos", TYPE_END_OF_PARTITION, Some(EVENT_SUPER), &[])?;
        }
        // every field's type is declared (§5.1: the metadata carries the full declared set)
        if self.walk(&mut |class, v| !class && !self.class_declared(v)) {
            return Err(Error::Invalid);
        }
        self.flush_out()?;
        self.sink.mark(Mark::ChunkStart { start_nanos: o.start_nanos.max(0) as u64 });
        self.chunk_start = self.flushed;
        self.chunk_start_nanos = o.start_nanos;
        self.streaming = o.streaming;
        self.last_snapshot = 0;
        let h = &mut self.header;
        *h = [0; HEADER];
        h[0..4].copy_from_slice(b"VIRL");
        h[4..6].copy_from_slice(&0u16.to_be_bytes()); // native major 0
        h[6..8].copy_from_slice(&1u16.to_be_bytes()); // draft 0.1
                                                      // size (8) is 0 while streaming; the metadata follows the header
        h[24..32].copy_from_slice(&(HEADER as u64).to_be_bytes());
        h[32..40].copy_from_slice(&o.start_nanos.to_be_bytes());
        h[48..56].copy_from_slice(&o.start_ticks.to_be_bytes());
        h[56..64].copy_from_slice(&o.ticks_per_second.to_be_bytes());
        // file state (64) 0: a streaming header is never patched while it is written
        h[66] = SIGNATURE;
        h[67] = FLAG_VARINT | FLAG_STREAMING;
        h[68..76].copy_from_slice(&o.writer_id.to_be_bytes());
        let header = self.header;
        self.put_raw(&header);
        // the output buffer is empty before the header: a failure leaves nothing of the chunk
        let r = self.write_metadata();
        if r.is_err() {
            self.used = 0;
            self.error = None;
            return r;
        }
        self.in_chunk = true;
        self.end_written = false;
        self.last_finalized = false;
        Ok(())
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
        let (s, e) = (self.tree_start, self.tree_start + self.tree_len);
        let rest = self.strings_len + t + self.tree_len + tail.len();
        if self.out.len() - self.used >= rest {
            // into the output buffer, so the header, the metadata and the first events go to
            // the sink as one write (a container makes one record of a small chunk)
            let mut at = self.used;
            for part in [&self.meta[..self.strings_len], &tree_head[..t], &self.meta[s..e], &tail] {
                self.out[at..at + part.len()].copy_from_slice(part);
                at += part.len();
            }
            self.used = at;
            return Ok(());
        }
        // larger than the output buffer: straight to the sink, still as one write
        let parts: [&[u8]; 5] = [
            &self.out[..self.used],
            &self.meta[..self.strings_len],
            &tree_head[..t],
            &self.meta[s..e],
            &tail,
        ];
        let r = self.sink.write_parts(&parts);
        self.torn = r == Err(Error::Torn);
        r?;
        self.flushed += (self.used + rest) as u64;
        self.used = 0;
        Ok(())
    }

    /// Ends the chunk: writes END_OF_PARTITION and flushes. A finalized chunk, or a streaming
    /// one when `finalize` is set and the sink can patch, then gets its header patched: size,
    /// last snapshot, duration and FINAL-CHUNK (if `final_chunk`) first, STREAMING cleared last,
    /// so a concurrent reader never sees size 0 with STREAMING clear (spec §3.9.6). A chunk
    /// ended with `final_chunk` is the last: no chunk may follow it. If the sink fails, the
    /// chunk stays open but takes no more records; calling `end_chunk` again retries without
    /// writing END_OF_PARTITION twice, unless the sink failed with [`Error::Torn`].
    pub fn end_chunk(
        &mut self,
        duration_nanos: i64,
        finalize: bool,
        final_chunk: bool,
    ) -> Result<()> {
        self.check()?;
        if !self.in_chunk || self.frame != Frame::None {
            return Err(Error::State);
        }
        if !self.end_written {
            if self.out.len() - self.used < 3 {
                self.flush_out()?; // a last record that ends at the end of the buffer
            }
            self.put_raw(&[0x83, 0x00, TYPE_END_OF_PARTITION as u8]); // size 3 (padded), type 8
            self.take_error()?;
            self.end_written = true;
        }
        let end_nanos = if self.chunk_start_nanos > 0 && duration_nanos > 0 {
            self.chunk_start_nanos.saturating_add(duration_nanos) as u64
        } else {
            0
        };
        self.sink.mark(Mark::ChunkEnd { end_nanos });
        self.flush_out()?;
        let patch = !self.streaming || (finalize && self.sink.can_patch());
        if patch {
            // both patches are idempotent: a retry after a failure redoes them
            let size = self.flushed - self.chunk_start;
            let h = &mut self.header;
            h[8..16].copy_from_slice(&size.to_be_bytes());
            h[16..24].copy_from_slice(&self.last_snapshot.to_be_bytes());
            h[40..48].copy_from_slice(&duration_nanos.to_be_bytes());
            h[67] |= FLAG_STREAMING;
            if final_chunk {
                h[67] |= FLAG_FINAL;
            } else {
                h[67] &= !FLAG_FINAL;
            }
            let header = self.header;
            self.sink.patch(self.chunk_start + 8, &header[8..68])?;
            self.header[67] &= !FLAG_STREAMING;
            self.sink.patch(self.chunk_start + 67, &[self.header[67]])?;
        }
        self.in_chunk = false;
        self.end_written = false;
        self.ended_final = final_chunk;
        self.last_finalized = patch;
        Ok(())
    }

    // ---------------------------------------------------------------- events

    /// Starts an event of type `type_id` (declared; [`Error::Invalid`] otherwise). Write its
    /// fields with the `put_*` methods, in declaration order; the first is usually `startTime`,
    /// in ticks since the chunk start.
    #[inline]
    pub fn begin_event(&mut self, type_id: u64) -> Result<()> {
        self.check()?;
        if !self.in_chunk || self.frame != Frame::None || self.end_written {
            return Err(Error::State);
        }
        if type_id == TYPE_END_OF_PARTITION {
            return Err(Error::Invalid); // the writer ends the chunk itself (end_chunk)
        }
        self.check_type(type_id)?;
        if self.used > self.out.len() / 2 {
            self.flush_out()?;
        }
        self.frame = Frame::Event;
        self.event_start = self.reserve_padded();
        self.put_u64(type_id);
        Ok(())
    }

    /// Ends the event. An event that overflowed the output buffer, or is larger than 2^28 − 1
    /// bytes, fails and is dropped.
    #[inline]
    pub fn end_event(&mut self) -> Result<()> {
        if self.frame != Frame::Event {
            self.misuse = false; // reported here
            return Err(Error::State);
        }
        self.frame = Frame::None;
        let r = self.take_error().and_then(|()| {
            let size = (self.used - self.event_start) as u64;
            self.patch_padded(self.event_start, size)
        });
        if r.is_err() {
            self.used = self.event_start; // drop the event
        }
        r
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
        if self.value_ok() {
            self.put_u64(v as u64)
        }
    }
    #[inline]
    pub fn put_byte(&mut self, v: i8) {
        if self.value_ok() {
            self.put_raw(&[v as u8])
        }
    }
    #[inline]
    pub fn put_boolean(&mut self, v: bool) {
        if self.value_ok() {
            self.put_raw(&[v as u8])
        }
    }
    #[inline]
    pub fn put_float(&mut self, v: f32) {
        if self.value_ok() {
            self.put_raw(&v.to_bits().to_be_bytes())
        }
    }
    #[inline]
    pub fn put_double(&mut self, v: f64) {
        if self.value_ok() {
            self.put_raw(&v.to_bits().to_be_bytes())
        }
    }
    /// A UTF-8 string field, inline.
    #[inline]
    pub fn put_string(&mut self, s: &str) {
        self.put_string_bytes(s.as_bytes())
    }
    /// A string field given as UTF-8 bytes, inline. The bytes are not validated.
    #[inline]
    pub fn put_string_bytes(&mut self, b: &[u8]) {
        if self.value_ok() {
            self.put_raw(&[3]);
            self.put_u64(b.len() as u64);
            self.put_raw(b)
        }
    }
    /// A null string.
    #[inline]
    pub fn put_null_string(&mut self) {
        if self.value_ok() {
            self.put_raw(&[0])
        }
    }
    /// A string field holding raw bytes (VIREL BYTES, tag 6).
    #[inline]
    pub fn put_bytes(&mut self, b: &[u8]) {
        if self.value_ok() {
            self.put_raw(&[6]);
            self.put_u64(b.len() as u64);
            self.put_raw(b)
        }
    }
    /// A pooled string field: a key into the `virel.String` pool (0 = null).
    #[inline]
    pub fn put_string_ref(&mut self, key: u64) {
        if self.value_ok() {
            self.put_raw(&[2]);
            self.put_u64(key)
        }
    }
    /// A pooled non-string field: the key (0 = null).
    #[inline]
    pub fn put_ref(&mut self, key: u64) {
        if self.value_ok() {
            self.put_u64(key)
        }
    }

    // ---------------------------------------------------------------- state snapshots

    /// Starts a state snapshot (constant pools) at `start_ticks` (chunk-relative, like event
    /// ticks: not before the events written so far, spec §4.2). Add pools with
    /// [`Writer::begin_pool`]. `flush` marks it as a flush point.
    pub fn begin_snapshot(&mut self, start_ticks: i64, flush: bool) -> Result<()> {
        self.check()?;
        if !self.in_chunk || self.frame != Frame::None || self.end_written {
            return Err(Error::State);
        }
        if self.used > self.out.len() / 2 {
            self.flush_out()?;
        }
        let pos = self.chunk_pos();
        self.frame = Frame::Snapshot;
        self.snapshot_start = self.reserve_padded();
        self.put_u64(1);
        self.put_u64(start_ticks as u64);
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
        self.entries = 0;
        Ok(())
    }

    /// Starts the pool of type `type_id` (declared) in the snapshot. Each entry is
    /// [`Writer::pool_entry`] with its key, then the entry's fields with the `put_*` methods.
    pub fn begin_pool(&mut self, type_id: u64) -> Result<()> {
        match self.frame {
            Frame::Snapshot => {}
            Frame::Pool => self.close_pool(),
            _ => {
                self.misuse = false; // reported here
                return Err(Error::State);
            }
        }
        if let Err(e) = self.check_type(type_id) {
            self.error = Some(e); // the snapshot is dropped at end_snapshot
            return Err(e);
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
            self.misuse = false; // reported here
            return Err(Error::State);
        }
        self.put_u64(key);
        self.entries += 1;
        Ok(())
    }

    /// Patches the open pool's entry count; a count past 2^28 − 1 fails the snapshot.
    fn close_pool(&mut self) {
        self.frame = Frame::Snapshot;
        if self.error.is_none() {
            if let Err(e) = self.patch_padded(self.entry_count_at, self.entries) {
                self.error = Some(e);
            }
        }
        self.entries = 0;
    }

    /// Ends the snapshot. A snapshot that overflowed the output buffer, is larger than
    /// 2^28 − 1 bytes, or has a pool of an undeclared type, fails and is dropped.
    pub fn end_snapshot(&mut self) -> Result<()> {
        match self.frame {
            Frame::Snapshot => {}
            Frame::Pool => self.close_pool(),
            _ => {
                self.misuse = false; // reported here
                return Err(Error::State);
            }
        }
        self.frame = Frame::None;
        let r = self.take_error().and_then(|()| {
            self.patch_padded(self.pool_count_at, self.pools)?;
            let size = (self.used - self.snapshot_start) as u64;
            self.patch_padded(self.snapshot_start, size)?;
            Ok(size)
        });
        match r {
            Ok(size) => {
                self.last_snapshot = self.chunk_pos() - size;
                Ok(())
            }
            Err(e) => {
                self.used = self.snapshot_start;
                Err(e)
            }
        }
    }

    /// Drops the snapshot being written.
    pub fn abort_snapshot(&mut self) {
        if self.frame == Frame::Snapshot || self.frame == Frame::Pool {
            self.used = self.snapshot_start;
            self.frame = Frame::None;
            self.error = None;
        }
    }

    // ---------------------------------------------------------------- close

    /// Drops an unfinished event or snapshot, ends an open chunk (duration 0, finalized when
    /// the sink can patch, as the final chunk) and flushes. With no chunk open, it marks the
    /// last chunk FINAL-CHUNK when that chunk was finalized and the sink can patch, so the
    /// stream reads as ended cleanly (spec §3.9.6, finalization). Every later call fails with
    /// [`Error::State`]; closing again does nothing once it succeeded, and after a failure
    /// retries what is left.
    pub fn close(&mut self) -> Result<()> {
        if self.close_done {
            return Ok(());
        }
        self.closed = false; // a retry after a failed close redoes what is left
        self.abort_event();
        self.abort_snapshot();
        self.misuse = false;
        let r = if self.in_chunk {
            self.end_chunk(0, true, true)
        } else if self.last_finalized && !self.ended_final && self.sink.can_patch() {
            // the stream ends cleanly here: mark its last chunk (spec §3.9.6, finalization)
            self.header[67] |= FLAG_FINAL;
            let flags = self.header[67];
            let r =
                self.flush_out().and_then(|()| self.sink.patch(self.chunk_start + 67, &[flags]));
            self.ended_final = r.is_ok();
            r
        } else {
            self.flush_out()
        };
        self.closed = true;
        self.close_done = r.is_ok();
        r
    }
}

/// Whether a class may take `id`: not a bootstrap id (0 metadata, 1 checkpoint) nor one in the
/// SYSTEM/RESERVED range (spec §5.3), and END_OF_PARTITION only as `virel.eos` without fields
/// (spec §4.4).
fn id_allowed(name: &str, id: u64, field_count: usize) -> bool {
    match id {
        0 | 1 => false,
        TYPE_END_OF_PARTITION => name == "virel.eos" && field_count == 0,
        _ => id < TYPE_RESERVED_FROM,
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
