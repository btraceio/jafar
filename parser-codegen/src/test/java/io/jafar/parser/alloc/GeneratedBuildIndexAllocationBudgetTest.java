package io.jafar.parser.alloc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.management.ThreadMXBean;
import io.jafar.parser.api.ParserContext;
import io.jafar.parser.api.ParsingContext;
import io.jafar.parser.api.RecordingIndex;
import io.jafar.parser.api.UntypedJafarParser;
import io.jafar.parser.impl.UntypedJafarParserImpl;
import io.jafar.parser.internal_api.ChunkParserListener;
import io.jafar.testsupport.AllocationBudgets;
import io.jafar.testsupport.AllocationMeter;
import java.lang.management.ManagementFactory;
import java.nio.file.Paths;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Allocation budget of building a recording index ({@code UntypedJafarParser.buildIndex()}) of
 * {@code tck-test.jfr}: one header pass with start times, read with the generated reader ({@code
 * EventStreamGenerated}, asserted with {@code usesGeneratedReader()}), plus the walk over the chunk
 * headers before and after it. Same fixture, warm-ups, pool-thread accounting and JVM pins as
 * {@code HeaderCountAllocationBudgetTest}, whose header pass this is; the difference between the
 * two figures is what the index costs: per chunk and per type, never per event.
 */
class GeneratedBuildIndexAllocationBudgetTest {

  /** Real Datadog profiler recording, checked in: 67,657 events in 2 chunks. */
  private static final String RECORDING = "../jfr-shell-tck/src/main/resources/tck-test.jfr";

  /** Budget key without the JDK suffix; {@link AllocationBudgets#check} appends {@code jdk21}. */
  private static final String KEY = "parser-codegen.build-index.tck-test.jfr";

  private static final int EVENTS = 67657;

  @Test
  void buildingAnIndexStaysWithinAllocationBudget() throws Exception {
    measure(KEY, RECORDING, EVENTS);
  }

  /** Two discarded warm-up parses of {@code recording}, then one measured against {@code key}. */
  private static void measure(String key, String recording, int expectedEvents) throws Exception {
    // Two discarded warm-up parses: the first pays the lazy parser/context initialization (~14x
    // steady state), the second one more lazy step observed on JDK 21 (kb/a4-jdk8-alloc).
    Set<Long> previousPoolThreads = new HashSet<>();
    for (int i = 0; i < 2; i++) {
      AllocationMeter warmUpMeter = AllocationMeter.start();
      assertEquals(
          expectedEvents,
          parse(warmUpMeter, recording),
          "warm-up parse " + i + ": " + recording + " changed?");
      warmUpMeter.stop(); // discarded: lazy-init bytes, never compared against the budget
      previousPoolThreads.addAll(warmUpMeter.poolThreadIds());
    }

    ThreadMXBean threadBean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    long callerBefore = threadBean.getThreadAllocatedBytes(Thread.currentThread().getId());
    AllocationMeter meter = AllocationMeter.start();
    int events = parse(meter, recording);
    long bytes = meter.stop();
    long callingThreadOnly =
        threadBean.getThreadAllocatedBytes(Thread.currentThread().getId()) - callerBefore;
    // Printed on every run: the pool share is where per-event decode regressions land, so a
    // meter watching only the calling thread would miss them (AC-3.2; the recorded R5 mutation
    // run uses this line to show exactly that blindness). The thread count shows how many of
    // the pinned pool's 2 threads actually took a chunk of this recording.
    System.out.println(
        "alloc "
            + key
            + "."
            + AllocationBudgets.jdkKey()
            + " aggregate="
            + bytes
            + " callingThreadOnly="
            + callingThreadOnly
            + " pool="
            + (bytes - callingThreadOnly)
            + " poolThreads="
            + meter.poolThreadIds().size());

    assertEquals(expectedEvents, events, recording + " event count changed");
    Set<Long> poolThreads = meter.poolThreadIds();
    assertFalse(
        poolThreads.isEmpty(),
        "no pool thread was marked: withParserListener.onChunkEnd is not delivered on the pool"
            + " threads that parse the chunks, so the meter would see only the calling thread's"
            + " bytes (AC-3.2)");
    AllocationMeter.assertFreshPoolThreads(previousPoolThreads, poolThreads);
    AllocationBudgets.check(key, bytes);
  }

  /**
   * One index build of the recording: a fresh {@link ParsingContext} and a parser listener that
   * marks the chunk-pool threads. Returns the number of events the index counts.
   */
  private static int parse(AllocationMeter meter, String recording) throws Exception {
    ParsingContext context = ParsingContext.create();
    RecordingIndex index;
    try (UntypedJafarParser parser =
        context
            .newUntypedParser(Paths.get(recording))
            .withParserListener(
                new ChunkParserListener() {
                  @Override
                  public boolean onChunkEnd(ParserContext ctx, int chunkIndex, boolean skipped) {
                    meter.markCurrentThread();
                    return true;
                  }
                })) {
      // Without this the cell would measure the generic reader parser-core budgets.
      assertTrue(
          ((UntypedJafarParserImpl) parser).usesGeneratedReader(),
          "parse would not use the generated reader");
      index = parser.buildIndex();
    }
    long events = 0;
    for (long count : index.counts().values()) {
      events += count;
    }
    return (int) events;
  }
}
