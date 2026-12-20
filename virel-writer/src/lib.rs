//! A tiny writer for VIREL recordings: native chunk streams (`VIRL`) and containers (`VIRC`).
//!
//! Spec: <https://github.com/btraceio/virel>, `doc/TraceContainerFormat.md` (draft 0.1): §3 for
//! containers, §3.9 and §4 for native chunks. Layout choices follow the reference writer
//! (`benchmarks/generation_writer.cpp`): metadata right after the chunk header, sizes as
//! fixed-width padded varints, state snapshots chained backwards, every chunk ended by
//! END_OF_PARTITION.
//!
//! The crate is `no_std` and allocates nothing: the caller supplies the output buffer and the
//! metadata buffer, and the bytes go to a [`Sink`]. Built as a static library it exposes a C ABI
//! (`include/virel_writer.h`) for JVMTI agents and other native code. With the `std` feature it
//! is an ordinary Rust library with an [`IoSink`] over `std::io::Write + Seek`.
//!
//! One writer is used by one thread at a time.
#![cfg_attr(not(any(test, feature = "std")), no_std)]

mod container;
mod sink;
mod varint;
mod writer;

pub use container::{crc32c, ContainerOptions, ContainerSink};
#[cfg(any(test, feature = "std"))]
pub use sink::{IoSink, StreamSink};
pub use sink::{Mark, MemorySink, Sink};
pub use writer::{
    ChunkOptions, Error, FieldDef, Result, Writer, FIELD_ARRAY, FIELD_POOLED, TYPE_END_OF_PARTITION,
};

#[cfg(not(any(test, feature = "std")))]
mod ffi;

#[cfg(not(any(test, feature = "std")))]
#[panic_handler]
fn panic(_: &core::panic::PanicInfo) -> ! {
    // The writer checks bounds and reports them as errors; a panic is a bug. Abort rather than
    // unwind across the C boundary.
    extern "C" {
        fn abort() -> !;
    }
    unsafe { abort() }
}

// The precompiled `core` references the unwinding personality routine even with
// `panic = "abort"`, which never unwinds. Defining it lets C linkers resolve the reference
// without `--gc-sections`; it is never called. On ELF x86-64 and AArch64 it is a weak symbol, so
// a program that also links another Rust library (which defines its own) still links; elsewhere
// it is a strong one.
#[cfg(all(not(any(test, feature = "std")), target_os = "linux", target_arch = "x86_64"))]
core::arch::global_asm!(
    ".pushsection .text.rust_eh_personality,\"ax\",@progbits",
    ".weak rust_eh_personality",
    ".type rust_eh_personality,@function",
    "rust_eh_personality:",
    "ud2",
    ".size rust_eh_personality, .-rust_eh_personality",
    ".popsection",
);

#[cfg(all(
    not(any(test, feature = "std")),
    any(target_os = "linux", target_os = "android"),
    target_arch = "aarch64"
))]
core::arch::global_asm!(
    ".pushsection .text.rust_eh_personality,\"ax\",%progbits",
    ".weak rust_eh_personality",
    ".type rust_eh_personality,%function",
    "rust_eh_personality:",
    "brk #0",
    ".size rust_eh_personality, .-rust_eh_personality",
    ".popsection",
);

#[cfg(all(
    not(any(test, feature = "std")),
    not(all(target_os = "linux", target_arch = "x86_64")),
    not(all(any(target_os = "linux", target_os = "android"), target_arch = "aarch64"))
))]
#[no_mangle]
pub extern "C" fn rust_eh_personality() {}
