//! Where the bytes go.

use crate::writer::{Error, Result};

/// What the writer tells a sink about the bytes that follow. A container uses it to start a
/// record at each chunk, mark it RESYNC and give records their time range (spec §3.3, §3.4.3).
#[derive(Copy, Clone, Debug, PartialEq, Eq)]
pub enum Mark {
    /// The next byte written starts a chunk whose events lie at or after `start_nanos` (UNIX
    /// epoch nanoseconds; 0 = unknown).
    ChunkStart { start_nanos: u64 },
    /// The next write ends the chunk; its events lie at or before `end_nanos` (0 = unknown).
    ChunkEnd { end_nanos: u64 },
}

/// A destination for the writer's bytes.
pub trait Sink {
    /// Appends `bytes`, all of them or none: after [`Error::Io`] the writer may send them again,
    /// so a sink that took some must take them back first, or fail with [`Error::Torn`], after
    /// which it is sent nothing more.
    fn write(&mut self, bytes: &[u8]) -> Result<()>;
    /// Appends the parts in order, as one write: a container makes one record of them.
    fn write_parts(&mut self, parts: &[&[u8]]) -> Result<()> {
        let mut any = false;
        for p in parts.iter().filter(|p| !p.is_empty()) {
            self.write(p).map_err(|e| if any { Error::Torn } else { e })?;
            any = true;
        }
        Ok(())
    }
    /// Notes a chunk boundary; most sinks ignore it.
    fn mark(&mut self, _mark: Mark) {}
    /// Whether [`Sink::patch`] works: a file or memory, not a pipe, a socket or a container
    /// record stream. A finalized chunk needs it to write its size into its header.
    fn can_patch(&self) -> bool;
    /// Overwrites `bytes` at `offset`, counted from the first byte this sink was given.
    fn patch(&mut self, offset: u64, bytes: &[u8]) -> Result<()>;
}

/// A sink over a caller-provided memory region: an in-memory recording. Writing past the end
/// of the region fails with [`Error::Io`].
pub struct MemorySink<'a> {
    buf: &'a mut [u8],
    len: usize,
}

impl<'a> MemorySink<'a> {
    pub fn new(buf: &'a mut [u8]) -> Self {
        MemorySink { buf, len: 0 }
    }
    /// The number of bytes written so far.
    pub fn len(&self) -> usize {
        self.len
    }
    pub fn is_empty(&self) -> bool {
        self.len == 0
    }
    /// The bytes written so far.
    pub fn bytes(&self) -> &[u8] {
        &self.buf[..self.len]
    }
}

impl Sink for MemorySink<'_> {
    fn write(&mut self, bytes: &[u8]) -> Result<()> {
        let end = self.len.checked_add(bytes.len()).ok_or(Error::Io)?;
        self.buf.get_mut(self.len..end).ok_or(Error::Io)?.copy_from_slice(bytes);
        self.len = end;
        Ok(())
    }
    fn write_parts(&mut self, parts: &[&[u8]]) -> Result<()> {
        let start = self.len;
        for p in parts {
            if let Err(e) = self.write(p) {
                self.len = start;
                return Err(e);
            }
        }
        Ok(())
    }
    fn can_patch(&self) -> bool {
        true
    }
    fn patch(&mut self, offset: u64, bytes: &[u8]) -> Result<()> {
        let start = usize::try_from(offset).map_err(|_| Error::Io)?;
        let end = start.checked_add(bytes.len()).ok_or(Error::Io)?;
        if end > self.len {
            return Err(Error::Io);
        }
        self.buf[start..end].copy_from_slice(bytes);
        Ok(())
    }
}

/// A sink over `std::io::Write + Seek`, such as a `File` or a `Cursor<Vec<u8>>`.
#[cfg(any(test, feature = "std"))]
pub struct IoSink<W> {
    inner: W,
    base: u64,
}

#[cfg(any(test, feature = "std"))]
impl<W: std::io::Write + std::io::Seek> IoSink<W> {
    /// Wraps `inner`; patch offsets count from its current position.
    pub fn new(mut inner: W) -> std::io::Result<Self> {
        let base = inner.stream_position()?;
        Ok(IoSink { inner, base })
    }
    pub fn into_inner(self) -> W {
        self.inner
    }
}

#[cfg(any(test, feature = "std"))]
impl<W: std::io::Write + std::io::Seek> Sink for IoSink<W> {
    fn write(&mut self, bytes: &[u8]) -> Result<()> {
        self.write_parts(&[bytes])
    }
    fn write_parts(&mut self, parts: &[&[u8]]) -> Result<()> {
        let start = self.inner.stream_position().map_err(|_| Error::Io)?;
        for p in parts {
            if self.inner.write_all(p).is_err() {
                // back to where the write began, so that a retry overwrites what was taken
                return Err(match self.inner.seek(std::io::SeekFrom::Start(start)) {
                    Ok(_) => Error::Io,
                    Err(_) => Error::Torn,
                });
            }
        }
        Ok(())
    }
    fn can_patch(&self) -> bool {
        true
    }
    fn patch(&mut self, offset: u64, bytes: &[u8]) -> Result<()> {
        use std::io::SeekFrom;
        let here = self.inner.stream_position().map_err(|_| Error::Io)?;
        self.inner.seek(SeekFrom::Start(self.base + offset)).map_err(|_| Error::Io)?;
        let r = self.inner.write_all(bytes).map_err(|_| Error::Io);
        self.inner.seek(SeekFrom::Start(here)).map_err(|_| Error::Io)?;
        r
    }
}

/// A sink over a `std::io::Write` that cannot seek (a pipe, a socket, stdout): streaming
/// chunks only.
#[cfg(any(test, feature = "std"))]
pub struct StreamSink<W>(pub W);

#[cfg(any(test, feature = "std"))]
impl<W: std::io::Write> Sink for StreamSink<W> {
    fn write(&mut self, bytes: &[u8]) -> Result<()> {
        let mut rest = bytes;
        while !rest.is_empty() {
            match self.0.write(rest) {
                Ok(n) if n > 0 => rest = &rest[n..],
                Err(e) if e.kind() == std::io::ErrorKind::Interrupted => {}
                _ => return Err(if rest.len() < bytes.len() { Error::Torn } else { Error::Io }),
            }
        }
        Ok(())
    }
    fn can_patch(&self) -> bool {
        false
    }
    fn patch(&mut self, _: u64, _: &[u8]) -> Result<()> {
        Err(Error::NotSeekable)
    }
}
