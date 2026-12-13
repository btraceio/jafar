package io.jafar.pprof.internal;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Times {@link PprofReader} or {@link ReferencePprofReader} on five inputs. Not a test: {@code
 * ./gradlew :pprof-parser:bench [-Preader=reference]}.
 *
 * <p>Per input it prints the parse time of the file (median, minimum and 10th percentile over the
 * measured parses), the bytes one parse allocates, the bytes the result retains and, for a gzip
 * file, the 10th percentile of decompressing it with {@code GZIPInputStream.readAllBytes()} and
 * doing nothing else: the part of the parse time no change to the reader can remove. Parse times on
 * a shared machine move by 10-20% between runs: compare two readers by alternating runs and taking
 * each one's best 10th percentile, never from one run each. The byte figures do not move.
 *
 * <p>Inputs: {@code go-cpu.pb.gz} and {@code ap-cpu.pb.gz} as Go and async-profiler wrote them;
 * {@code real-x500.pb.gz}, the protobuf of the nine real gzip profiles concatenated 500 times and
 * compressed again, which is a valid {@code Profile} (repeated fields append); and {@code
 * samples.pb.gz} with the same bytes uncompressed as {@code samples.pprof}, a built profile of
 * 150,000 samples with packed stacks of 2 to 29 frames, two values and up to two labels each.
 */
public final class PprofParseBench {

  private static final com.sun.management.ThreadMXBean THREADS =
      (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();

  private static volatile Object sink;

  private PprofParseBench() {}

  public static void main(String[] args) throws IOException {
    Path real = Path.of(args[0]);
    Path work = Files.createDirectories(Path.of(args[1]));
    boolean reference = args.length > 2 && args[2].equals("reference");

    ByteArrayOutputStream concatenated = new ByteArrayOutputStream();
    try (Stream<Path> list = Files.list(real)) {
      for (Path p : list.filter(f -> f.toString().endsWith(".pb.gz")).sorted().toList()) {
        concatenated.write(gunzip(p));
      }
    }
    byte[] once = concatenated.toByteArray();
    try (OutputStream out =
        new GZIPOutputStream(Files.newOutputStream(work.resolve("real-x500.pb.gz")))) {
      for (int i = 0; i < 500; i++) {
        out.write(once);
      }
    }
    byte[] samples = samples();
    Files.write(work.resolve("samples.pprof"), samples);
    try (OutputStream out =
        new GZIPOutputStream(Files.newOutputStream(work.resolve("samples.pb.gz")))) {
      out.write(samples);
    }

    System.out.println("reader: " + (reference ? "ReferencePprofReader" : "PprofReader"));
    run(work.resolve("real-x500.pb.gz"), 40, 60, reference);
    run(work.resolve("samples.pb.gz"), 40, 60, reference);
    run(work.resolve("samples.pprof"), 40, 60, reference);
    run(real.resolve("go-cpu.pb.gz"), 20_000, 20_000, reference);
    run(real.resolve("ap-cpu.pb.gz"), 20_000, 20_000, reference);
  }

  private static Object parse(Path file, boolean reference) throws IOException {
    return reference ? ReferencePprofReader.read(file) : PprofReader.read(file);
  }

  private static byte[] gunzip(Path file) throws IOException {
    try (GZIPInputStream in = new GZIPInputStream(Files.newInputStream(file), 65536)) {
      return in.readAllBytes();
    }
  }

  private static void run(Path file, int warmup, int measured, boolean reference)
      throws IOException {
    for (int i = 0; i < warmup; i++) {
      sink = parse(file, reference);
    }
    int batch = measured > 1000 ? 100 : 1;
    int rounds = measured / batch;
    long[] nanos = new long[rounds];
    long thread = Thread.currentThread().getId();
    long allocatedBefore = THREADS.getThreadAllocatedBytes(thread);
    for (int i = 0; i < rounds; i++) {
      long start = System.nanoTime();
      for (int j = 0; j < batch; j++) {
        sink = parse(file, reference);
      }
      nanos[i] = (System.nanoTime() - start) / batch;
    }
    long allocated = (THREADS.getThreadAllocatedBytes(thread) - allocatedBefore) / (rounds * batch);
    Arrays.sort(nanos);

    long gzipOnly = -1;
    if (file.toString().endsWith(".gz")) {
      long[] gz = new long[rounds];
      for (int i = 0; i < Math.min(warmup, 2000); i++) {
        sink = gunzip(file);
      }
      for (int i = 0; i < rounds; i++) {
        long start = System.nanoTime();
        for (int j = 0; j < batch; j++) {
          sink = gunzip(file);
        }
        gz[i] = (System.nanoTime() - start) / batch;
      }
      Arrays.sort(gz);
      gzipOnly = gz[rounds / 10];
    }

    sink = null;
    long usedBefore = usedHeap();
    Object result = parse(file, reference);
    long retained = usedHeap() - usedBefore;
    sink = result;

    System.out.printf(
        "%-18s %,11d bytes  parse median=%,d min=%,d p10=%,d ns  allocated=%,d B  retained=%,d B"
            + "  gzip only p10=%,d ns%n",
        file.getFileName(),
        Files.size(file),
        nanos[rounds / 2],
        nanos[0],
        nanos[rounds / 10],
        allocated,
        retained,
        gzipOnly);
  }

  private static long usedHeap() {
    for (int i = 0; i < 4; i++) {
      System.gc();
    }
    return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
  }

  // ---- the built profile ----

  private static byte[] samples() throws IOException {
    int functions = 4_000;
    int locations = 8_000;
    Random random = new Random(7);
    ByteArrayOutputStream out = new ByteArrayOutputStream(1 << 23);
    ByteArrayOutputStream strings = new ByteArrayOutputStream(1 << 20);
    int[] next = {0};
    string(strings, next, "");
    int cpu = string(strings, next, "cpu");
    int nanoseconds = string(strings, next, "nanoseconds");
    int samplesName = string(strings, next, "samples");
    int count = string(strings, next, "count");
    int threadName = string(strings, next, "thread_name");
    int requestBytes = string(strings, next, "request_bytes");
    int bytes = string(strings, next, "bytes");
    int[] threads = new int[64];
    for (int i = 0; i < threads.length; i++) {
      threads[i] = string(strings, next, "worker-" + i);
    }

    len(out, 1, message(1, cpu, 2, nanoseconds));
    len(out, 1, message(1, samplesName, 2, count));
    for (int s = 0; s < 150_000; s++) {
      ByteArrayOutputStream sample = new ByteArrayOutputStream(96);
      ByteArrayOutputStream stack = new ByteArrayOutputStream(64);
      for (int depth = 2 + random.nextInt(28); depth > 0; depth--) {
        varint(stack, 1 + random.nextInt(locations));
      }
      len(sample, 1, stack.toByteArray());
      ByteArrayOutputStream values = new ByteArrayOutputStream(8);
      varint(values, 1_000_000L + random.nextInt(100_000_000));
      varint(values, 1 + random.nextInt(50));
      len(sample, 2, values.toByteArray());
      if (random.nextInt(5) < 4) {
        len(sample, 3, message(1, threadName, 2, threads[random.nextInt(threads.length)]));
      }
      if (random.nextInt(2) == 0) {
        len(sample, 3, message(1, requestBytes, 3, 1000 + random.nextInt(5000), 4, bytes));
      }
      len(out, 2, sample.toByteArray());
    }
    int binary = string(strings, next, "/bin/built-app");
    len(out, 3, message(1, 1, 2, 0x100000000L, 3, 0x200000000L, 5, binary, 7, 1));
    for (int i = 0; i < locations; i++) {
      ByteArrayOutputStream location = new ByteArrayOutputStream(32);
      field(location, 1, i + 1);
      field(location, 2, 1);
      field(location, 3, 0x100000000L + i * 64L);
      len(location, 4, message(1, 1 + random.nextInt(functions), 2, 10 + random.nextInt(2000)));
      if (random.nextInt(10) == 0) {
        len(location, 4, message(1, 1 + random.nextInt(functions), 2, 10 + random.nextInt(2000)));
      }
      len(out, 4, location.toByteArray());
    }
    for (int i = 0; i < functions; i++) {
      int name =
          string(strings, next, "com.example.pkg" + i % 37 + ".Class" + i + ".method" + i % 11);
      int file = string(strings, next, "/src/com/example/pkg" + i % 37 + "/Class" + i + ".java");
      len(out, 5, message(1, i + 1, 2, name, 3, name, 4, file));
    }
    // Go writes the string table last; so does this.
    out.write(strings.toByteArray());
    len(out, 11, message(1, cpu, 2, nanoseconds));
    field(out, 12, 10_000_000);
    field(out, 10, 60_000_000_000L);
    field(out, 9, 1_700_000_000_000_000_000L);
    return out.toByteArray();
  }

  /** Appends a string-table entry (field 6) and returns its index. */
  private static int string(ByteArrayOutputStream table, int[] next, String s) {
    len(table, 6, s.getBytes(StandardCharsets.UTF_8));
    return next[0]++;
  }

  /** A message of varint fields, given as {@code field number, value} pairs. */
  private static byte[] message(long... fieldsAndValues) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(16);
    for (int i = 0; i < fieldsAndValues.length; i += 2) {
      field(out, (int) fieldsAndValues[i], fieldsAndValues[i + 1]);
    }
    return out.toByteArray();
  }

  private static void field(ByteArrayOutputStream out, int number, long value) {
    varint(out, (long) number << 3);
    varint(out, value);
  }

  private static void len(ByteArrayOutputStream out, int number, byte[] content) {
    varint(out, (long) number << 3 | 2);
    varint(out, content.length);
    out.write(content, 0, content.length);
  }

  private static void varint(ByteArrayOutputStream out, long value) {
    while ((value & ~0x7FL) != 0) {
      out.write((int) (value & 0x7F | 0x80));
      value >>>= 7;
    }
    out.write((int) value);
  }
}
