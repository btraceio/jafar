package io.jafar.shell.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.parser.api.ParsingContext;
import io.jafar.parser.api.RecordingIndex;
import io.jafar.shell.JFRSession;
import io.jafar.shell.index.RecordingIndexStore;
import io.jafar.shell.index.RecordingIndexStore.Status;
import io.jafar.shell.jfrpath.JfrPathEvaluator;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * How many events of each type a recording holds, remembered between sessions: what {@code
 * EventCountCache} did for {@code ask}'s inventory ({@code CommandDispatcher.eventCounts}), now
 * done by the recording index store, which that path reaches through {@code
 * JfrPathEvaluator.countAllEventTypes} (task 2.3 of {@code doc/plans/jfr-sidecar-index.md}; this is
 * {@code EventCountCacheTest}, retargeted).
 *
 * <p>The properties are the old ones: an absent entry is a miss, not a failure; counts survive into
 * the next session without another pass; a replaced recording never answers from a stale count;
 * nothing that does not describe the file is stored. Each test runs on a copy of {@code
 * tck-test.jfr} with the store in a temporary directory.
 */
class EventCountsAcrossSessionsTest {
  private static final Path TCK =
      Path.of("..", "jfr-shell-tck", "src", "main", "resources", "tck-test.jfr")
          .toAbsolutePath()
          .normalize();

  @TempDir Path dir;
  private Path recording;
  private String dirBefore;

  @BeforeEach
  void setUp() throws Exception {
    recording = dir.resolve("counted.jfr");
    Files.copy(TCK, recording);
    dirBefore = System.getProperty(RecordingIndexStore.DIR_PROPERTY);
    System.setProperty(RecordingIndexStore.DIR_PROPERTY, dir.resolve("cache").toString());
  }

  @AfterEach
  void restore() {
    if (dirBefore == null) {
      System.clearProperty(RecordingIndexStore.DIR_PROPERTY);
    } else {
      System.setProperty(RecordingIndexStore.DIR_PROPERTY, dirBefore);
    }
  }

  /** What {@code CommandDispatcher.eventCounts} computes, in a session of its own. */
  private Map<String, Long> countInANewSession() throws Exception {
    try (JFRSession session = new JFRSession(recording, ParsingContext.create())) {
      return new TreeMap<>(new JfrPathEvaluator().countAllEventTypes(session));
    }
  }

  private static RecordingIndexStore store() {
    return RecordingIndexStore.defaultStore();
  }

  @Test
  void anAbsentEntryReadsAsAMissRatherThanFailing() {
    assertEquals(Status.ABSENT, store().lookup(recording).status());
    assertTrue(store().find(recording).isEmpty());
  }

  @Test
  void aMissingRecordingIsNotAnError() throws Exception {
    // The store is an optimisation and must never be the thing that fails a command.
    Path missing = dir.resolve("does-not-exist.jfr");
    assertEquals(Status.ABSENT, store().lookup(missing).status());
    RecordingIndex index = store().find(recording).orElse(null);
    assertEquals(null, index);
    countInANewSession();
    RecordingIndex built = store().find(recording).orElseThrow();
    assertFalse(store().save(missing, built), "an index is stored only for its own file");
  }

  /**
   * The first session counts and stores the index; the next answers from it without reading an
   * event. Shown by relabelling events after the first count, chunk headers, sizes and the
   * modification time left as they were: the next session still gives the first session's counts,
   * where a scan now counts the relabelled events under their new type.
   */
  @Test
  void countsSurviveIntoTheNextSessionWithoutAnotherPass() throws Exception {
    Map<String, Long> first = countInANewSession();
    assertEquals(Status.VALID, store().lookup(recording).status(), "stored by the first count");
    RecordingIndex index = store().find(recording).orElseThrow();
    FileTime mtime = Files.getLastModifiedTime(recording);
    Files.write(recording, relabelled(Files.readAllBytes(recording)));
    Files.setLastModifiedTime(recording, mtime);
    assertTrue(index.describes(RecordingIndex.fingerprint(recording)));

    assertEquals(first, countInANewSession(), "answered from the stored index");

    String enabled = System.getProperty(RecordingIndexStore.ENABLED_PROPERTY);
    System.setProperty(RecordingIndexStore.ENABLED_PROPERTY, "false");
    try {
      assertNotEquals(first, countInANewSession(), "a scan reads the damaged events");
    } finally {
      if (enabled == null) {
        System.clearProperty(RecordingIndexStore.ENABLED_PROPERTY);
      } else {
        System.setProperty(RecordingIndexStore.ENABLED_PROPERTY, enabled);
      }
    }
  }

  /**
   * {@code bytes} with up to 50 events of the first chunk's most frequent type id given the type id
   * of another type of that chunk whose id takes as many bytes: the events keep their size and
   * position, so the chunk still parses, and a header count moves them to the other type.
   */
  private byte[] relabelled(byte[] bytes) throws Exception {
    Map<Long, java.util.List<long[]>> byType = new TreeMap<>(); // id -> {typeIdPos, typeIdLen}
    io.jafar.parser.internal_api.ChunkParserListener positions =
        new io.jafar.parser.internal_api.ChunkParserListener() {
          @Override
          public boolean onEvent(
              io.jafar.parser.api.ParserContext context,
              long typeId,
              long eventStartPos,
              long rawSize,
              long payloadSize) {
            if (context.getChunkIndex() == 1) {
              int sizeLen = 1;
              while ((bytes[(int) eventStartPos + sizeLen - 1] & 0x80) != 0) {
                sizeLen++;
              }
              long typeLen = rawSize - payloadSize - sizeLen;
              synchronized (byType) {
                byType
                    .computeIfAbsent(typeId, k -> new java.util.ArrayList<>())
                    .add(new long[] {eventStartPos + sizeLen, typeLen});
              }
            }
            return true;
          }
        };
    try (io.jafar.parser.api.UntypedJafarParser parser =
        ParsingContext.create()
            .withParallelism(1)
            .newUntypedParser(recording)
            .withParserListener(positions)) {
      parser.handleHeaders(t -> true, (t, size, start, ctl) -> {});
      parser.run();
    }
    long from = -1;
    for (Map.Entry<Long, java.util.List<long[]>> e : byType.entrySet()) {
      if (from < 0 || e.getValue().size() > byType.get(from).size()) {
        from = e.getKey();
      }
    }
    long[] fromField = byType.get(from).get(0);
    long[] toField = null;
    for (Map.Entry<Long, java.util.List<long[]>> e : byType.entrySet()) {
      if (e.getKey() != from && e.getValue().get(0)[1] == fromField[1]) {
        toField = e.getValue().get(0);
        break;
      }
    }
    assertTrue(toField != null, "no other type id of the same length in chunk 1");
    byte[] out = bytes.clone();
    java.util.List<long[]> events = byType.get(from);
    for (int i = 0; i < Math.min(50, events.size()); i++) {
      System.arraycopy(bytes, (int) toField[0], out, (int) events.get(i)[0], (int) fromField[1]);
    }
    return out;
  }

  /**
   * A declared type with no event is absent from a successful count, which the inventory reads as 0
   * ("do not query"), not as unknown. The index keeps that distinction.
   */
  @Test
  void aTypeWithNoEventsIsAbsentFromASuccessfulCount() throws Exception {
    Map<String, Long> counts = countInANewSession();
    assertFalse(counts.isEmpty());
    Set<String> empty;
    try (JFRSession session = new JFRSession(recording, ParsingContext.create())) {
      empty = new TreeSet<>(session.getAvailableTypes());
    }
    empty.removeAll(counts.keySet());
    assertFalse(empty.isEmpty(), "tck-test.jfr declares event types it holds no event of");
    Map<String, Long> again = countInANewSession(); // from the index
    for (String type : empty) {
      assertFalse(again.containsKey(type), type);
    }
    assertFalse(again.containsValue(0L), "no zero entries: absence is the zero");
  }

  @Test
  void changingTheRecordingInvalidatesTheEntry() throws Exception {
    Map<String, Long> first = countInANewSession();
    RecordingIndex index = store().find(recording).orElseThrow();
    // Same path, more bytes: a stale count is the one outcome worse than no cache.
    byte[] original = Files.readAllBytes(recording);
    try (OutputStream out = Files.newOutputStream(recording, StandardOpenOption.APPEND)) {
      out.write(original, 0, (int) index.chunks().get(0).size());
    }
    // the old index is the file's first chunks: offered for extension, never as the answer
    assertEquals(Status.EXTENDABLE, store().lookup(recording).status());
    assertTrue(store().lookup(recording).valid().isEmpty());
    Map<String, Long> grown = countInANewSession();
    assertNotEquals(first, grown, "a replaced recording must miss, not answer");
    assertEquals(
        2 * first.get("jdk.GCHeapSummary"),
        grown.get("jdk.GCHeapSummary"),
        "its first chunk twice");
    assertEquals(Status.VALID, store().lookup(recording).status(), "and is indexed again");
  }

  @Test
  void anIndexThatDoesNotDescribeTheFileIsNotStored() throws Exception {
    countInANewSession();
    RecordingIndex index = store().find(recording).orElseThrow();
    Files.delete(store().indexFile(recording));
    Files.setLastModifiedTime(
        recording, FileTime.fromMillis(Files.getLastModifiedTime(recording).toMillis() + 1000));
    assertFalse(store().save(recording, index));
    assertEquals(Status.ABSENT, store().lookup(recording).status());
  }
}
