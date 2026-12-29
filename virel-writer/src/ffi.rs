//! The C ABI; see `include/virel_writer.h`.
//!
//! The writer lives in caller memory (`virel_writer_size()` bytes, 8-aligned): the library
//! allocates nothing. Every int-returning function returns 0 or a negative `virel_error`.
//!
//! Soundness: the handle starts with a state word, `MAGIC ^ address`, written only by a
//! successful init and switched to `BUSY ^ address` while a sink callback runs (only a callback
//! can call back into its writer). Every entry point checks it through a raw pointer before it
//! forms a `&mut` to the writer, so a call on memory that init rejected, on a handle that was
//! moved or copied, or from inside a sink callback on the same writer, fails instead of
//! aliasing the writer. One load and one compare on the event path. Init refuses buffers that
//! overlap one another or the handle.

use crate::container::{ContainerOptions, ContainerSink};
use crate::sink::{Mark, MemorySink, Sink};
use crate::writer::{ChunkOptions, Error, FieldDef, Result, Writer};
use core::ffi::{c_char, c_int, c_void};
use core::{mem, ptr, slice};

#[repr(C)]
#[derive(Copy, Clone)]
struct IoVec {
    base: *const c_void,
    len: usize,
}

extern "C" {
    fn write(fd: c_int, buf: *const c_void, n: usize) -> isize;
    fn writev(fd: c_int, iov: *const IoVec, n: c_int) -> isize;
    // 32-bit Linux and Android: the plain names take a 32-bit off_t
    #[cfg_attr(
        all(any(target_os = "linux", target_os = "android"), target_pointer_width = "32"),
        link_name = "pwrite64"
    )]
    fn pwrite(fd: c_int, buf: *const c_void, n: usize, off: i64) -> isize;
    #[cfg_attr(
        all(any(target_os = "linux", target_os = "android"), target_pointer_width = "32"),
        link_name = "lseek64"
    )]
    fn lseek(fd: c_int, off: i64, whence: c_int) -> i64;
    fn fcntl(fd: c_int, cmd: c_int, ...) -> c_int;
    #[cfg_attr(
        any(
            target_os = "macos",
            target_os = "ios",
            target_os = "freebsd",
            target_os = "dragonfly"
        ),
        link_name = "__error"
    )]
    #[cfg_attr(
        any(target_os = "android", target_os = "openbsd", target_os = "netbsd"),
        link_name = "__errno"
    )]
    #[cfg_attr(
        not(any(
            target_os = "macos",
            target_os = "ios",
            target_os = "freebsd",
            target_os = "dragonfly",
            target_os = "android",
            target_os = "openbsd",
            target_os = "netbsd"
        )),
        link_name = "__errno_location"
    )]
    fn errno_location() -> *mut c_int;
}

const SEEK_CUR: c_int = 1;
const F_GETFL: c_int = 3; // Linux, macOS and the BSDs agree
#[cfg(any(target_os = "linux", target_os = "android"))]
const O_APPEND: c_int = 0o2000;
#[cfg(not(any(target_os = "linux", target_os = "android")))]
const O_APPEND: c_int = 0x0008; // macOS and the BSDs
const EINTR: c_int = 4; // Linux, macOS and the BSDs agree

fn interrupted() -> bool {
    unsafe { *errno_location() == EINTR }
}

pub type WriteFn = unsafe extern "C" fn(ctx: *mut c_void, buf: *const u8, len: usize) -> c_int;
pub type PatchFn =
    unsafe extern "C" fn(ctx: *mut c_void, offset: u64, buf: *const u8, len: usize) -> c_int;

/// The sinks the C ABI offers.
pub enum BaseSink {
    /// A file descriptor; patchable when it can seek and is not in append mode (a file, not a
    /// pipe, a socket or an O_APPEND log, where pwrite would append).
    Fd {
        fd: c_int,
        base: i64,
    },
    Memory(MemorySink<'static>),
    Callback {
        write: WriteFn,
        patch: Option<PatchFn>,
        ctx: *mut c_void,
        /// The handle's state word, switched to busy while the callback runs.
        state: *mut u64,
    },
}

impl BaseSink {
    /// The error for a write that failed after the descriptor took `taken` bytes: a seekable one
    /// goes back to where the write began, so that a retry overwrites them; any other keeps them.
    fn failed_fd(fd: c_int, seekable: bool, taken: usize) -> Error {
        if taken == 0 || (seekable && unsafe { lseek(fd, -(taken as i64), SEEK_CUR) } >= 0) {
            Error::Io
        } else {
            Error::Torn
        }
    }

    fn write_fd(fd: c_int, seekable: bool, bytes: &[u8]) -> Result<()> {
        let mut b = bytes;
        while !b.is_empty() {
            let n = unsafe { write(fd, b.as_ptr().cast(), b.len()) };
            if n < 0 && interrupted() {
                continue;
            }
            if n <= 0 {
                return Err(Self::failed_fd(fd, seekable, bytes.len() - b.len()));
            }
            b = &b[n as usize..];
        }
        Ok(())
    }

    /// One `writev` for up to 8 parts, retried for partial writes.
    fn writev_fd(fd: c_int, seekable: bool, parts: &[&[u8]]) -> Result<()> {
        let mut iov = [IoVec { base: ptr::null(), len: 0 }; 8];
        let mut n = 0;
        for p in parts.iter().filter(|p| !p.is_empty()) {
            iov[n] = IoVec { base: p.as_ptr().cast(), len: p.len() };
            n += 1;
        }
        let mut first = 0;
        let mut taken = 0;
        while first < n {
            let r = unsafe { writev(fd, iov[first..].as_ptr(), (n - first) as c_int) };
            if r < 0 && interrupted() {
                continue;
            }
            if r <= 0 {
                return Err(Self::failed_fd(fd, seekable, taken));
            }
            let mut r = r as usize;
            taken += r;
            while first < n && r >= iov[first].len {
                r -= iov[first].len;
                first += 1;
            }
            if first < n {
                iov[first].base = unsafe { iov[first].base.cast::<u8>().add(r).cast() };
                iov[first].len -= r;
            }
        }
        Ok(())
    }
}

impl Sink for BaseSink {
    fn write(&mut self, b: &[u8]) -> Result<()> {
        match self {
            BaseSink::Fd { fd, base } => Self::write_fd(*fd, *base >= 0, b),
            BaseSink::Memory(m) => m.write(b),
            BaseSink::Callback { write, ctx, state, .. } => {
                // callbacks do not unwind (the header's contract), so the flag is always reset
                let r = unsafe {
                    let saved = state.read();
                    state.write(saved ^ MAGIC ^ BUSY);
                    let r = write(*ctx, b.as_ptr(), b.len());
                    state.write(saved);
                    r
                };
                if r == 0 {
                    Ok(())
                } else {
                    Err(Error::Io)
                }
            }
        }
    }
    fn write_parts(&mut self, parts: &[&[u8]]) -> Result<()> {
        match self {
            BaseSink::Fd { fd, base } if parts.len() <= 8 => {
                return Self::writev_fd(*fd, *base >= 0, parts);
            }
            BaseSink::Memory(m) => return m.write_parts(parts),
            _ => {}
        }
        // one call per part: a failure after the first leaves the parts already taken
        let mut any = false;
        for p in parts.iter().filter(|p| !p.is_empty()) {
            self.write(p).map_err(|e| if any { Error::Torn } else { e })?;
            any = true;
        }
        Ok(())
    }
    fn can_patch(&self) -> bool {
        match self {
            BaseSink::Fd { base, .. } => *base >= 0,
            BaseSink::Memory(_) => true,
            BaseSink::Callback { patch, .. } => patch.is_some(),
        }
    }
    fn patch(&mut self, offset: u64, mut b: &[u8]) -> Result<()> {
        match self {
            BaseSink::Fd { fd, base } => {
                if *base < 0 {
                    return Err(Error::NotSeekable);
                }
                let mut at = *base + offset as i64;
                while !b.is_empty() {
                    let n = unsafe { pwrite(*fd, b.as_ptr().cast(), b.len(), at) };
                    if n < 0 && interrupted() {
                        continue;
                    }
                    if n <= 0 {
                        return Err(Error::Io);
                    }
                    b = &b[n as usize..];
                    at += n as i64;
                }
                Ok(())
            }
            BaseSink::Memory(m) => m.patch(offset, b),
            BaseSink::Callback { patch: Some(p), ctx, state, .. } => {
                let r = unsafe {
                    let saved = state.read();
                    state.write(saved ^ MAGIC ^ BUSY);
                    let r = p(*ctx, offset, b.as_ptr(), b.len());
                    state.write(saved);
                    r
                };
                if r == 0 {
                    Ok(())
                } else {
                    Err(Error::Io)
                }
            }
            BaseSink::Callback { patch: None, .. } => Err(Error::NotSeekable),
        }
    }
}

/// A bare chunk stream, or a container around one.
pub enum FfiSink {
    Bare(BaseSink),
    Container(ContainerSink<BaseSink>),
}

impl FfiSink {
    fn base(&self) -> &BaseSink {
        match self {
            FfiSink::Bare(b) => b,
            FfiSink::Container(c) => c.inner(),
        }
    }
}

impl Sink for FfiSink {
    #[inline]
    fn write(&mut self, b: &[u8]) -> Result<()> {
        match self {
            FfiSink::Bare(s) => s.write(b),
            FfiSink::Container(s) => s.write(b),
        }
    }
    fn write_parts(&mut self, parts: &[&[u8]]) -> Result<()> {
        match self {
            FfiSink::Bare(s) => s.write_parts(parts),
            FfiSink::Container(s) => s.write_parts(parts),
        }
    }
    fn can_patch(&self) -> bool {
        match self {
            FfiSink::Bare(s) => s.can_patch(),
            FfiSink::Container(s) => s.can_patch(),
        }
    }
    fn patch(&mut self, offset: u64, b: &[u8]) -> Result<()> {
        match self {
            FfiSink::Bare(s) => s.patch(offset, b),
            FfiSink::Container(s) => s.patch(offset, b),
        }
    }
    fn mark(&mut self, m: Mark) {
        if let FfiSink::Container(s) = self {
            s.mark(m)
        }
    }
}

type W = Writer<'static, FfiSink>;

/// The handle in caller memory.
#[repr(C)]
struct Handle {
    /// `MAGIC ^ address` after a successful init, `BUSY ^ address` while a sink callback runs,
    /// anything else otherwise. The address makes a handle copied or moved elsewhere invalid:
    /// its callback sink still points at the original's state word.
    state: u64,
    w: W,
}

/// "VIRLWRTR": part of the state word a successful init writes; a failed one writes 0.
const MAGIC: u64 = 0x5649_524C_5752_5452;
/// "BUSYWRTR". A callback during init (the container header) turns state 0 into
/// `MAGIC ^ BUSY`, which reads as valid only at address `BUSY`: not a user-space address.
const BUSY: u64 = 0x4255_5359_5752_5452;

fn code(r: Result<()>) -> c_int {
    match r {
        Ok(()) => 0,
        Err(e) => -(e as c_int),
    }
}

const EINVAL: c_int = -(Error::Invalid as c_int);
const ESTATE: c_int = -(Error::State as c_int);

/// The writer behind `p`: EINVAL unless a successful init made it at this address, ESTATE while
/// a sink callback of it runs (a callback calling back into its writer). The fields are read
/// through raw pointers, outside the `&mut W` that the interrupted call holds. Reads only: the
/// event path pays a few compares per call.
#[inline]
unsafe fn enter<'w>(p: *mut c_void) -> core::result::Result<&'w mut W, c_int> {
    let h = p as *mut Handle;
    if h.is_null() || (h as usize) & (mem::align_of::<Handle>() - 1) != 0 {
        return Err(EINVAL);
    }
    let state = ptr::addr_of!((*h).state).read() ^ h as u64;
    if state != MAGIC {
        return Err(if state == BUSY { ESTATE } else { EINVAL });
    }
    Ok(&mut *ptr::addr_of_mut!((*h).w))
}

/// A C string: `Ok(None)` for NULL, `Err` for one that is not UTF-8.
unsafe fn opt_str<'s>(p: *const c_char) -> core::result::Result<Option<&'s str>, c_int> {
    if p.is_null() {
        return Ok(None);
    }
    let mut n = 0;
    while *p.add(n) != 0 {
        n += 1;
    }
    match core::str::from_utf8(slice::from_raw_parts(p.cast(), n)) {
        Ok(s) => Ok(Some(s)),
        Err(_) => Err(EINVAL),
    }
}

/// Bytes of caller memory a writer needs (align 8).
#[no_mangle]
pub extern "C" fn virel_writer_size() -> usize {
    mem::size_of::<Handle>()
}

pub const SINK_FD: c_int = 1;
pub const SINK_MEMORY: c_int = 2;
pub const SINK_CALLBACK: c_int = 3;

/// C mirror of `virel_sink`.
#[repr(C)]
pub struct VirelSink {
    pub kind: c_int,
    pub fd: c_int,
    pub buf: *mut u8,
    pub cap: usize,
    pub write: Option<WriteFn>,
    pub patch: Option<PatchFn>,
    pub ctx: *mut c_void,
}

/// C mirror of `virel_container_options`.
#[repr(C)]
pub struct VirelContainerOptions {
    pub container_id: u64,
    pub stream_id: u32,
    pub label: *const c_char,
}

/// A region as (start, end), or None when it wraps the address space.
fn region(p: *const u8, len: usize) -> Option<(usize, usize)> {
    let start = p as usize;
    start.checked_add(len).map(|end| (start, end))
}

fn overlap(a: (usize, usize), b: (usize, usize)) -> bool {
    a.0 < a.1 && b.0 < b.1 && a.0 < b.1 && b.0 < a.1
}

/// Initializes a writer in `w` (`w_size` >= `virel_writer_size()`, 8-aligned). With
/// `container` non-NULL the output is a VIREL container with one "virel" stream (streaming
/// chunks only); `virel_writer_close` then ends it. `out` buffers output and bounds an event's
/// size; `meta` holds class definitions. The handle, `out`, `meta` and a memory sink's region
/// must not overlap, and must outlive the writer. Nothing is written to the sink when init
/// fails.
#[no_mangle]
pub unsafe extern "C" fn virel_writer_init(
    w: *mut c_void,
    w_size: usize,
    sink: *const VirelSink,
    container: *const VirelContainerOptions,
    out: *mut u8,
    out_cap: usize,
    meta: *mut u8,
    meta_cap: usize,
) -> c_int {
    let h = w as *mut Handle;
    if h.is_null()
        || w_size < mem::size_of::<Handle>()
        || (h as usize) & (mem::align_of::<Handle>() - 1) != 0
    {
        return EINVAL;
    }
    // a failed init leaves a handle every other call refuses
    ptr::addr_of_mut!((*h).state).write(0);
    let r = init(h, sink, container, out, out_cap, meta, meta_cap);
    if r == 0 {
        ptr::addr_of_mut!((*h).state).write(MAGIC ^ h as u64);
    }
    r
}

unsafe fn init(
    h: *mut Handle,
    sink: *const VirelSink,
    container: *const VirelContainerOptions,
    out: *mut u8,
    out_cap: usize,
    meta: *mut u8,
    meta_cap: usize,
) -> c_int {
    if out.is_null() || meta.is_null() || out_cap < 256 || meta_cap < 256 {
        return EINVAL;
    }
    let Some(s) = sink.as_ref() else {
        return EINVAL;
    };
    let mut regions = [(0usize, 0usize); 4];
    let (Some(r0), Some(r1), Some(r2)) =
        (region(h.cast(), mem::size_of::<Handle>()), region(out, out_cap), region(meta, meta_cap))
    else {
        return EINVAL;
    };
    regions[..3].copy_from_slice(&[r0, r1, r2]);
    let mut n = 3;
    if s.kind == SINK_MEMORY {
        match region(s.buf, s.cap) {
            Some(r) if !s.buf.is_null() => {
                regions[3] = r;
                n = 4;
            }
            _ => return EINVAL,
        }
    }
    for i in 0..n {
        for j in i + 1..n {
            if overlap(regions[i], regions[j]) {
                return EINVAL;
            }
        }
    }
    let label = match container.as_ref() {
        Some(c) => match opt_str(c.label) {
            Ok(l) => l,
            Err(e) => return e,
        },
        None => None,
    };
    if let Some(c) = container.as_ref() {
        if c.stream_id == 0 {
            return EINVAL;
        }
    }
    let base = match s.kind {
        SINK_FD => {
            let fl = fcntl(s.fd, F_GETFL);
            let base = if fl >= 0 && fl & O_APPEND == 0 { lseek(s.fd, 0, SEEK_CUR) } else { -1 };
            BaseSink::Fd { fd: s.fd, base }
        }
        SINK_MEMORY => BaseSink::Memory(MemorySink::new(slice::from_raw_parts_mut(s.buf, s.cap))),
        SINK_CALLBACK if s.write.is_some() => BaseSink::Callback {
            write: s.write.unwrap_unchecked(),
            patch: s.patch,
            ctx: s.ctx,
            state: ptr::addr_of_mut!((*h).state),
        },
        _ => return EINVAL,
    };
    // every argument is checked: from here on bytes go to the sink
    let sink = match container.as_ref() {
        None => FfiSink::Bare(base),
        Some(c) => {
            let o = ContainerOptions {
                container_id: c.container_id,
                stream_id: c.stream_id,
                format: "virel",
                label,
            };
            match ContainerSink::new(base, &o) {
                Ok(cs) => FfiSink::Container(cs),
                Err(e) => return -(e as c_int),
            }
        }
    };
    let out = slice::from_raw_parts_mut(out, out_cap);
    let meta = slice::from_raw_parts_mut(meta, meta_cap);
    match Writer::new(sink, out, meta) {
        Ok(wr) => {
            ptr::addr_of_mut!((*h).w).write(wr);
            0
        }
        Err(e) => -(e as c_int),
    }
}

/// Drops an unfinished event or snapshot, ends an open chunk (duration 0, finalized when the
/// sink can patch, as the final chunk), flushes and, for a container, ends its stream and writes
/// the MANIFEST and END records. Later calls fail with VIREL_ESTATE; closing again returns 0.
/// Does not close a file descriptor.
#[no_mangle]
pub unsafe extern "C" fn virel_writer_close(w: *mut c_void) -> c_int {
    let w = match enter(w) {
        Ok(x) => x,
        Err(e) => return e,
    };
    if let Err(e) = w.close() {
        return -(e as c_int);
    }
    match w.sink_mut() {
        FfiSink::Container(c) => code(c.finish()),
        FfiSink::Bare(_) => 0,
    }
}

/// The bytes written to a memory sink so far (0 for other sinks).
#[no_mangle]
pub unsafe extern "C" fn virel_writer_memory_len(w: *mut c_void) -> usize {
    let Ok(w) = enter(w) else {
        return 0;
    };
    match w.sink().base() {
        BaseSink::Memory(m) => m.len(),
        _ => 0,
    }
}

/// C mirror of FieldDef.
#[repr(C)]
pub struct VirelField {
    pub name: *const c_char,
    pub class_id: u64,
    pub flags: u32,
}

const MAX_FIELDS: usize = 256;

#[no_mangle]
pub unsafe extern "C" fn virel_define_class(
    w: *mut c_void,
    name: *const c_char,
    id: u64,
    super_type: *const c_char,
    fields: *const VirelField,
    field_count: usize,
) -> c_int {
    let w = match enter(w) {
        Ok(x) => x,
        Err(e) => return e,
    };
    let (Ok(Some(name)), Ok(super_type)) = (opt_str(name), opt_str(super_type)) else {
        return EINVAL;
    };
    if field_count > MAX_FIELDS || (field_count > 0 && fields.is_null()) {
        return EINVAL;
    }
    let mut defs = [FieldDef { name: "", class_id: 0, flags: 0 }; MAX_FIELDS];
    for (i, def) in defs.iter_mut().enumerate().take(field_count) {
        let f = &*fields.add(i);
        let Ok(Some(n)) = opt_str(f.name) else {
            return EINVAL;
        };
        *def = FieldDef { name: n, class_id: f.class_id, flags: f.flags };
    }
    code(w.define_class(name, id, super_type, &defs[..field_count]))
}

/// C mirror of `virel_chunk_options`.
#[repr(C)]
pub struct VirelChunkOptions {
    pub start_nanos: i64,
    pub start_ticks: i64,
    pub ticks_per_second: i64,
    pub writer_id: u64,
    pub streaming: c_int,
}

#[no_mangle]
pub unsafe extern "C" fn virel_begin_chunk(w: *mut c_void, o: *const VirelChunkOptions) -> c_int {
    let w = match enter(w) {
        Ok(x) => x,
        Err(e) => return e,
    };
    let Some(o) = o.as_ref() else {
        return EINVAL;
    };
    code(w.begin_chunk(&ChunkOptions {
        start_nanos: o.start_nanos,
        start_ticks: o.start_ticks,
        ticks_per_second: o.ticks_per_second,
        writer_id: o.writer_id,
        streaming: o.streaming != 0,
    }))
}

#[no_mangle]
pub unsafe extern "C" fn virel_end_chunk(
    w: *mut c_void,
    duration_nanos: i64,
    finalize: c_int,
    final_chunk: c_int,
) -> c_int {
    match enter(w) {
        Ok(w) => code(w.end_chunk(duration_nanos, finalize != 0, final_chunk != 0)),
        Err(e) => e,
    }
}

macro_rules! forward {
    ($name:ident, $method:ident $(, $arg:ident : $ty:ty)*) => {
        #[no_mangle]
        pub unsafe extern "C" fn $name(w: *mut c_void $(, $arg: $ty)*) -> c_int {
            match enter(w) {
                Ok(w) => code(w.$method($($arg),*)),
                Err(e) => e,
            }
        }
    };
}
macro_rules! put {
    ($name:ident, $method:ident, $arg:ident : $ty:ty) => {
        #[no_mangle]
        pub unsafe extern "C" fn $name(w: *mut c_void, $arg: $ty) {
            if let Ok(w) = enter(w) {
                w.$method($arg)
            }
        }
    };
}

forward!(virel_flush, flush);
forward!(virel_begin_event, begin_event, type_id: u64);
forward!(virel_end_event, end_event);
forward!(virel_begin_pool, begin_pool, type_id: u64);
forward!(virel_pool_entry, pool_entry, key: u64);
forward!(virel_end_snapshot, end_snapshot);
put!(virel_put_long, put_long, v: i64);
put!(virel_put_byte, put_byte, v: i8);
put!(virel_put_float, put_float, v: f32);
put!(virel_put_double, put_double, v: f64);
put!(virel_put_string_ref, put_string_ref, key: u64);
put!(virel_put_ref, put_ref, key: u64);

#[no_mangle]
pub unsafe extern "C" fn virel_begin_snapshot(
    w: *mut c_void,
    start_ticks: i64,
    flush: c_int,
) -> c_int {
    match enter(w) {
        Ok(w) => code(w.begin_snapshot(start_ticks, flush != 0)),
        Err(e) => e,
    }
}

#[no_mangle]
pub unsafe extern "C" fn virel_abort_event(w: *mut c_void) {
    if let Ok(w) = enter(w) {
        w.abort_event()
    }
}

#[no_mangle]
pub unsafe extern "C" fn virel_abort_snapshot(w: *mut c_void) {
    if let Ok(w) = enter(w) {
        w.abort_snapshot()
    }
}

#[no_mangle]
pub unsafe extern "C" fn virel_put_boolean(w: *mut c_void, v: c_int) {
    if let Ok(w) = enter(w) {
        w.put_boolean(v != 0)
    }
}

/// A UTF-8 string of `len` bytes, inline; NULL writes a null string. Not validated.
#[no_mangle]
pub unsafe extern "C" fn virel_put_string(w: *mut c_void, s: *const u8, len: usize) {
    if let Ok(w) = enter(w) {
        if s.is_null() {
            w.put_null_string()
        } else {
            w.put_string_bytes(slice::from_raw_parts(s, len))
        }
    }
}

/// Raw bytes in a string field (VIREL BYTES); NULL writes a null string.
#[no_mangle]
pub unsafe extern "C" fn virel_put_bytes(w: *mut c_void, b: *const u8, len: usize) {
    if let Ok(w) = enter(w) {
        if b.is_null() {
            w.put_null_string()
        } else {
            w.put_bytes(slice::from_raw_parts(b, len))
        }
    }
}
