/* virel_writer.h - a tiny writer for VIREL recordings (VIRL native chunks, VIRC containers).
 *
 * Spec: https://github.com/btraceio/virel, doc/TraceContainerFormat.md (draft 0.1).
 * Link: libvirel_writer.a (cargo build --release), plus libc. See virel-writer/README.md.
 *
 * The library allocates nothing. The writer lives in caller memory of virel_writer_size() bytes,
 * 8-aligned; output is buffered in `out` (which bounds an event's size); class definitions are
 * kept in `meta`. The writer memory, `out`, `meta` and a memory sink's region must not overlap
 * (virel_writer_init fails with VIREL_EINVAL) and must outlive the writer. One thread per writer.
 *
 * Every int-returning call returns 0 or a negative virel_error; a call on a writer whose
 * virel_writer_init failed returns VIREL_EINVAL. The put functions return nothing: an event
 * that overflows `out` (up to half of it may still hold earlier records: an event of up to half
 * of `out` always fits), or is larger than 2^28 - 1 bytes, fails at virel_end_event and is
 * dropped. A put outside an event or pool entry is ignored, and reported once with VIREL_ESTATE
 * by the next call that is itself out of sequence, or else by the next begin_event,
 * begin_snapshot, begin_chunk, end_chunk, define_class or flush.
 *
 * Failed writes: after VIREL_EIO the call can be retried, and nothing is written twice. A file
 * descriptor that can seek is moved back over the part a failed write left behind. A sink that
 * cannot take that part back (a pipe, a socket, an O_APPEND file, a container over a write
 * callback, whose records take several calls) fails with VIREL_ETORN instead: the writer writes
 * no more, every later write and virel_writer_close fail with VIREL_ETORN, and what was written
 * before the failed write stays readable.
 *
 * Callbacks (virel_sink write/patch) must not call into the writer that calls them (such a call
 * fails with VIREL_ESTATE), must not keep `buf` after returning, and must not unwind through the
 * library (no C++ exceptions, no longjmp). */
#ifndef VIREL_WRITER_H
#define VIREL_WRITER_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

enum virel_error {
  VIREL_OK = 0,
  VIREL_EIO = -1,          /* the sink failed */
  VIREL_ETOOLARGE = -2,    /* an event or snapshot does not fit `out` */
  VIREL_EMETAFULL = -3,    /* the class definitions do not fit `meta` */
  VIREL_ESTATE = -4,       /* a call out of sequence */
  VIREL_ENOTSEEKABLE = -5, /* a finalized chunk needs a sink that can patch its header */
  VIREL_EINVAL = -6,       /* a bad argument */
  VIREL_ETORN = -7         /* the sink kept part of a failed write; see "Failed writes" */
};

enum { VIREL_FIELD_POOLED = 1, VIREL_FIELD_ARRAY = 2 };
enum { VIREL_SINK_FD = 1, VIREL_SINK_MEMORY = 2, VIREL_SINK_CALLBACK = 3 };
/* The registered END_OF_PARTITION type id: declare it as an event type without fields. */
enum { VIREL_TYPE_END_OF_PARTITION = 8 };

typedef int (*virel_write_fn)(void* ctx, const uint8_t* buf, size_t len);
typedef int (*virel_patch_fn)(void* ctx, uint64_t offset, const uint8_t* buf, size_t len);

/* Where the bytes go.
 * VIREL_SINK_FD: `fd`; patchable (finalized chunks) when it can seek and was not opened with
 *   O_APPEND (pwrite would append there).
 * VIREL_SINK_MEMORY: the region `buf[0..cap]`, an in-memory recording; see
 *   virel_writer_memory_len. Writing past `cap` fails with VIREL_EIO.
 * VIREL_SINK_CALLBACK: `write(ctx, ...)`, and `patch(ctx, offset, ...)` if not NULL; offsets
 *   count from the first byte handed to `write`. Callbacks return 0 on success; a `write` that
 *   fails must have taken none of the bytes, as a retry hands them over again. */
typedef struct {
  int kind;
  int fd;
  uint8_t* buf;
  size_t cap;
  virel_write_fn write;
  virel_patch_fn patch;
  void* ctx;
} virel_sink;

/* Wraps the output in a VIREL container with one "virel" stream. A container stream cannot be
 * patched: streaming chunks only. A chunk that fits half of `out` is one DATA record; the record that
 * starts a chunk is marked RESYNC. virel_writer_close ends the stream and writes the MANIFEST
 * and END records. */
typedef struct {
  uint64_t container_id;
  uint32_t stream_id; /* non-zero */
  const char* label;  /* optional, UTF-8 (VIREL_EINVAL otherwise) */
} virel_container_options;

typedef struct {
  const char* name;
  uint64_t class_id;
  uint32_t flags; /* VIREL_FIELD_* */
} virel_field;

typedef struct {
  int64_t start_nanos;      /* wall clock at the chunk start, UNIX epoch nanoseconds */
  int64_t start_ticks;      /* the producer's counter at the chunk start (informational) */
  int64_t ticks_per_second; /* event ticks are relative to the chunk start (spec 4.2) */
  uint64_t writer_id;
  int streaming; /* header never patched; any sink (spec 3.9.6). 0: finalized at
                  * virel_end_chunk, which needs a patchable sink (VIREL_ENOTSEEKABLE) */
} virel_chunk_options;

size_t virel_writer_size(void);
int virel_writer_init(void* w, size_t w_size, const virel_sink* sink,
                      const virel_container_options* container, uint8_t* out, size_t out_cap,
                      uint8_t* meta, size_t meta_cap);
/* Drops an unfinished event or snapshot, ends an open chunk (duration 0, finalized when the sink
 * can patch, as the final chunk), flushes, and ends a container. With no chunk open, marks the
 * last chunk FINAL-CHUNK when it was finalized on a patchable sink, so the stream reads as ended
 * cleanly. Later calls fail with VIREL_ESTATE; closing again returns 0 once it succeeded, and
 * after a failure retries what is left. Does not close a file descriptor. */
int virel_writer_close(void* w);
size_t virel_writer_memory_len(void* w);
int virel_flush(void* w);

/* Types, before the first chunk. Primitives are classes without fields ("long", "int", ...);
 * strings are "virel.String"; events have super type "jdk.jfr.Event". A type id is declared
 * once (VIREL_EINVAL otherwise). A field may name a type declared later, but every field's type
 * must be declared when a chunk starts (VIREL_EINVAL). A class has at most 256 fields
 * (VIREL_EINVAL). Ids 0 and 1 (bootstrap) and ids from 2^62
 * (reserved) are refused (VIREL_EINVAL, spec 5.3). END_OF_PARTITION (type 8) is declared as
 * "virel.eos" when the first chunk starts, unless declared before, and only under that name
 * without fields. Names are UTF-8. */
int virel_define_class(void* w, const char* name, uint64_t id, const char* super_type,
                       const virel_field* fields, size_t field_count);

int virel_begin_chunk(void* w, const virel_chunk_options* o);
/* Every chunk header is first written in the streaming state (size 0, STREAMING set), so a chunk
 * cut short by a crash is still readable. virel_end_chunk writes END_OF_PARTITION; a finalized
 * chunk, or a streaming one with `finalize` on a patchable sink, then gets its size, last
 * snapshot, duration and FINAL-CHUNK patched in first and STREAMING cleared last (spec 3.9.6).
 * Set `final_chunk` on the last chunk only: no chunk may follow it (VIREL_ESTATE). If the sink
 * fails, the chunk takes no more records (VIREL_ESTATE); calling virel_end_chunk again retries
 * without writing END_OF_PARTITION twice, unless it failed with VIREL_ETORN. */
int virel_end_chunk(void* w, int64_t duration_nanos, int finalize, int final_chunk);

/* Events: begin (a declared type other than END_OF_PARTITION, VIREL_EINVAL otherwise), the
 * fields in declaration order, end. */
int virel_begin_event(void* w, uint64_t type_id);
int virel_end_event(void* w);
void virel_abort_event(void* w);
void virel_put_long(void* w, int64_t v); /* long, int, short, char, array lengths */
void virel_put_byte(void* w, int8_t v);
void virel_put_boolean(void* w, int v);
void virel_put_float(void* w, float v);
void virel_put_double(void* w, double v);
void virel_put_string(void* w, const uint8_t* utf8, size_t len); /* NULL: null string */
void virel_put_bytes(void* w, const uint8_t* b, size_t len);     /* VIREL BYTES */
void virel_put_string_ref(void* w, uint64_t key); /* pooled string field; 0 = null */
void virel_put_ref(void* w, uint64_t key);        /* pooled non-string field; 0 = null */

/* State snapshots (constant pools): begin, per pool begin_pool then per entry pool_entry(key)
 * and its fields, end. A pool entry may be defined after the events that cite it. The
 * snapshot's `start_ticks` is chunk-relative like event ticks, not before the events written so
 * far (spec 4.2). */
int virel_begin_snapshot(void* w, int64_t start_ticks, int flush);
void virel_abort_snapshot(void* w);
int virel_begin_pool(void* w, uint64_t type_id);
int virel_pool_entry(void* w, uint64_t key);
int virel_end_snapshot(void* w);

#ifdef __cplusplus
}
#endif

#endif /* VIREL_WRITER_H */
