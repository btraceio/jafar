/* Per-event cost through the C ABI: 20 M events of three longs and a pooled string, one
 * streaming chunk, into a discarding callback. Usage: bench. Not run by CI (timing). */
#define _POSIX_C_SOURCE 199309L /* clock_gettime under -std=c11 */
#include "virel_writer.h"
#include <stdio.h>
#include <time.h>
static _Alignas(16) uint8_t w[1024];
static uint8_t out[1 << 16], meta[1 << 14];
static int sink(void* c, const uint8_t* b, size_t n) { (void)c; (void)b; (void)n; return 0; }
int main(void) {
  virel_sink s = {VIREL_SINK_CALLBACK, -1, NULL, 0, sink, NULL, NULL};
  if (virel_writer_init(w, sizeof w, &s, NULL, out, sizeof out, meta, sizeof meta)) return 1;
  virel_define_class(w, "long", 100, NULL, NULL, 0);
  virel_define_class(w, "virel.String", 101, NULL, NULL, 0);
  virel_field f[] = {{"startTime", 100, 0}, {"a", 100, 0}, {"b", 100, 0}, {"label", 101, VIREL_FIELD_POOLED}};
  virel_define_class(w, "e", 200, "jdk.jfr.Event", f, 4);
  virel_chunk_options o = {1, 0, 1000000000, 1, 1};
  virel_begin_chunk(w, &o);
  const long N = 20000000;
  struct timespec a, b;
  clock_gettime(CLOCK_MONOTONIC, &a);
  for (long i = 0; i < N; i++) {
    virel_begin_event(w, 200);
    virel_put_long(w, i);
    virel_put_long(w, i * 3);
    virel_put_long(w, 42);
    virel_put_string_ref(w, (uint64_t)(i & 15) + 1);
    if (virel_end_event(w)) return 1;
  }
  clock_gettime(CLOCK_MONOTONIC, &b);
  printf("%.1f ns/event\n", ((b.tv_sec - a.tv_sec) * 1e9 + (b.tv_nsec - a.tv_nsec)) / N);
  return 0;
}
