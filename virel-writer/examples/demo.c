/* Writes one recording of each output shape, for checking with a VIREL reader:
 *   fin.virl    two finalized chunks, to a file descriptor
 *   stream.virl one streaming chunk, through a write-only callback (as to a pipe)
 *   mem.virl    a streaming and a finalized chunk, into a memory region, then saved
 *   cont.virc   two streaming chunks in a VIREL container, to a file descriptor
 * Usage: demo <output-dir>. check/main.go reads the files and checks every value. */
#include "virel_writer.h"

#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#define CK(x)                                                              \
  do {                                                                     \
    int rc_ = (x);                                                         \
    if (rc_) {                                                             \
      fprintf(stderr, "%s:%d: %s -> %d\n", __FILE__, __LINE__, #x, rc_); \
      exit(1);                                                             \
    }                                                                      \
  } while (0)

enum {
  T_LONG = 100,
  T_STRING = 101,
  T_METHOD = 102,
  T_STACK = 103,
  T_FRAME = 104,
  T_EVENT = 1073741824,
  T_SAMPLE = 1073741825
};

static _Alignas(16) uint8_t wmem[1024];
static uint8_t out[1 << 16], meta[1 << 14];

static void define(void* w) {
  CK(virel_define_class(w, "long", T_LONG, NULL, NULL, 0));
  CK(virel_define_class(w, "virel.String", T_STRING, NULL, NULL, 0));
  virel_field ev[] = {{"startTime", T_LONG, 0},
                      {"sequence", T_LONG, 0},
                      {"label", T_STRING, VIREL_FIELD_POOLED},
                      {"note", T_STRING, 0}};
  CK(virel_define_class(w, "demo.event", T_EVENT, "jdk.jfr.Event", ev, 4));
  virel_field m[] = {{"name", T_STRING, 0}};
  CK(virel_define_class(w, "demo.Method", T_METHOD, NULL, m, 1));
  virel_field st[] = {{"frames", T_FRAME, VIREL_FIELD_ARRAY}};
  CK(virel_define_class(w, "demo.StackTrace", T_STACK, NULL, st, 1));
  virel_field fr[] = {{"method", T_METHOD, VIREL_FIELD_POOLED}, {"bci", T_LONG, 0}};
  CK(virel_define_class(w, "demo.Frame", T_FRAME, NULL, fr, 2));
  virel_field s[] = {{"startTime", T_LONG, 0}, {"stackTrace", T_STACK, VIREL_FIELD_POOLED}};
  CK(virel_define_class(w, "demo.sample", T_SAMPLE, "jdk.jfr.Event", s, 2));
  CK(virel_define_class(w, "virel.eos", VIREL_TYPE_END_OF_PARTITION, "jdk.jfr.Event", NULL, 0));
}

/* n events (sequence 0..n-1, startTime 1000 + 10*i, label key i%4 with 0 = null, note BYTES
 * {0x01,0xff} when i%3 == 0 else "inline"), one snapshot defining labels 1..3, methods and
 * stack 7 (work@13, main@5), then two samples citing stack 7. `last` marks the recording's
 * last chunk (FINAL-CHUNK, when it is finalized). */
static void chunk(void* w, int streaming, int n, int64_t start_nanos, int last) {
  virel_chunk_options o = {start_nanos, 987654321, 1000000000, 0x1234, streaming};
  CK(virel_begin_chunk(w, &o));
  for (int i = 0; i < n; i++) {
    CK(virel_begin_event(w, T_EVENT));
    virel_put_long(w, 1000 + i * 10);
    virel_put_long(w, i);
    virel_put_string_ref(w, (uint64_t)(i % 4));
    if (i % 3 == 0) {
      virel_put_bytes(w, (const uint8_t*)"\x01\xff", 2);
    } else {
      virel_put_string(w, (const uint8_t*)"inline", 6);
    }
    CK(virel_end_event(w));
  }
  /* defined after the events that cite it: a forward reference within the chunk */
  CK(virel_begin_snapshot(w, 1000 + n * 10, 0));
  CK(virel_begin_pool(w, T_STRING));
  for (int k = 1; k <= 3; k++) {
    char s[16];
    int len = snprintf(s, sizeof s, "label-%d", k);
    CK(virel_pool_entry(w, (uint64_t)k));
    virel_put_string(w, (const uint8_t*)s, (size_t)len);
  }
  CK(virel_begin_pool(w, T_METHOD));
  CK(virel_pool_entry(w, 1));
  virel_put_string(w, (const uint8_t*)"main", 4);
  CK(virel_pool_entry(w, 2));
  virel_put_string(w, (const uint8_t*)"work", 4);
  CK(virel_begin_pool(w, T_STACK));
  CK(virel_pool_entry(w, 7));
  virel_put_long(w, 2); /* two frames */
  virel_put_ref(w, 2);
  virel_put_long(w, 13);
  virel_put_ref(w, 1);
  virel_put_long(w, 5);
  CK(virel_end_snapshot(w));
  for (int i = 0; i < 2; i++) {
    CK(virel_begin_event(w, T_SAMPLE));
    virel_put_long(w, 5000 + i);
    virel_put_ref(w, 7);
    CK(virel_end_event(w));
  }
  CK(virel_end_chunk(w, 123456, !streaming, last));
}

static int file_write(void* ctx, const uint8_t* b, size_t n) {
  return fwrite(b, 1, n, (FILE*)ctx) == n ? 0 : -1;
}

static const char* path(const char* dir, const char* name) {
  static char p[4096];
  snprintf(p, sizeof p, "%s/%s", dir, name);
  return p;
}

int main(int argc, char** argv) {
  if (argc != 2) {
    fprintf(stderr, "usage: %s <output-dir>\n", argv[0]);
    return 2;
  }
  const char* dir = argv[1];
  if (virel_writer_size() > sizeof wmem) {
    fprintf(stderr, "the writer needs %zu bytes\n", virel_writer_size());
    return 1;
  }

  /* 1. finalized chunks to a file descriptor */
  int fd = open(path(dir, "fin.virl"), O_CREAT | O_TRUNC | O_WRONLY, 0644);
  virel_sink fd_sink = {VIREL_SINK_FD, fd, NULL, 0, NULL, NULL, NULL};
  CK(virel_writer_init(wmem, sizeof wmem, &fd_sink, NULL, out, sizeof out, meta, sizeof meta));
  define(wmem);
  chunk(wmem, 0, 50, 1700000000000000000LL, 0);
  chunk(wmem, 0, 30, 1700000001000000000LL, 1);
  CK(virel_writer_close(wmem));
  close(fd);

  /* 2. a streaming chunk through a callback that cannot patch: finalized chunks are refused */
  FILE* f = fopen(path(dir, "stream.virl"), "wb");
  virel_sink cb = {VIREL_SINK_CALLBACK, -1, NULL, 0, file_write, NULL, f};
  CK(virel_writer_init(wmem, sizeof wmem, &cb, NULL, out, sizeof out, meta, sizeof meta));
  define(wmem);
  virel_chunk_options fin = {0, 0, 1000000000, 1, 0};
  if (virel_begin_chunk(wmem, &fin) != VIREL_ENOTSEEKABLE) {
    fprintf(stderr, "a finalized chunk on a write-only sink must fail with ENOTSEEKABLE\n");
    return 1;
  }
  chunk(wmem, 1, 40, 1700000002000000000LL, 1);
  CK(virel_writer_close(wmem));
  fclose(f);

  /* 3. an in-memory recording */
  static uint8_t region[1 << 20];
  virel_sink mem = {VIREL_SINK_MEMORY, -1, region, sizeof region, NULL, NULL, NULL};
  CK(virel_writer_init(wmem, sizeof wmem, &mem, NULL, out, sizeof out, meta, sizeof meta));
  define(wmem);
  chunk(wmem, 1, 20, 1700000003000000000LL, 0);
  chunk(wmem, 0, 10, 1700000004000000000LL, 1);
  CK(virel_writer_close(wmem));
  size_t len = virel_writer_memory_len(wmem);
  f = fopen(path(dir, "mem.virl"), "wb");
  if (fwrite(region, 1, len, f) != len) return 1;
  fclose(f);

  /* 4. a container around two streaming chunks */
  fd = open(path(dir, "cont.virc"), O_CREAT | O_TRUNC | O_WRONLY, 0644);
  fd_sink.fd = fd;
  virel_container_options c = {0xC0FFEE, 1, "demo"};
  CK(virel_writer_init(wmem, sizeof wmem, &fd_sink, &c, out, sizeof out, meta, sizeof meta));
  define(wmem);
  chunk(wmem, 1, 15, 1700000005000000000LL, 0);
  chunk(wmem, 1, 5, 1700000006000000000LL, 1);
  CK(virel_writer_close(wmem));
  close(fd);

  printf("writer state: %zu bytes; in-memory recording: %zu bytes\n", virel_writer_size(), len);
  return 0;
}
