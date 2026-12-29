# virel-writer

A tiny writer for [VIREL](https://github.com/btraceio/virel) recordings, in Rust with a C ABI:
VIREL native chunk streams (`.virl`, magic `VIRL`) and VIREL containers (`.virc`). It is meant to
be linked into native producers such as JVMTI agents. Jafar reads what it writes
(`../doc/parser/Virel.md`).

- **Small.** The whole C ABI is 32 KB of `.text` and 13 KB of read-only data (8 KB of it the
  CRC-32C tables) in a shared library (x86-64 Linux, measured; CI fails past a 36 KiB `.text`
  budget). From libc it needs only `write`, `writev`, `pwrite`, `lseek`, `fcntl` (to detect
  `O_APPEND`), `memcpy`, `bcmp`, `strlen`, `abort` and `errno` (to retry a write interrupted by a
  signal, `EINTR`): no Rust standard library, no allocator, no thread-local storage.
- **No allocation.** The writer's state (496 bytes on 64-bit targets; `virel_writer_size()`)
  lives in caller memory. Output is buffered in a caller buffer, which also bounds an event's
  size; class definitions are kept in another.
- **Disk or memory.** Sinks: a file descriptor, a caller-provided memory region (an in-memory
  recording), or write/patch callbacks. Optionally wrapped in a VIRC container.
- **Fast.** 21–23 ns per event (three longs and a pooled string; 20 M events, eight runs),
  single-threaded, through the C ABI into a discarding callback, on a 2.1 GHz Xeon
  (`examples/bench.c`). The checks of the C ABI contract below add about 3 ns per event
(19–20 ns without them, same machine and session).
  Not a CI-checked number.

Spec: `doc/TraceContainerFormat.md` in the VIREL repository (draft 0.1). Layout choices follow
its reference writer (`benchmarks/generation_writer.cpp`).

## What it writes

| Shape | How | Sink |
|-------|-----|------|
| Finalized chunk | Header first written in the streaming state (size 0, STREAMING), so a chunk cut short is still readable; on `virel_end_chunk` the size, last snapshot offset, duration and FINAL-CHUNK (`final_chunk`) are patched in, then STREAMING is cleared (spec §3.9.6, in that order) | patchable: fd on a file (not `O_APPEND`), memory, callback with `patch` |
| Streaming chunk (`streaming = 1`) | Header written once with size 0 and STREAMING; readers find the extent by walking to END_OF_PARTITION (spec §3.9.6). With `finalize` on a patchable sink it is finalized the same way when it ends (finalize-on-close) | any |
| VIRC container | Container header, a STREAM record (`format=virel`, optional `label`), DATA records, then on `virel_writer_close` an empty DATA record with STREAM_END, a MANIFEST (one stream, no record index) and the END record naming it. A chunk that fits half of the output buffer is one DATA record; a larger one is split at event boundaries. The record that starts a chunk is marked RESYNC; records carry the chunk's start time and, on its last record, its end time. Every record carries a payload CRC-32C | any; streaming chunks only |

Each chunk starts with the metadata event (encoding 0, xml-v2) right after its 76-byte header and
ends with END_OF_PARTITION (type 8). Event and snapshot sizes are 4-byte padded varints, so one
event or snapshot is at most 2^28 − 1 bytes and must fit the output buffer. State snapshots chain
backwards; event and snapshot ticks are chunk-relative (spec §4.2); pool key 0 is null.
END_OF_PARTITION is declared as `virel.eos` when the first chunk starts, unless declared before.

## Use from C

```c
#include "virel_writer.h"

static _Alignas(16) uint8_t w[512];             /* >= virel_writer_size() */
static uint8_t out[1 << 16], meta[1 << 14];

virel_sink sink = { .kind = VIREL_SINK_FD, .fd = fd };
virel_writer_init(w, sizeof w, &sink, NULL /* or &container_options */, out, sizeof out, meta, sizeof meta);

virel_define_class(w, "long", 100, NULL, NULL, 0);
virel_define_class(w, "virel.String", 101, NULL, NULL, 0);
virel_field f[] = { {"startTime", 100, 0}, {"label", 101, VIREL_FIELD_POOLED} };
virel_define_class(w, "my.event", 200, "jdk.jfr.Event", f, 2);

virel_chunk_options o = { .start_nanos = now_ns, .ticks_per_second = 1000000000, .streaming = 1 };
virel_begin_chunk(w, &o);
virel_begin_event(w, 200);
virel_put_long(w, ticks_since_chunk_start);
virel_put_string_ref(w, 1);
virel_end_event(w);
virel_begin_snapshot(w, ticks_since_chunk_start, 0); /* may follow the events citing its keys */
virel_begin_pool(w, 101);
virel_pool_entry(w, 1);
virel_put_string(w, (const uint8_t*)"hello", 5);
virel_end_snapshot(w);
virel_end_chunk(w, duration_ns, /*finalize*/ 0, /*final_chunk: the last chunk only*/ 1);
virel_writer_close(w);
```

Build and link:

```bash
cargo build --release                       # target/release/libvirel_writer.a
cc -Iinclude agent.c target/release/libvirel_writer.a -Wl,--gc-sections
```

In a shared library (a JVMTI agent), add `-Wl,--exclude-libs,ALL`: otherwise every global symbol
of the bundled Rust `core` is exported and nothing of it can be collected (268 KB instead of the
writer's 21 KB, measured). `examples/demo.c` writes each shape.

All functions that return `int` return 0 or a negative `virel_error`. The `put` functions return
nothing; an event that overflows the output buffer, or is 2^28 bytes or larger, fails at
`virel_end_event` and is dropped. A `put` outside an event or pool entry is ignored and the next
`int` call fails with `VIREL_ESTATE`. One writer is used by one thread at a time.

The contract the library checks (`examples/abi_test.c`, run by `scripts/check.sh`):

- `virel_writer_init` refuses (`VIREL_EINVAL`) a writer memory, `out`, `meta` or memory-sink
  region that overlap, a container label that is not UTF-8, and anything else invalid, before it
  writes a byte. Every call on a writer whose init failed, or on a copy of a writer's memory,
  returns `VIREL_EINVAL`.
- A sink callback must not call into the writer that called it (such a call returns
  `VIREL_ESTATE`), must not keep the buffer after it returns, and must not unwind through the
  library: no C++ exception, no `longjmp`.
- Type ids are declared once, and every field's type is declared when a chunk starts
  (`VIREL_EINVAL`); events and pools of undeclared types are refused. Ids 0 and 1 (bootstrap)
  and ids from 2^62 (reserved) are refused (spec §5.3); type 8 is END_OF_PARTITION, declared as
  `virel.eos` without fields and written only by `virel_end_chunk`. Names are UTF-8.
- If the sink fails in `virel_end_chunk`, the chunk takes no more records; calling it again
  retries without writing END_OF_PARTITION twice. A seekable file descriptor is moved back over
  the part a failed write left (a full disk), so the retry overwrites it. A sink that cannot take
  that part back (a pipe, a socket, an `O_APPEND` file, a container over a write callback, whose
  records take several calls) fails with `VIREL_ETORN`: the writer writes no more, and what was
  written before the failed write stays readable. A write callback that fails must have taken
  none of the bytes.
- An event always fits when it is at most half of `out`: up to half may still hold earlier
  records. A class has at most 256 fields.
- `final_chunk` goes on the last chunk only; no chunk may follow it (`VIREL_ESTATE`).
- `virel_writer_close` drops an unfinished event or snapshot, ends an open chunk (finalized when
  the sink can patch, as the final chunk), flushes, and ends a container. With no chunk open it
  marks the last chunk FINAL-CHUNK when that chunk was finalized on a patchable sink, so the
  stream reads as ended cleanly. Later calls return `VIREL_ESTATE`; closing again returns 0 once
  it succeeded, and after a failure retries what is left. It does not close a file descriptor.

### Linking next to other Rust code

The `no_std` static library defines a panic handler, and Rust emits it under a fixed symbol
name. A program that links two Rust static libraries (this one and another Rust `staticlib`, or
a Rust `std` executable) can therefore fail with a duplicate-symbol error that stable Rust
offers no way to rename. Link the writer through a shared library instead, with a version script
that exports only the `virel_*` functions (as `scripts/check.sh` builds one), or use the Rust
API with the `std` feature. The other Rust runtime symbol it needs, `rust_eh_personality`, is
defined weak on Linux and Android aarch64 and on Linux x86-64, so it does not conflict there
(checked on Linux x86-64 only).

## Use from Rust

With the `std` feature it is an ordinary library: `Writer<S: Sink>` with `MemorySink`,
`IoSink` (`Write + Seek`), `StreamSink` (`Write`) and `ContainerSink<S>`. Without it the crate is
`no_std` and defines a panic handler, so it cannot be linked into a `std` program that way.

## Development

```bash
cargo fmt --check
cargo clippy --release --all-targets -- -D warnings      # the no_std static library
cargo clippy --features std --all-targets -- -D warnings
cargo test --features std                                 # byte-level format tests
./scripts/check.sh                                        # link, size budget, read back with Jafar's Go parser
```

`scripts/check.sh` links the library into an executable (with and without `--gc-sections`) and
into a shared library exporting the whole C ABI, checks its size and external symbols, runs the
C ABI contract checks (`examples/abi_test.c`), runs `examples/demo.c` and reads every file with
`check/`, which decodes them with Jafar's Go parser (`../go-parser`) and checks every value,
the FINAL-CHUNK flag and the container's END and MANIFEST records. CI runs all of it (`.github/workflows/virel-writer.yml`).

## Limits

- Containers hold one stream, of streaming chunks. The manifest has no record index
  (`indexCount` 0, which §3.5 allows).
- No compression (`content-encoding` is identity).
- `virel_put_string` does not validate UTF-8.
- The VIREL reference reader (`validators/tcf_reader.py`) does not yet decode the BYTES string
  encoding (tag 6) that the spec defines (§4.1) and this writer emits for `virel_put_bytes`;
  Jafar's readers do.
