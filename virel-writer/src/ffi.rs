//! The C ABI; see `include/virel_writer.h`.
//!
//! The writer lives in caller memory (`virel_writer_size()` bytes, 8-aligned): the library
//! allocates nothing. Every int-returning function returns 0 or a negative `virel_error`.

use crate::container::{ContainerOptions, ContainerSink};
use crate::sink::{MemorySink, Sink};
use crate::writer::{ChunkOptions, Error, FieldDef, Result, Writer};
use core::ffi::{c_char, c_int, c_void};
use core::{mem, ptr, slice};

extern "C" {
    fn write(fd: c_int, buf: *const c_void, n: usize) -> isize;
    fn pwrite(fd: c_int, buf: *const c_void, n: usize, off: i64) -> isize;
    fn lseek(fd: c_int, off: i64, whence: c_int) -> i64;
    #[cfg_attr(
        any(target_os = "macos", target_os = "ios", target_os = "freebsd"),
        link_name = "__error"
    )]
    #[cfg_attr(
        not(any(target_os = "macos", target_os = "ios", target_os = "freebsd")),
        link_name = "__errno_location"
    )]
    fn errno_location() -> *mut c_int;
}

const SEEK_CUR: c_int = 1;
const EINTR: c_int = 4; // Linux, macOS and the BSDs agree

fn interrupted() -> bool {
    unsafe { *errno_location() == EINTR }
}

pub type WriteFn = unsafe extern "C" fn(ctx: *mut c_void, buf: *const u8, len: usize) -> c_int;
pub type PatchFn =
    unsafe extern "C" fn(ctx: *mut c_void, offset: u64, buf: *const u8, len: usize) -> c_int;

/// The sinks the C ABI offers.
pub enum BaseSink {
    /// A file descriptor; patchable when it can seek (a file, not a pipe or socket).
    Fd {
        fd: c_int,
        base: i64,
    },
    Memory(MemorySink<'static>),
    Callback {
        write: WriteFn,
        patch: Option<PatchFn>,
        ctx: *mut c_void,
    },
}

impl Sink for BaseSink {
    fn write(&mut self, mut b: &[u8]) -> Result<()> {
        match self {
            BaseSink::Fd { fd, .. } => {
                while !b.is_empty() {
                    let n = unsafe { write(*fd, b.as_ptr().cast(), b.len()) };
                    if n < 0 && interrupted() {
                        continue;
                    }
                    if n <= 0 {
                        return Err(Error::Io);
                    }
                    b = &b[n as usize..];
                }
                Ok(())
            }
            BaseSink::Memory(m) => m.write(b),
            BaseSink::Callback { write, ctx, .. } => {
                match unsafe { write(*ctx, b.as_ptr(), b.len()) } {
                    0 => Ok(()),
                    _ => Err(Error::Io),
                }
            }
        }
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
            BaseSink::Callback { patch: Some(p), ctx, .. } => {
                match unsafe { p(*ctx, offset, b.as_ptr(), b.len()) } {
                    0 => Ok(()),
                    _ => Err(Error::Io),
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
}

type W = Writer<'static, FfiSink>;

fn code(r: Result<()>) -> c_int {
    match r {
        Ok(()) => 0,
        Err(e) => -(e as c_int),
    }
}

const EINVAL: c_int = -(Error::Invalid as c_int);

unsafe fn str_arg<'s>(p: *const c_char) -> Option<&'s str> {
    if p.is_null() {
        return None;
    }
    let mut n = 0;
    while *p.add(n) != 0 {
        n += 1;
    }
    core::str::from_utf8(slice::from_raw_parts(p.cast(), n)).ok()
}

unsafe fn writer<'w>(w: *mut c_void) -> Option<&'w mut W> {
    (w as *mut W).as_mut()
}

/// Bytes of caller memory a writer needs (align 8).
#[no_mangle]
pub extern "C" fn virel_writer_size() -> usize {
    mem::size_of::<W>()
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

/// Initializes a writer in `w` (`w_size` >= `virel_writer_size()`, 8-aligned). With
/// `container` non-NULL the output is a VIREL container with one "virel" stream (streaming
/// chunks only); `virel_writer_close` then ends it. `out` buffers output and bounds an event's
/// size; `meta` holds class definitions. All three buffers must outlive the writer.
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
    if w.is_null()
        || w_size < mem::size_of::<W>()
        || (w as usize) & (mem::align_of::<W>() - 1) != 0
        || out.is_null()
        || meta.is_null()
    {
        return EINVAL;
    }
    let Some(s) = sink.as_ref() else {
        return EINVAL;
    };
    let base = match s.kind {
        SINK_FD => BaseSink::Fd { fd: s.fd, base: lseek(s.fd, 0, SEEK_CUR) },
        SINK_MEMORY if !s.buf.is_null() => {
            BaseSink::Memory(MemorySink::new(slice::from_raw_parts_mut(s.buf, s.cap)))
        }
        SINK_CALLBACK if s.write.is_some() => {
            BaseSink::Callback { write: s.write.unwrap_unchecked(), patch: s.patch, ctx: s.ctx }
        }
        _ => return EINVAL,
    };
    let sink = match container.as_ref() {
        None => FfiSink::Bare(base),
        Some(c) => {
            let o = ContainerOptions {
                container_id: c.container_id,
                stream_id: c.stream_id,
                format: "virel",
                label: str_arg(c.label),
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
            ptr::write(w as *mut W, wr);
            0
        }
        Err(e) => -(e as c_int),
    }
}

/// Flushes and, for a container, ends its stream and writes the END record. Call it after the
/// last `virel_end_chunk`. Does not close a file descriptor.
#[no_mangle]
pub unsafe extern "C" fn virel_writer_close(w: *mut c_void) -> c_int {
    let Some(w) = writer(w) else {
        return EINVAL;
    };
    if let Err(e) = w.flush() {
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
    match writer(w).map(|w| w.sink().base()) {
        Some(BaseSink::Memory(m)) => m.len(),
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
    let (Some(w), Some(name)) = (writer(w), str_arg(name)) else {
        return EINVAL;
    };
    if field_count > MAX_FIELDS || (field_count > 0 && fields.is_null()) {
        return EINVAL;
    }
    let mut defs = [FieldDef { name: "", class_id: 0, flags: 0 }; MAX_FIELDS];
    for (i, def) in defs.iter_mut().enumerate().take(field_count) {
        let f = &*fields.add(i);
        let Some(n) = str_arg(f.name) else {
            return EINVAL;
        };
        *def = FieldDef { name: n, class_id: f.class_id, flags: f.flags };
    }
    code(w.define_class(name, id, str_arg(super_type), &defs[..field_count]))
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
    let (Some(w), Some(o)) = (writer(w), o.as_ref()) else {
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
    match writer(w) {
        Some(w) => code(w.end_chunk(duration_nanos, finalize != 0, final_chunk != 0)),
        None => EINVAL,
    }
}

macro_rules! forward {
    ($name:ident, $method:ident $(, $arg:ident : $ty:ty)*) => {
        #[no_mangle]
        pub unsafe extern "C" fn $name(w: *mut c_void $(, $arg: $ty)*) -> c_int {
            match writer(w) {
                Some(w) => code(w.$method($($arg),*)),
                None => EINVAL,
            }
        }
    };
}
macro_rules! put {
    ($name:ident, $method:ident, $arg:ident : $ty:ty) => {
        #[no_mangle]
        pub unsafe extern "C" fn $name(w: *mut c_void, $arg: $ty) {
            if let Some(w) = writer(w) {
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
pub unsafe extern "C" fn virel_begin_snapshot(w: *mut c_void, flush: c_int) -> c_int {
    match writer(w) {
        Some(w) => code(w.begin_snapshot(flush != 0)),
        None => EINVAL,
    }
}

#[no_mangle]
pub unsafe extern "C" fn virel_abort_event(w: *mut c_void) {
    if let Some(w) = writer(w) {
        w.abort_event()
    }
}

#[no_mangle]
pub unsafe extern "C" fn virel_put_boolean(w: *mut c_void, v: c_int) {
    if let Some(w) = writer(w) {
        w.put_boolean(v != 0)
    }
}

/// A UTF-8 string of `len` bytes, inline; NULL writes a null string. Not validated.
#[no_mangle]
pub unsafe extern "C" fn virel_put_string(w: *mut c_void, s: *const u8, len: usize) {
    if let Some(w) = writer(w) {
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
    if let Some(w) = writer(w) {
        if b.is_null() {
            w.put_null_string()
        } else {
            w.put_bytes(slice::from_raw_parts(b, len))
        }
    }
}
