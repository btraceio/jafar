package io.jafar.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.jafar.parser.api.JfrType;
import io.jafar.parser.api.ParserContext;
import io.jafar.parser.api.ParsingContext;
import io.jafar.parser.api.TypedJafarParser;
import io.jafar.parser.api.UntypedJafarParser;
import io.jafar.parser.api.UntypedStrategy;
import io.jafar.parser.impl.ParsingContextImpl;
import io.jafar.parser.impl.TypedJafarParserImpl;
import io.jafar.parser.impl.UntypedJafarParserImpl;
import io.jafar.parser.internal_api.ChunkParserListener;
import io.jafar.parser.internal_api.RecordingStream;
import io.jafar.parser.internal_api.UntypedDeserializerCache;
import io.jafar.parser.internal_api.metadata.MetadataClass;
import io.jafar.parser.types.JFRGCHeapSummary;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Issue #361: GraalVM {@code native-image} detection and {@code -Djafar.codegen=false} disable
 * runtime bytecode generation on both untyped and typed paths without loading {@code
 * parser-codegen}.
 */
class NativeImageCodegenDisableTest {
  private static final Path RECORDING =
      Paths.get("../jfr-shell-tck/src/main/resources/tck-test.jfr");

  private static final String[] WATCHED_PROPERTIES = {
    ParsingContextImpl.CODEGEN_PROPERTY,
    UntypedJafarParserImpl.GENERATED_PROPERTY,
    "org.graalvm.nativeimage.imagecode",
    "com.oracle.graalvm.isaot",
    "jdk.module.main"
  };

  private static final List<String> FORBIDDEN_CODEGEN_CLASSES =
      Arrays.asList(
          "io.jafar.parser.internal_api.GeneratedUntypedEventStreamFactory",
          "io.jafar.parser.internal_api.CodeGeneratorDeserializerFactory",
          "io.jafar.parser.impl.EventStreamGenerated",
          "io.jafar.parser.internal_api.UntypedCodeGenerator",
          "io.jafar.parser.internal_api.CodeGenerator",
          "io.jafar.parser.internal_api.ClassDefiners");

  private static Map<String, Long> referenceCounts;
  private static long referenceTotal;

  private final Map<String, String> saved = new HashMap<>();

  @JfrType("test.NonExistentEvent")
  public interface NonExistentEvent {
    long startTime();
  }

  private record UntypedRun(Map<String, Long> countsByType, int cachedDeserializers) {}

  @BeforeAll
  static void computeReference() throws Exception {
    UntypedRun generated = runUntyped(ParsingContext.create(), UntypedStrategy.SPARSE_ACCESS);
    assertTrue(generated.cachedDeserializers() > 0, "reference run must use generated reader");
    referenceCounts = generated.countsByType();
    referenceTotal = referenceCounts.values().stream().mapToLong(Long::longValue).sum();
    assertTrue(referenceTotal > 0, "reference recording must contain events");
    assertFalse(referenceCounts.isEmpty(), "reference recording must contain event types");
  }

  @BeforeEach
  void saveAndClearProperties() {
    for (String key : WATCHED_PROPERTIES) {
      saved.put(key, System.getProperty(key));
      System.clearProperty(key);
    }
  }

  @AfterEach
  void restoreProperties() {
    for (String key : WATCHED_PROPERTIES) {
      String value = saved.get(key);
      if (value == null) {
        System.clearProperty(key);
      } else {
        System.setProperty(key, value);
      }
    }
  }

  private static UntypedRun runUntyped(ParsingContext ctx, UntypedStrategy strategy)
      throws Exception {
    Map<String, LongAdder> counts = new ConcurrentHashMap<>();
    AtomicInteger cached = new AtomicInteger();
    ChunkParserListener probe =
        new ChunkParserListener() {
          @Override
          public boolean onChunkEnd(ParserContext context, int chunkIndex, boolean skipped) {
            UntypedDeserializerCache cache = context.get(UntypedDeserializerCache.class);
            if (cache != null) {
              cached.accumulateAndGet(cache.size(), Math::max);
            }
            return true;
          }
        };
    try (UntypedJafarParser p =
        ((UntypedJafarParserImpl) ctx.newUntypedParser(RECORDING, strategy))
            .withParserListener(probe)) {
      p.handle(
          (type, event, ctl) ->
              counts.computeIfAbsent(type.getName(), k -> new LongAdder()).increment());
      p.run();
    }
    Map<String, Long> sorted = new TreeMap<>();
    counts.forEach((k, v) -> sorted.put(k, v.sum()));
    return new UntypedRun(sorted, cached.get());
  }

  @ParameterizedTest
  @CsvSource({
    "jafar.codegen, false",
    "org.graalvm.nativeimage.imagecode, buildtime",
    "org.graalvm.nativeimage.imagecode, runtime",
    "com.oracle.graalvm.isaot, true",
    "jdk.module.main, org.graalvm.nativeimage.builder"
  })
  void untypedParserFallsBackToGenericEventStreamWithIdenticalEvents(String prop, String value)
      throws Exception {
    System.setProperty(prop, value);

    try (UntypedJafarParser p = ParsingContext.create().newUntypedParser(RECORDING)) {
      assertFalse(((UntypedJafarParserImpl) p).usesGeneratedReader());
    }

    UntypedRun created = runUntyped(ParsingContext.create(), UntypedStrategy.FULL_ITERATION);
    assertEquals(0, created.cachedDeserializers(), "generic reader must not populate cache");
    assertEquals(referenceCounts, created.countsByType());

    UntypedRun empty = runUntyped(ParsingContextImpl.EMPTY, UntypedStrategy.SPARSE_ACCESS);
    assertEquals(0, empty.cachedDeserializers(), "EMPTY context generic reader must not cache");
    assertEquals(referenceCounts, empty.countsByType());
  }

  @Test
  void genericFallbackPreservesTypeFilteringAndHeaderHandlers() throws Exception {
    System.setProperty("org.graalvm.nativeimage.imagecode", "buildtime");

    LongAdder filteredCount = new LongAdder();
    try (UntypedJafarParser p = ParsingContext.create().newUntypedParser(RECORDING)) {
      assertFalse(((UntypedJafarParserImpl) p).usesGeneratedReader());
      p.handle(
          t -> "jdk.GCHeapSummary".equals(t.getName()),
          (type, event, ctl) -> filteredCount.increment());
      p.run();
    }
    assertEquals(referenceCounts.get("jdk.GCHeapSummary"), filteredCount.sum());

    LongAdder headerCount = new LongAdder();
    try (UntypedJafarParser p = ParsingContext.create().newUntypedParser(RECORDING)) {
      p.handleHeaders(t -> true, (type, size, startTime, ctl) -> headerCount.increment());
      p.run();
    }
    assertEquals(referenceTotal, headerCount.sum());
  }

  @ParameterizedTest
  @CsvSource({
    "jafar.codegen, false, jafar.codegen=false",
    "org.graalvm.nativeimage.imagecode, buildtime, org.graalvm.nativeimage.imagecode=buildtime",
    "com.oracle.graalvm.isaot, true, com.oracle.graalvm.isaot=true"
  })
  void typedParserWithoutBuildTimeFactoryFailsLoudlyInsteadOfDeliveringNull(
      String prop, String value, String expectedReasonFragment) {
    System.setProperty(prop, value);
    AtomicInteger handlerCalls = new AtomicInteger();

    IOException thrown =
        assertThrows(
            IOException.class,
            () -> {
              try (TypedJafarParser p = ParsingContext.create().newTypedParser(RECORDING)) {
                p.handle(JFRGCHeapSummary.class, (ev, ctl) -> handlerCalls.incrementAndGet());
                p.handle(JFRGCHeapSummary.class, (ev, ctl) -> handlerCalls.incrementAndGet());
                p.run();
              }
            });

    assertEquals(
        0, handlerCalls.get(), "handlers must never receive null when codegen is disabled");
    IllegalStateException cause = findCause(thrown, IllegalStateException.class);
    assertNotNull(cause, "expected IllegalStateException in cause chain: " + thrown);
    assertTrue(cause.getMessage().contains("jdk.GCHeapSummary"), cause.getMessage());
    assertTrue(cause.getMessage().contains(JFRGCHeapSummary.class.getName()), cause.getMessage());
    assertTrue(cause.getMessage().contains(expectedReasonFragment), cause.getMessage());
    assertTrue(thrown.getMessage().contains(expectedReasonFragment), thrown.getMessage());
  }

  @Test
  void typedParserWithZeroMatchingEventsDoesNotThrowWhenCodegenDisabled() throws Exception {
    System.setProperty(ParsingContextImpl.CODEGEN_PROPERTY, "false");
    AtomicInteger calls = new AtomicInteger();
    try (TypedJafarParser p = ParsingContext.create().newTypedParser(RECORDING)) {
      p.handle(NonExistentEvent.class, (ev, ctl) -> calls.incrementAndGet());
      p.run();
    }
    assertEquals(0, calls.get());
  }

  @Test
  void typedListenerSkipUsesTypeSkipperDirectlyWhenCodegenDisabled() throws Exception {
    System.setProperty("org.graalvm.nativeimage.imagecode", "buildtime");
    LongAdder skippedEvents = new LongAdder();
    ChunkParserListener listener =
        new ChunkParserListener() {
          @Override
          public boolean onEvent(
              ParserContext context,
              long typeId,
              long eventStartPos,
              long rawSize,
              long payloadSize) {
            MetadataClass clz = context.getMetadataLookup().getClass(typeId);
            if (clz != null && "jdk.GCHeapSummary".equals(clz.getName())) {
              assertNull(
                  clz.getDeserializer(),
                  "no runtime deserializer may be bound when codegen is disabled");
              try {
                clz.skip(context.get(RecordingStream.class));
                skippedEvents.increment();
              } catch (IOException e) {
                throw new RuntimeException(e);
              }
            }
            return true;
          }
        };
    try (TypedJafarParser p =
        ((TypedJafarParserImpl) ParsingContext.create().newTypedParser(RECORDING))
            .withParserListener(listener)) {
      p.run();
    }
    assertEquals(referenceCounts.get("jdk.GCHeapSummary"), skippedEvents.sum());
  }

  @Test
  void disablingCodegenDoesNotPoisonSubsequentEnabledParses() throws Exception {
    System.setProperty(ParsingContextImpl.CODEGEN_PROPERTY, "false");
    UntypedRun disabled = runUntyped(ParsingContext.create(), UntypedStrategy.SPARSE_ACCESS);
    assertEquals(0, disabled.cachedDeserializers());

    System.clearProperty(ParsingContextImpl.CODEGEN_PROPERTY);
    UntypedRun enabled = runUntyped(ParsingContext.create(), UntypedStrategy.SPARSE_ACCESS);
    assertTrue(enabled.cachedDeserializers() > 0, "enabled parse after disabled must use codegen");
    assertEquals(referenceCounts, enabled.countsByType());

    LongAdder typedCount = new LongAdder();
    try (TypedJafarParser p = ParsingContext.create().newTypedParser(RECORDING)) {
      p.handle(
          JFRGCHeapSummary.class,
          (ev, ctl) -> {
            assertNotNull(ev);
            typedCount.increment();
          });
      p.run();
    }
    assertEquals(referenceCounts.get("jdk.GCHeapSummary"), typedCount.sum());
  }

  @ParameterizedTest
  @CsvSource({
    "org.graalvm.nativeimage.imagecode, buildtime",
    "com.oracle.graalvm.isaot, true",
    "jafar.codegen, false"
  })
  void freshJvmLoadsZeroParserCodegenClassesWhenDisabled(
      String prop, String value, @TempDir Path tmp) throws Exception {
    Path logFile = tmp.resolve("classload.log");
    ChildResult res =
        runChildJvm(logFile, System.getProperty("java.class.path"), "-D" + prop + "=" + value);

    assertEquals(0, res.exitCode(), "child failed:\n" + res.output());
    assertTrue(res.output().contains("usesGeneratedReader=false"), res.output());
    assertTrue(res.output().contains("events=" + referenceTotal), res.output());
    assertTrue(res.output().contains("types=" + referenceCounts.size()), res.output());

    String log = Files.readString(logFile, StandardCharsets.UTF_8);
    // R9 non-vacuity: confirm the class-load log captured this run's core classes
    assertTrue(
        log.contains("io.jafar.parser.impl.ParsingContextImpl"), "missing core class in log");
    assertTrue(log.contains("io.jafar.parser.impl.EventStream "), "missing EventStream in log");

    for (String forbidden : FORBIDDEN_CODEGEN_CLASSES) {
      assertFalse(
          log.contains(forbidden),
          "parser-codegen class " + forbidden + " must not be loaded when " + prop + "=" + value);
    }
    for (String line : log.split("\\R")) {
      if (isGeneratedHiddenClass(line)) {
        fail(
            "unexpected jafar runtime-generated hidden class when "
                + prop
                + "="
                + value
                + ": "
                + line);
      }
    }
  }

  @Test
  void freshJvmPositiveControlLoadsParserCodegenClassesWhenEnabled(@TempDir Path tmp)
      throws Exception {
    Path logFile = tmp.resolve("classload-enabled.log");
    ChildResult res = runChildJvm(logFile, System.getProperty("java.class.path"));

    assertEquals(0, res.exitCode(), "child failed:\n" + res.output());
    assertTrue(res.output().contains("usesGeneratedReader=true"), res.output());
    assertTrue(res.output().contains("events=" + referenceTotal), res.output());

    String log = Files.readString(logFile, StandardCharsets.UTF_8);
    assertTrue(
        log.contains("io.jafar.parser.internal_api.GeneratedUntypedEventStreamFactory"),
        "positive control must observe GeneratedUntypedEventStreamFactory in class-load log");
    assertTrue(
        log.contains("io.jafar.parser.impl.EventStreamGenerated"),
        "positive control must observe EventStreamGenerated in class-load log");
    boolean sawGeneratedHiddenClass = false;
    for (String line : log.split("\\R")) {
      if (isGeneratedHiddenClass(line)) {
        sawGeneratedHiddenClass = true;
        break;
      }
    }
    assertTrue(
        sawGeneratedHiddenClass,
        "positive control must observe runtime-generated jafar hidden classes in class-load log");
  }

  private static boolean isGeneratedHiddenClass(String line) {
    // Hidden classes defined via Lookup.defineHiddenClass(..., NESTMATE) log as
    // "io.jafar.parser.<Name>/0x<hex> source: <nestHost>", while JDK lambdas carry "$$Lambda".
    return line.startsWith("io.jafar.parser.")
        && line.contains("/0x")
        && !line.contains("$$Lambda");
  }

  private record ChildResult(int exitCode, String output) {}

  private static ChildResult runChildJvm(
      Path classLoadLog, String classpath, String... extraJvmArgs) throws Exception {
    String javaBin = Paths.get(System.getProperty("java.home"), "bin", "java").toString();
    Path outFile = classLoadLog.resolveSibling(classLoadLog.getFileName() + ".out");
    List<String> cmd = new ArrayList<>();
    cmd.add(javaBin);
    cmd.add("-Xmx512m");
    cmd.add("-Xlog:class+load:file=" + classLoadLog.toAbsolutePath() + ":none");
    cmd.addAll(Arrays.asList(extraJvmArgs));
    cmd.add("-cp");
    cmd.add(classpath);
    cmd.add(ChildProbe.class.getName());
    cmd.add(RECORDING.toAbsolutePath().toString());

    ProcessBuilder pb = new ProcessBuilder(cmd);
    pb.redirectErrorStream(true);
    pb.redirectOutput(outFile.toFile());
    Process proc = pb.start();
    try {
      boolean finished = proc.waitFor(60, TimeUnit.SECONDS);
      if (!finished) {
        proc.destroyForcibly();
        proc.waitFor(5, TimeUnit.SECONDS);
        String partial =
            Files.exists(outFile) ? Files.readString(outFile, StandardCharsets.UTF_8) : "";
        fail("child JVM timed out after 60s:\n" + partial);
      }
      String output = Files.readString(outFile, StandardCharsets.UTF_8);
      return new ChildResult(proc.exitValue(), output);
    } finally {
      if (proc.isAlive()) {
        proc.destroyForcibly();
      }
    }
  }

  private static <T extends Throwable> T findCause(Throwable t, Class<T> type) {
    for (Throwable cur = t; cur != null; cur = cur.getCause()) {
      if (type.isInstance(cur)) {
        return type.cast(cur);
      }
    }
    return null;
  }

  /** Entry point spawned in an isolated JVM to verify zero {@code parser-codegen} class loads. */
  public static final class ChildProbe {
    public static void main(String[] args) throws Exception {
      Path recording = Paths.get(args[0]);
      // Touch EMPTY as well as a fresh context to prove EMPTY.<clinit> triggers no ServiceLoader.
      ParsingContext empty = ParsingContextImpl.EMPTY;
      ParsingContext ctx = ParsingContext.create();

      Map<String, LongAdder> counts = new ConcurrentHashMap<>();
      boolean generated;
      try (UntypedJafarParser p = ctx.newUntypedParser(recording)) {
        generated = ((UntypedJafarParserImpl) p).usesGeneratedReader();
        p.handle(
            (type, event, ctl) ->
                counts.computeIfAbsent(type.getName(), k -> new LongAdder()).increment());
        p.run();
      }
      long total = counts.values().stream().mapToLong(LongAdder::sum).sum();
      System.out.println("usesGeneratedReader=" + generated);
      System.out.println("events=" + total);
      System.out.println("types=" + counts.size());

      // Also exercise typed context creation (and listener-only parse) on EMPTY without codegen.
      if (!generated) {
        try (TypedJafarParser tp = empty.newTypedParser(recording)) {
          tp.run();
        }
        System.out.println("typedSkipOk=true");
      }
    }
  }
}
