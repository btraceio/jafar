package io.jafar.otlp.internal;

import io.jafar.otlp.api.OtlpProfile;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * Times {@link OtlpReader} or {@link ReferenceOtlpReader} on four inputs, and the loop a consumer
 * runs over the result. Not a test: {@code ./gradlew :otlp-parser:bench [-Preader=reference]}.
 *
 * <p>Per input it prints the parse time (median, minimum and 10th percentile over the measured
 * parses), the bytes one parse allocates, the bytes the result retains, and the time and the
 * allocation of one pass over the result in the way {@code otlp-shell} reads it. Parse times on a
 * shared machine move by 10-20% between runs: compare two readers by alternating runs and taking
 * each one's best 10th percentile, never from one run each. The byte figures do not move.
 *
 * <p>Inputs: {@code conv-multi-cpu.otlp} and {@code ap-cpu.otlp} as async-profiler wrote them;
 * {@code real-x150}, the eight readable real files concatenated 150 times, which is a valid {@code
 * ProfilesData} (repeated fields append) dominated by its dictionaries; and {@code samples}, a
 * built profile of 150,000 samples over 25,000 stacks of 8 to 79 frames, which is dominated by its
 * samples.
 */
public final class OtlpParseBench {

  private static final String[] REAL = {
    "ap-alloc",
    "ap-cpu-b",
    "ap-cpu",
    "ap-wall",
    "conv-alloc",
    "conv-cpu",
    "conv-multi-cpu",
    "conv-multi-wall"
  };

  private static final com.sun.management.ThreadMXBean THREADS =
      (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();

  private static volatile Object sink;
  private static long blackhole;

  private OtlpParseBench() {}

  public static void main(String[] args) throws IOException {
    Path real = Path.of(args[0]);
    Path work = Files.createDirectories(Path.of(args[1]));
    boolean reference = args.length > 2 && args[2].equals("reference");

    Path concatenated = work.resolve("real-x150.otlp");
    try (OutputStream out = Files.newOutputStream(concatenated)) {
      for (int i = 0; i < 150; i++) {
        for (String name : REAL) out.write(Files.readAllBytes(real.resolve(name + ".otlp")));
      }
    }
    Path samples = work.resolve("samples.otlp");
    Files.write(samples, sampleHeavyProfile());

    System.out.println("reader: " + (reference ? "reference (before)" : "OtlpReader"));
    run(Files.readAllBytes(concatenated), "real-x150", 40, 60, 1, reference);
    run(Files.readAllBytes(samples), "samples", 60, 80, 1, reference);
    run(
        Files.readAllBytes(real.resolve("conv-multi-cpu.otlp")),
        "conv-multi-cpu",
        30_000,
        300,
        100,
        reference);
    run(Files.readAllBytes(real.resolve("ap-cpu.otlp")), "ap-cpu", 30_000, 300, 100, reference);
    if (blackhole == 42) System.out.println();
  }

  private static OtlpProfile.ProfilesData parse(byte[] input, boolean reference)
      throws IOException {
    return reference ? ReferenceOtlpReader.parse(input) : OtlpReader.parse(input);
  }

  private static void run(
      byte[] input, String name, int warmups, int rounds, int batch, boolean reference)
      throws IOException {
    for (int i = 0; i < warmups; i++) sink = parse(input, reference);

    long thread = Thread.currentThread().threadId();
    long[] nanos = new long[rounds];
    long allocatedBefore = THREADS.getThreadAllocatedBytes(thread);
    for (int i = 0; i < rounds; i++) {
      long start = System.nanoTime();
      for (int j = 0; j < batch; j++) sink = parse(input, reference);
      nanos[i] = (System.nanoTime() - start) / batch;
    }
    long allocated =
        (THREADS.getThreadAllocatedBytes(thread) - allocatedBefore) / ((long) rounds * batch);
    Arrays.sort(nanos);

    sink = null;
    long usedBefore = usedHeap();
    OtlpProfile.ProfilesData data = parse(input, reference);
    long retained = usedHeap() - usedBefore;

    int passes = batch > 1 ? 20_000 : 60;
    for (int i = 0; i < passes; i++) blackhole += consume(data);
    long[] passNanos = new long[passes];
    long passAllocatedBefore = THREADS.getThreadAllocatedBytes(thread);
    for (int i = 0; i < passes; i++) {
      long start = System.nanoTime();
      blackhole += consume(data);
      passNanos[i] = System.nanoTime() - start;
    }
    long passAllocated = (THREADS.getThreadAllocatedBytes(thread) - passAllocatedBefore) / passes;
    Arrays.sort(passNanos);

    System.out.printf(
        "%-15s %,11d bytes  parse ns: median=%,d min=%,d p10=%,d  allocated=%,d  retained=%,d"
            + "  consume ns: median=%,d  allocated=%,d%n",
        name,
        input.length,
        nanos[rounds / 2],
        nanos[0],
        nanos[rounds / 10],
        allocated,
        retained,
        passNanos[passes / 2],
        passAllocated);
    sink = data;
  }

  private static long usedHeap() {
    for (int i = 0; i < 4; i++) System.gc();
    return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
  }

  /**
   * One pass over the samples as {@code OtlpPathEvaluator} and {@code OtlpProfileReader} make it:
   * the values summed (or the timestamps counted), the attribute indices and the stack's location
   * indices walked, every list by an enhanced {@code for}.
   */
  private static long consume(OtlpProfile.ProfilesData data) {
    long sum = 0;
    List<OtlpProfile.Stack> stacks = data.dictionary().stackTable();
    List<OtlpProfile.Location> locations = data.dictionary().locationTable();
    for (OtlpProfile.Profile profile : data.profiles()) {
      for (OtlpProfile.Sample sample : profile.samples()) {
        if (sample.values().isEmpty()) {
          sum += sample.timestampsUnixNano().size();
        } else {
          for (long value : sample.values()) sum += value;
        }
        for (long timestamp : sample.timestampsUnixNano()) sum ^= timestamp;
        for (int attribute : sample.attributeIndices()) sum += attribute;
        int stack = sample.stackIndex();
        if (stack >= 0 && stack < stacks.size()) {
          for (int location : stacks.get(stack).locationIndices()) {
            if (location >= 0 && location < locations.size()) {
              sum += locations.get(location).lines().size();
            }
          }
        }
      }
    }
    return sum;
  }

  // ---- The sample-heavy profile, in the opentelemetry-proto v1.10.0 layout ----

  private static byte[] sampleHeavyProfile() {
    Random random = new Random(7);
    int functions = 6_000;
    int stacks = 25_000;
    int samples = 150_000;
    int attributes = 300;

    ByteArrayOutputStream dict = new ByteArrayOutputStream();
    message(dict, 1, new ByteArrayOutputStream()); // mapping 0
    ByteArrayOutputStream m = new ByteArrayOutputStream();
    field(m, 1, 0x7f0000000000L);
    field(m, 2, 0x7f0000100000L);
    field(m, 4, 1);
    message(dict, 1, m);

    message(dict, 2, new ByteArrayOutputStream()); // location 0
    for (int i = 1; i <= functions; i++) {
      ByteArrayOutputStream line = new ByteArrayOutputStream();
      field(line, 1, i);
      field(line, 2, 1 + random.nextInt(2000));
      m = new ByteArrayOutputStream();
      field(m, 1, 1);
      field(m, 2, 0x7f0000000000L + i * 64L);
      message(m, 3, line);
      message(dict, 2, m);
    }

    message(dict, 3, new ByteArrayOutputStream()); // function 0
    for (int i = 1; i <= functions; i++) {
      m = new ByteArrayOutputStream();
      field(m, 1, 2 + i);
      field(m, 3, 2 + functions + (i % 500));
      message(dict, 3, m);
    }

    string(dict, 5, "");
    string(dict, 5, "cpu");
    string(dict, 5, "nanoseconds");
    for (int i = 1; i <= functions; i++) {
      string(dict, 5, "com.example.pkg" + (i % 97) + ".Service" + (i % 811) + ".handleRequest" + i);
    }
    for (int i = 0; i < 500; i++) string(dict, 5, "Service" + i + ".java");
    int threadName = 3 + functions + 500;
    string(dict, 5, "thread.name");

    message(dict, 6, new ByteArrayOutputStream()); // attribute 0
    for (int i = 1; i <= attributes; i++) {
      ByteArrayOutputStream value = new ByteArrayOutputStream();
      string(value, 1, "worker-" + i);
      m = new ByteArrayOutputStream();
      field(m, 1, threadName);
      message(m, 2, value);
      message(dict, 6, m);
    }

    message(dict, 7, new ByteArrayOutputStream()); // stack 0
    for (int i = 1; i <= stacks; i++) {
      ByteArrayOutputStream packed = new ByteArrayOutputStream();
      int depth = 8 + random.nextInt(72);
      for (int d = 0; d < depth; d++) varint(packed, 1 + random.nextInt(functions));
      m = new ByteArrayOutputStream();
      message(m, 1, packed);
      message(dict, 7, m);
    }

    ByteArrayOutputStream profile = new ByteArrayOutputStream();
    ByteArrayOutputStream type = new ByteArrayOutputStream();
    field(type, 1, 1);
    field(type, 2, 2);
    message(profile, 1, type);
    long start = 1_780_000_000_000_000_000L;
    for (int i = 0; i < samples; i++) {
      m = new ByteArrayOutputStream();
      field(m, 1, 1 + random.nextInt(stacks));
      ByteArrayOutputStream packed = new ByteArrayOutputStream();
      varint(packed, 1 + random.nextInt(attributes));
      message(m, 2, packed);
      // One sample in ten stands for several observations, as jfrconv writes them.
      int observations = random.nextInt(10) == 0 ? 1 + random.nextInt(20) : 1;
      packed = new ByteArrayOutputStream();
      for (int j = 0; j < observations; j++) varint(packed, 10_000_000L + random.nextInt(1000));
      message(m, 4, packed);
      packed = new ByteArrayOutputStream();
      for (int j = 0; j < observations; j++) fixed64(packed, start + i * 10_000_000L + j);
      message(m, 5, packed);
      message(profile, 2, m);
    }
    profile.write(3 << 3 | 1); // time_unix_nano, fixed64
    fixed64(profile, start);
    field(profile, 4, 1_500_000_000_000L);
    message(profile, 5, type);
    field(profile, 6, 10_000_000);

    ByteArrayOutputStream scope = new ByteArrayOutputStream();
    message(scope, 2, profile);
    ByteArrayOutputStream resource = new ByteArrayOutputStream();
    message(resource, 2, scope);
    ByteArrayOutputStream data = new ByteArrayOutputStream();
    message(data, 1, resource);
    message(data, 2, dict);
    return data.toByteArray();
  }

  private static void varint(ByteArrayOutputStream out, long value) {
    while ((value & ~0x7FL) != 0) {
      out.write((int) ((value & 0x7F) | 0x80));
      value >>>= 7;
    }
    out.write((int) value);
  }

  private static void field(ByteArrayOutputStream out, int number, long value) {
    varint(out, (long) number << 3);
    varint(out, value);
  }

  private static void message(ByteArrayOutputStream out, int number, ByteArrayOutputStream body) {
    varint(out, ((long) number << 3) | 2);
    varint(out, body.size());
    out.writeBytes(body.toByteArray());
  }

  private static void string(ByteArrayOutputStream out, int number, String value) {
    ByteArrayOutputStream body = new ByteArrayOutputStream();
    body.writeBytes(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    message(out, number, body);
  }

  private static void fixed64(ByteArrayOutputStream out, long value) {
    for (int i = 0; i < 8; i++) out.write((int) (value >>> (8 * i)));
  }
}
