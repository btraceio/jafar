# virel-writer

A tiny writer for [VIREL](https://github.com/btraceio/virel) recordings, in Rust with a C ABI:
VIREL native chunk streams (`.virl`, magic `VIRL`) and VIREL containers (`.virc`). It is meant to
be linked into native producers such as JVMTI agents. Jafar reads what it writes
(`../doc/parser/Virel.md`).

- **Small.** The whole C ABI is 21 KB of `.text` and 5 KB of read-only data in a shared library
  (x86-64 Linux, measured; CI fails past a 64 KiB `.text` budget). From libc it needs only
  `write`, `pwrite`, `lseek`, `memcpy`, `bcmp`, `strlen`, `abort` and `errno` (to retry a write
  interrupted by a signal, `EINTR`): no Rust standard library, no allocator, no thread-local
  storage.
- **No allocation.** The writer's state (288 bytes) lives in caller memory. Output is buffered in
  a caller buffer, which also bounds an event's size; class definitions are kept in another.
- **Disk or memory.** Sinks: a file descriptor, a caller-provided memory region (an in-memory
  recording), or write/patch callbacks. Optionally wrapped in a VIRC container.
- **Fast.** 17–25 ns per event (three longs and a pooled string; 20 M events, three runs), single-
  threaded, through the C ABI into a discarding callback, on a 2.1 GHz Xeon. Not a CI-checked
  number.

Spec: `doc/TraceContainerFormat.md` in the VIREL repository (draft 0.1). Layout choices follow
its reference writer (`benchmarks/generation_writer.cpp`).

## What it writes

| Shape | How | Sink |
|-------|-----|------|
| Finalized chunk | Header written with size 0 and file state 1, patched on `virel_end_chunk` with size, last snapshot offset, duration, FINAL-CHUNK | patchable: fd on a file, memory, callback with `patch` |
| Streaming chunk (`streaming = 1`) | Header written once with size 0 and STREAMING; readers find the extent by walking to END_OF_PARTITION (spec §3.9.6). With `finalize` on a patchable sink it is finalized on close | any |
| VIRC container | Container header, a STREAM record (`format=virel`, optional `label`), one DATA record per sink write, an empty DATA record with STREAM_END and an END record on `virel_writer_close`. Every record carries a payload CRC-32C | any; streaming chunks only |

Each chunk starts with the metadata event (encoding 0, xml-v2) right after its 76-byte header and
ends with END_OF_PARTITION (type 8). Event and snapshot sizes are 4-byte padded varints, so one
event or snapshot is at most 2^28 − 1 bytes and must fit the output buffer. State snapshots chain
backwards; event ticks are chunk-relative (spec §4.2); pool key 0 is null.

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
virel_define_class(w, "virel.eos", VIREL_TYPE_END_OF_PARTITION, "jdk.jfr.Event", NULL, 0);

virel_chunk_options o = { .start_nanos = now_ns, .ticks_per_second = 1000000000, .streaming = 1 };
virel_begin_chunk(w, &o);
virel_begin_event(w, 200);
virel_put_long(w, ticks_since_chunk_start);
virel_put_string_ref(w, 1);
virel_end_event(w);
virel_begin_snapshot(w, 0);                       /* may follow the events that cite its keys */
virel_begin_pool(w, 101);
virel_pool_entry(w, 1);
virel_put_string(w, (const uint8_t*)"hello", 5);
virel_end_snapshot(w);
virel_end_chunk(w, duration_ns, /*finalize*/ 0, /*final_chunk*/ 1);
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
nothing; an event that overflows the output buffer fails at `virel_end_event` and is dropped. One
writer is used by one thread at a time.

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
into a shared library exporting the whole C ABI, checks its size and external symbols, runs
`examples/demo.c` and reads every file with `check/`, which decodes them with Jafar's Go parser
(`../go-parser`) and checks every value. CI runs all of it (`.github/workflows/virel-writer.yml`).

## Limits

- Containers hold one stream, of streaming chunks; no manifest is written; DATA records are not
  coalesced (one per sink write, so the metadata event takes several small records).
- No compression (`content-encoding` is identity).
- `virel_put_string` does not validate UTF-8.
- The VIREL reference reader (`validators/tcf_reader.py`) does not yet decode the BYTES string
  encoding (tag 6) that the spec defines (§4.1) and this writer emits for `virel_put_bytes`;
  Jafar's readers do.
