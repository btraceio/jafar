/* Checks the C ABI's argument and state contract (include/virel_writer.h): overlapping
 * buffers, calls on a writer whose init failed, re-entry from a sink callback, O_APPEND file
 * descriptors, invalid UTF-8, field values outside an event, a copied handle, and closing twice.
 * Usage: abi_test <scratch-dir>. Exits non-zero on the first failed check. */
#include "virel_writer.h"

#include <fcntl.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <unistd.h>

static int failures;

#define EXPECT(x, want)                                                                  \
  do {                                                                                   \
    int rc_ = (x);                                                                       \
    if (rc_ != (want)) {                                                                 \
      fprintf(stderr, "%s:%d: %s -> %d, want %d\n", __FILE__, __LINE__, #x, rc_, want); \
      failures++;                                                                        \
    }                                                                                    \
  } while (0)

static _Alignas(16) uint8_t wmem[1024];
static uint8_t out[4096], meta[4096];

static const char* path(const char* dir, const char* name) {
  static char p[4096];
  snprintf(p, sizeof p, "%s/%s", dir, name);
  return p;
}

static long file_size(const char* p) {
  struct stat st;
  return stat(p, &st) == 0 ? (long)st.st_size : -1;
}

static int reentry_result = 1;
static int reenter(void* ctx, const uint8_t* b, size_t n) {
  (void)b;
  (void)n;
  reentry_result = virel_flush(ctx); /* the writer is busy: must be refused */
  return 0;
}

static int discard(void* ctx, const uint8_t* b, size_t n) {
  (void)ctx;
  (void)b;
  (void)n;
  return 0;
}

/* Fails its `fail_call`-th call, taking nothing. */
static int calls, fail_call;
static int failing(void* ctx, const uint8_t* b, size_t n) {
  (void)ctx;
  (void)b;
  (void)n;
  return ++calls == fail_call;
}

/* Twenty events of 100 string bytes. */
static void events(void) {
  static const uint8_t text[100];
  for (int i = 0; i < 20; i++) {
    EXPECT(virel_begin_event(wmem, 200), 0);
    virel_put_string(wmem, text, sizeof text);
    EXPECT(virel_end_event(wmem), 0);
  }
}

static void declare(void) {
  virel_field f = {"s", 101, 0};
  EXPECT(virel_define_class(wmem, "virel.String", 101, NULL, NULL, 0), 0);
  EXPECT(virel_define_class(wmem, "my.event", 200, "jdk.jfr.Event", &f, 1), 0);
}

int main(int argc, char** argv) {
  if (argc != 2) {
    fprintf(stderr, "usage: %s <dir>\n", argv[0]);
    return 2;
  }
  const char* dir = argv[1];
  virel_sink cb = {VIREL_SINK_CALLBACK, -1, NULL, 0, discard, NULL, NULL};
  virel_chunk_options streaming = {1, 0, 1000000000, 1, 1};
  virel_chunk_options finalized = {1, 0, 1000000000, 1, 0};

  /* 1. overlapping buffers are refused, and the writer stays unusable */
  EXPECT(virel_writer_init(wmem, sizeof wmem, &cb, NULL, out, sizeof out, out + 100, 1024),
         VIREL_EINVAL);
  EXPECT(virel_writer_init(wmem, sizeof wmem, &cb, NULL, wmem + 8, 512, meta, sizeof meta),
         VIREL_EINVAL);
  static uint8_t region[8192];
  virel_sink mem = {VIREL_SINK_MEMORY, -1, region, sizeof region, NULL, NULL, NULL};
  EXPECT(virel_writer_init(wmem, sizeof wmem, &mem, NULL, region + 4096, 1024, meta, sizeof meta),
         VIREL_EINVAL);
  EXPECT(virel_begin_chunk(wmem, &streaming), VIREL_EINVAL);
  EXPECT(virel_writer_close(wmem), VIREL_EINVAL);

  /* 2. a failed init writes nothing: a container label that is not UTF-8 */
  const char* p = path(dir, "badlabel.virc");
  int fd = open(p, O_CREAT | O_TRUNC | O_WRONLY, 0644);
  virel_sink fds = {VIREL_SINK_FD, fd, NULL, 0, NULL, NULL, NULL};
  virel_container_options c = {1, 1, "\xff\xfe"};
  EXPECT(virel_writer_init(wmem, sizeof wmem, &fds, &c, out, sizeof out, meta, sizeof meta),
         VIREL_EINVAL);
  close(fd);
  EXPECT((int)file_size(p), 0);

  /* 3. names that are not UTF-8 are refused */
  EXPECT(virel_writer_init(wmem, sizeof wmem, &cb, NULL, out, sizeof out, meta, sizeof meta), 0);
  EXPECT(virel_define_class(wmem, "bad\xc3", 100, NULL, NULL, 0), VIREL_EINVAL);
  EXPECT(virel_define_class(wmem, "long", 100, "\x80", NULL, 0), VIREL_EINVAL);
  EXPECT(virel_define_class(wmem, "long", 100, NULL, NULL, 0), 0);
  EXPECT(virel_define_class(wmem, "dup", 100, NULL, NULL, 0), VIREL_EINVAL);
  virel_field f = {"v", 100, 0};
  EXPECT(virel_define_class(wmem, "t.event", 200, "jdk.jfr.Event", &f, 1), 0);

  /* 4. a field value outside an event is ignored and reported by the next call */
  EXPECT(virel_begin_chunk(wmem, &streaming), 0);
  virel_put_long(wmem, 1);
  EXPECT(virel_begin_event(wmem, 200), VIREL_ESTATE);
  EXPECT(virel_begin_event(wmem, 200), 0);
  virel_put_long(wmem, 2);
  EXPECT(virel_end_event(wmem), 0);
  EXPECT(virel_begin_event(wmem, 999), VIREL_EINVAL);

  /* a copy of the handle elsewhere is not a writer */
  static _Alignas(16) uint8_t copy[sizeof wmem];
  memcpy(copy, wmem, sizeof wmem);
  EXPECT(virel_flush(copy), VIREL_EINVAL);

  /* 5. closing ends the chunk; later calls are refused; closing again is fine */
  EXPECT(virel_writer_close(wmem), 0);
  EXPECT(virel_begin_chunk(wmem, &streaming), VIREL_ESTATE);
  EXPECT(virel_writer_close(wmem), 0);

  /* 6. a callback that calls back into its writer is refused */
  virel_sink re = {VIREL_SINK_CALLBACK, -1, NULL, 0, reenter, NULL, wmem};
  EXPECT(virel_writer_init(wmem, sizeof wmem, &re, NULL, out, sizeof out, meta, sizeof meta), 0);
  EXPECT(virel_define_class(wmem, "long", 100, NULL, NULL, 0), 0);
  EXPECT(virel_begin_chunk(wmem, &streaming), 0);
  EXPECT(virel_flush(wmem), 0);
  EXPECT(reentry_result, VIREL_ESTATE);
  EXPECT(virel_writer_close(wmem), 0);

  /* 7. an O_APPEND descriptor cannot patch: finalized chunks are refused */
  p = path(dir, "append.virl");
  fd = open(p, O_CREAT | O_TRUNC | O_WRONLY | O_APPEND, 0644);
  fds.fd = fd;
  EXPECT(virel_writer_init(wmem, sizeof wmem, &fds, NULL, out, sizeof out, meta, sizeof meta), 0);
  EXPECT(virel_begin_chunk(wmem, &finalized), VIREL_ENOTSEEKABLE);
  EXPECT(virel_begin_chunk(wmem, &streaming), 0);
  EXPECT(virel_end_chunk(wmem, 0, 1, 1), 0); /* finalize ignored: not patchable */
  EXPECT(virel_writer_close(wmem), 0);
  close(fd);
  fd = open(p, O_RDONLY);
  uint8_t h[76];
  EXPECT((int)read(fd, h, sizeof h), (int)sizeof h);
  close(fd);
  uint64_t size = 0;
  for (int i = 8; i < 16; i++) size = size << 8 | h[i];
  EXPECT((int)size, 0);           /* still streaming: never patched */
  EXPECT(h[67] & 0x04, 0x04);     /* STREAMING set */

  /* 8. a write the file takes in part (a full disk) is overwritten by the retry */
  signal(SIGXFSZ, SIG_IGN);
  long sizes[2];
  for (int limited = 0; limited < 2; limited++) {
    p = path(dir, "short.virl");
    fd = open(p, O_CREAT | O_TRUNC | O_RDWR, 0644);
    fds.fd = fd;
    EXPECT(virel_writer_init(wmem, sizeof wmem, &fds, NULL, out, sizeof out, meta, sizeof meta), 0);
    declare();
    EXPECT(virel_begin_chunk(wmem, &finalized), 0);
    events();
    if (limited) {
      struct rlimit old, low;
      getrlimit(RLIMIT_FSIZE, &old);
      low = old;
      low.rlim_cur = file_size(p) + 100;
      setrlimit(RLIMIT_FSIZE, &low);
      EXPECT(virel_end_chunk(wmem, 1, 1, 1), VIREL_EIO);
      setrlimit(RLIMIT_FSIZE, &old);
    }
    EXPECT(virel_end_chunk(wmem, 1, 1, 1), 0);
    EXPECT(virel_writer_close(wmem), 0);
    close(fd);
    sizes[limited] = file_size(p);
  }
  EXPECT(sizes[0] == sizes[1], 1);

  /* 9. a pipe keeps what it took: the writer stops instead of repeating it */
  int pipe_fds[2];
  EXPECT(pipe(pipe_fds), 0);
  fcntl(pipe_fds[1], F_SETFL, fcntl(pipe_fds[1], F_GETFL) | O_NONBLOCK);
  fds.fd = pipe_fds[1];
  EXPECT(virel_writer_init(wmem, sizeof wmem, &fds, NULL, out, sizeof out, meta, sizeof meta), 0);
  declare();
  EXPECT(virel_begin_chunk(wmem, &streaming), 0);
  static const uint8_t block[1000];
  int rc = 0;
  for (int i = 0; i < 100000 && rc == 0; i++) {
    rc = virel_begin_event(wmem, 200);
    if (rc == 0) {
      virel_put_string(wmem, block, sizeof block);
      EXPECT(virel_end_event(wmem), 0);
    }
  }
  if (rc == VIREL_ETORN) { /* EIO when the pipe took none of the write: a retry is safe */
    static uint8_t drained[1 << 16];
    EXPECT(read(pipe_fds[0], drained, sizeof drained) > 0, 1);
    EXPECT(virel_flush(wmem), VIREL_ETORN);
    EXPECT(virel_writer_close(wmem), VIREL_ETORN);
  } else {
    EXPECT(rc, VIREL_EIO);
  }
  close(pipe_fds[0]);
  close(pipe_fds[1]);

  /* 10. a container record cut between its header and its payload ends the writing */
  virel_sink part = {VIREL_SINK_CALLBACK, -1, NULL, 0, failing, NULL, NULL};
  virel_container_options co = {1, 1, NULL};
  for (int at = 1; at <= 2; at++) {
    fail_call = 0;
    EXPECT(virel_writer_init(wmem, sizeof wmem, &part, &co, out, sizeof out, meta, sizeof meta), 0);
    declare();
    EXPECT(virel_begin_chunk(wmem, &streaming), 0);
    calls = 0;
    fail_call = at;
    int want = at == 1 ? 0 : VIREL_ETORN;
    EXPECT(virel_end_chunk(wmem, 1, 0, 1), at == 1 ? VIREL_EIO : VIREL_ETORN);
    EXPECT(virel_end_chunk(wmem, 1, 0, 1), want);
    EXPECT(virel_writer_close(wmem), want);
  }

  if (failures) {
    fprintf(stderr, "%d C ABI checks failed\n", failures);
    return 1;
  }
  printf("ok   C ABI contract\n");
  return 0;
}
