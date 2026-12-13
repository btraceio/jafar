package io.jafar.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Slices of one spliced mapping read concurrently, as the chunk threads and the thread-local
 * constant-pool slices of a recording larger than 2 GiB do. Each slice must read the file's bytes
 * whatever the other slices do.
 *
 * <p>The bulk read used to move the position of the {@code MappedByteBuffer} that all slices share,
 * read relative to it and move it back: a second thread could move it in between, and the first
 * copied bytes from the second one's place in the file. On a 4.16 GB recording (690 copies of one
 * chunk) some constant-pool strings of identical chunks then decoded differently, in 6 of 8 runs on
 * 4 processors and none of 3 on one.
 */
class SplicedMappedByteBufferConcurrencyTest {

  private static final int FILE_SIZE = 1 << 20;
  private static final int SPLICE_SIZE = 64 * 1024;
  private static final int THREADS = 4;
  private static final int READS_PER_THREAD = 200_000;

  @TempDir Path dir;

  private static byte expected(long position) {
    return (byte) (position * 31 + (position >>> 8));
  }

  @Test
  void concurrentBulkReadsOfSlicesSeeTheFileBytes() throws Exception {
    byte[] data = new byte[FILE_SIZE];
    for (int i = 0; i < data.length; i++) {
      data[i] = expected(i);
    }
    Path file = Files.write(dir.resolve("data.bin"), data);
    SplicedMappedByteBuffer mapping = new SplicedMappedByteBuffer(file, SPLICE_SIZE);

    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CyclicBarrier start = new CyclicBarrier(THREADS);
    try {
      List<Future<String>> results = new ArrayList<>();
      for (int t = 0; t < THREADS; t++) {
        long seed = t;
        results.add(
            pool.submit(
                () -> {
                  CustomByteBuffer slice = mapping.slice(0, FILE_SIZE);
                  Random random = new Random(seed);
                  byte[] buffer = new byte[256];
                  start.await();
                  for (int i = 0; i < READS_PER_THREAD; i++) {
                    int length = 1 + random.nextInt(buffer.length);
                    long position = random.nextInt(FILE_SIZE - length);
                    slice.position(position);
                    slice.get(buffer, 0, length);
                    for (int k = 0; k < length; k++) {
                      if (buffer[k] != expected(position + k)) {
                        return "read "
                            + i
                            + ": byte "
                            + (position + k)
                            + " is "
                            + buffer[k]
                            + ", the file holds "
                            + expected(position + k);
                      }
                    }
                    assertEquals(position + length, slice.position());
                  }
                  return null;
                }));
      }
      for (Future<String> result : results) {
        assertEquals(null, result.get(5, TimeUnit.MINUTES));
      }
    } finally {
      pool.shutdownNow();
    }
  }
}
