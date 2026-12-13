package io.jafar.shell.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.jafar.parser.api.ChunkStats;
import io.jafar.parser.api.ParsingContext;
import io.jafar.parser.api.RecordingIndex;
import io.jafar.parser.api.UntypedJafarParser;
import io.jafar.shell.JFRSession;
import io.jafar.shell.index.RecordingIndexStore.Status;
import io.jafar.shell.jfrpath.JfrPathEvaluator;
import io.jafar.shell.jfrpath.JfrPathParser;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.CRC32;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The index store: where indexes live, when one may answer, and that stale or hostile files never
 * do (test 4 of {@code doc/plans/jfr-sidecar-index.md} section 9). Each case is a copy of {@code
 * tck-test.jfr} and a store in a temporary directory.
 */
class RecordingIndexStoreTest {
  private static final Path TCK =
      Path.of("..", "jfr-shell-tck", "src", "main", "resources", "tck-test.jfr")
          .toAbsolutePath()
          .normalize();

  @TempDir Path dir;
  private Path recording;
  private RecordingIndexStore store;
  private FileTime mtime;

  @BeforeEach
  void setUp() throws IOException {
    recording = dir.resolve("rec").resolve("tck-copy.jfr");
    Files.createDirectories(recording.getParent());
    Files.copy(TCK, recording);
    mtime = Files.getLastModifiedTime(recording);
    store = new RecordingIndexStore(dir.resolve("cache"), true);
  }

  private static RecordingIndex build(Path recording) throws Exception {
    try (UntypedJafarParser parser = ParsingContext.create().newUntypedParser(recording)) {
      return parser.buildIndex();
    }
  }

  private RecordingIndex saved() throws Exception {
    RecordingIndex index = build(recording);
    assertTrue(store.save(recording, index));
    return index;
  }

  private void assertMiss(Status expected, String why) {
    RecordingIndexStore.Lookup lookup = store.lookup(recording);
    assertEquals(expected, lookup.status(), why + ": " + lookup);
    assertNull(lookup.index(), why);
    assertTrue(store.find(recording).isEmpty(), why);
  }

  @Test
  void aSavedIndexAnswersForItsRecording() throws Exception {
    RecordingIndex index = saved();
    RecordingIndexStore.Lookup lookup = store.lookup(recording);
    assertEquals(Status.VALID, lookup.status(), lookup.toString());
    assertEquals(index, lookup.index());
    assertEquals(store.indexFile(recording), lookup.file());
    assertTrue(lookup.file().getFileName().toString().endsWith(".jfri"));
    assertTrue(lookup.file().startsWith(dir.resolve("cache")), "kept in the cache directory");
    try (UntypedJafarParser parser = ParsingContext.create().newUntypedParser(recording)) {
      assertEquals(parser.countEvents(), lookup.index().counts());
    }
  }

  @Test
  void nothingIsWrittenBesideTheRecording() throws Exception {
    saved();
    try (var files = Files.list(recording.getParent())) {
      assertEquals(List.of(recording), files.toList());
    }
  }

  @Test
  void anAbsentIndexIsAMiss() {
    assertMiss(Status.ABSENT, "nothing saved");
  }

  @Test
  void aDisabledStoreReadsAndWritesNothing() throws Exception {
    RecordingIndex index = saved();
    RecordingIndexStore off = new RecordingIndexStore(dir.resolve("cache"), false);
    assertEquals(Status.DISABLED, off.lookup(recording).status());
    assertFalse(off.save(recording, index));
  }

  @Test
  void theDefaultStoreFollowsItsProperties() {
    String dirBefore = System.getProperty(RecordingIndexStore.DIR_PROPERTY);
    String enabledBefore = System.getProperty(RecordingIndexStore.ENABLED_PROPERTY);
    try {
      System.setProperty(RecordingIndexStore.DIR_PROPERTY, dir.resolve("x").toString());
      System.clearProperty(RecordingIndexStore.ENABLED_PROPERTY);
      assertEquals(dir.resolve("x"), RecordingIndexStore.defaultStore().directory());
      assertTrue(RecordingIndexStore.defaultStore().enabled());
      System.setProperty(RecordingIndexStore.ENABLED_PROPERTY, "false");
      assertFalse(RecordingIndexStore.defaultStore().enabled());
    } finally {
      restore(RecordingIndexStore.DIR_PROPERTY, dirBefore);
      restore(RecordingIndexStore.ENABLED_PROPERTY, enabledBefore);
    }
  }

  /** The Gradle wiring keeps every test's indexes out of the developer's cache directory. */
  @Test
  void testsDoNotUseTheUserCacheDirectory() {
    Path configured = RecordingIndexStore.defaultStore().directory();
    assertNotNull(configured);
    Path userCache = Path.of(System.getProperty("user.home"), ".cache");
    assertFalse(configured.toAbsolutePath().startsWith(userCache), configured.toString());
    assertNotNull(System.getProperty(RecordingIndexStore.DIR_PROPERTY), "set by build.gradle");
  }

  /**
   * An appended chunk: the index no longer answers, but it is the file's first chunks, so the
   * lookup offers it for extension (format version 2) and the {@code index} command extends it.
   */
  @Test
  void anAppendedChunkMakesTheIndexExtendable() throws Exception {
    RecordingIndex index = saved();
    byte[] original = Files.readAllBytes(recording);
    try (OutputStream out = Files.newOutputStream(recording, StandardOpenOption.APPEND)) {
      out.write(original, 0, (int) index.chunks().get(0).size());
    }
    Files.setLastModifiedTime(recording, mtime);
    RecordingIndexStore.Lookup lookup = store.lookup(recording);
    assertEquals(Status.EXTENDABLE, lookup.status(), lookup.toString());
    assertEquals(index, lookup.index());
    assertEquals("covers the first 2 of 3 finished chunks", lookup.detail());
    assertTrue(lookup.valid().isEmpty());
    assertTrue(store.find(recording).isEmpty());

    IndexCommands.BuildOutcome outcome = IndexCommands.build(recording, false, store);
    assertTrue(outcome.ok(), outcome.toString());
    assertEquals("built", outcome.action());
    assertEquals("EXTENDABLE, covers the first 2 of 3 finished chunks", outcome.detail());
    assertEquals(build(recording), outcome.index());
    assertEquals(Status.VALID, store.lookup(recording).status());
    assertCountsAreTheScans();
  }

  /** Counting events extends an extendable index and stores the result. */
  @Test
  void countingExtendsAnExtendableIndex() throws Exception {
    RecordingIndex index = saved();
    byte[] original = Files.readAllBytes(recording);
    try (OutputStream out = Files.newOutputStream(recording, StandardOpenOption.APPEND)) {
      out.write(original, 0, (int) index.chunks().get(0).size());
    }
    assertEquals(Status.EXTENDABLE, store.lookup(recording).status());
    assertCountsAreTheScans();
    RecordingIndexStore.Lookup after = store.lookup(recording);
    assertEquals(Status.VALID, after.status(), after.toString());
    assertEquals(build(recording), after.index());
  }

  /**
   * A recording still being written (it ends in async-profiler's placeholder chunk): its partial
   * index is stored and answers while the unfinished chunk grows, is offered for extension when a
   * chunk finishes, and the extension is stored.
   */
  @Test
  void aPartialIndexOfARecordingBeingWrittenIsStoredAndExtended() throws Exception {
    byte[] original = Files.readAllBytes(recording);
    int first = (int) ByteBuffer.wrap(original).getLong(8);
    Files.write(recording, concat(original, placeholder(0)));
    RecordingIndex live = build(recording);
    assertTrue(live.isPartial());
    assertTrue(store.save(recording, live));
    assertEquals(Status.VALID, store.lookup(recording).status());

    Files.write(recording, concat(original, placeholder(4096)));
    RecordingIndexStore.Lookup growing = store.lookup(recording);
    assertEquals(Status.VALID, growing.status(), growing.toString());
    assertEquals(live, growing.index());

    Files.write(recording, concat(original, Arrays.copyOf(original, first), placeholder(10)));
    RecordingIndexStore.Lookup grown = store.lookup(recording);
    assertEquals(Status.EXTENDABLE, grown.status(), grown.toString());
    IndexCommands.BuildOutcome outcome = IndexCommands.build(recording, false, store);
    assertTrue(outcome.ok(), outcome.toString());
    assertTrue(outcome.index().isPartial());
    assertEquals(3, outcome.index().chunks().size());
    assertEquals(Status.VALID, store.lookup(recording).status());
  }

  private static byte[] concat(byte[]... parts) {
    int n = 0;
    for (byte[] part : parts) {
      n += part.length;
    }
    byte[] out = new byte[n];
    int at = 0;
    for (byte[] part : parts) {
      System.arraycopy(part, 0, out, at, part.length);
      at += part.length;
    }
    return out;
  }

  /** async-profiler's placeholder chunk (v4.1 {@code writeHeader}) and {@code payload} bytes. */
  private static byte[] placeholder(int payload) {
    byte[] chunk = new byte[68 + payload];
    ByteBuffer h = ByteBuffer.wrap(chunk);
    h.put(new byte[] {'F', 'L', 'R', 0});
    h.putShort(4, (short) 2);
    h.putLong(8, 1024L * 1024 * 1024);
    h.putLong(32, 1_700_000_000_000_000_000L);
    h.putLong(48, 1L);
    h.putLong(56, 1_000_000_000L);
    h.putInt(64, 1);
    return chunk;
  }

  @Test
  void aTruncatedRecordingIsStale() throws Exception {
    RecordingIndex index = saved();
    byte[] original = Files.readAllBytes(recording);
    Files.write(recording, Arrays.copyOf(original, (int) index.chunks().get(0).size()));
    Files.setLastModifiedTime(recording, mtime);
    assertMiss(Status.STALE, "truncated recording");
    assertCountsAreTheScans();
  }

  /** Same size, same modification time, other chunk headers: the digest tells. */
  @Test
  void aSameSizeRewriteWithOtherHeadersIsStale() throws Exception {
    RecordingIndex index = saved();
    byte[] bytes = Files.readAllBytes(recording);
    bytes[(int) index.chunks().get(1).offset() + 55] ^= 0x01; // the second chunk's start ticks
    Files.write(recording, bytes);
    Files.setLastModifiedTime(recording, mtime);
    RecordingIndexStore.Lookup lookup = store.lookup(recording);
    assertEquals(Status.STALE, lookup.status());
    assertEquals("chunk headers differ", lookup.detail());
    assertCountsAreTheScans();
  }

  @Test
  void aChangedModificationTimeIsStale() throws Exception {
    saved();
    Files.setLastModifiedTime(recording, FileTime.fromMillis(mtime.toMillis() + 1));
    assertMiss(Status.STALE, "touched recording");
    assertCountsAreTheScans();
  }

  @Test
  void anIndexOfAnotherBuildIsStale() throws Exception {
    RecordingIndex index = build(recording);
    RecordingIndex other =
        new RecordingIndex(
            index.recordingSize(),
            index.mtimeMillis(),
            index.chunkHeaderDigest(),
            "jafar-parser 0.0.1",
            index.chunks());
    writeRaw(bytes(other));
    RecordingIndexStore.Lookup lookup = store.lookup(recording);
    assertEquals(Status.STALE, lookup.status());
    assertTrue(lookup.detail().contains("built by jafar-parser 0.0.1"), lookup.detail());
    assertCountsAreTheScans();
  }

  @Test
  void anotherFormatVersionIsCorrupt() throws Exception {
    byte[] bytes = bytes(build(recording));
    writeRaw(withCrc(patchInt(bytes, 4, RecordingIndex.FORMAT_VERSION + 1)));
    assertMiss(Status.CORRUPT, "format version");
    assertCountsAreTheScans();
  }

  @Test
  void aFlippedByteIsCorrupt() throws Exception {
    byte[] bytes = bytes(build(recording));
    bytes[bytes.length / 2] ^= 0x01;
    writeRaw(bytes);
    assertMiss(Status.CORRUPT, "flipped byte");
    assertCountsAreTheScans();
  }

  @Test
  void aTruncatedIndexIsCorrupt() throws Exception {
    byte[] bytes = bytes(build(recording));
    writeRaw(Arrays.copyOf(bytes, bytes.length - 7));
    assertMiss(Status.CORRUPT, "truncated index");
    assertCountsAreTheScans();
  }

  /** Counts larger than the chunk can hold, with a valid checksum and identity: refused. */
  @Test
  void oversizedCountsAreCorrupt() throws Exception {
    RecordingIndex index = build(recording);
    writeRaw(bytes(withCounts(index, index.chunks().get(0).size())));
    assertMiss(Status.CORRUPT, "oversized counts");
    assertCountsAreTheScans();
  }

  /**
   * A lie that fits: every count doubled, still within what the chunks could hold, checksummed and
   * with the recording's identity. The store cannot tell; this is why only the user's own,
   * not-world-writable directory is read (section 11). Pinned so the limit stays visible.
   */
  @Test
  void aPlausibleLieInATrustedFileIsBelieved() throws Exception {
    RecordingIndex index = build(recording);
    RecordingIndex doubled = withCounts(index, 2);
    writeRaw(bytes(doubled));
    RecordingIndexStore.Lookup lookup = store.lookup(recording);
    assertEquals(Status.VALID, lookup.status(), lookup.toString());
    assertEquals(2 * index.count("jdk.GCHeapSummary"), lookup.index().count("jdk.GCHeapSummary"));
  }

  @Test
  void aDirectoryOthersCanWriteIsNotTrusted() throws Exception {
    assumePosix();
    saved();
    Files.setPosixFilePermissions(
        dir.resolve("cache"), PosixFilePermissions.fromString("rwxrwxrwx"));
    assertMiss(Status.UNTRUSTED, "world-writable directory");
    assertFalse(store.save(recording, build(recording)), "nor written into");
    assertCountsAreTheScans();
  }

  @Test
  void aFileOthersCanWriteIsNotTrusted() throws Exception {
    assumePosix();
    saved();
    Files.setPosixFilePermissions(
        store.indexFile(recording), PosixFilePermissions.fromString("rw-rw-rw-"));
    assertMiss(Status.UNTRUSTED, "world-writable file");
    assertCountsAreTheScans();
  }

  @Test
  void aSymbolicLinkInPlaceOfTheIndexIsNotTrusted() throws Exception {
    assumePosix();
    RecordingIndex index = saved();
    Path elsewhere = dir.resolve("elsewhere.jfri");
    Files.move(store.indexFile(recording), elsewhere);
    Files.createSymbolicLink(store.indexFile(recording), elsewhere);
    assertMiss(Status.ABSENT, "a link is not a regular file here");
    assertTrue(index.describes(RecordingIndex.fingerprint(recording)));
  }

  /** A sidecar beside the recording is never read by default, however well it is formed. */
  @Test
  void aSidecarBesideTheRecordingIsNotReadByDefault() throws Exception {
    RecordingIndex index = build(recording);
    Path sidecar = RecordingIndexStore.writeSidecar(recording, index);
    assertEquals(recording.resolveSibling("tck-copy.jfr.jfri"), sidecar);
    assertMiss(Status.ABSENT, "only the cache directory is looked in");
    // only when named
    RecordingIndexStore.Lookup named = RecordingIndexStore.readSidecar(sidecar, recording);
    assertEquals(Status.VALID, named.status(), named.toString());
    assertEquals(index, named.index());
    assertCountsAreTheScans();
  }

  private RecordingIndexStore withSidecars() {
    return new RecordingIndexStore(dir.resolve("cache"), true, true);
  }

  /** With {@code jafar.index.sidecar=true} a valid sidecar answers, and the lookup says it did. */
  @Test
  void withTheSettingAValidSidecarAnswersAndSaysSo() throws Exception {
    RecordingIndex index = build(recording);
    Path sidecar = RecordingIndexStore.writeSidecar(recording, index);
    RecordingIndexStore.Lookup lookup = withSidecars().lookup(recording);
    assertEquals(Status.VALID, lookup.status(), lookup.toString());
    assertEquals(RecordingIndexStore.Source.SIDECAR, lookup.source());
    assertEquals(sidecar, lookup.file());
    assertEquals("sidecar " + sidecar, lookup.origin());
    assertEquals(index, lookup.index());
    assertFalse(Files.exists(store.indexFile(recording)), "reading a sidecar writes no cache");
  }

  @Test
  void theCacheAnswersBeforeASidecar() throws Exception {
    saved();
    RecordingIndexStore.writeSidecar(recording, build(recording));
    RecordingIndexStore.Lookup lookup = withSidecars().lookup(recording);
    assertEquals(Status.VALID, lookup.status());
    assertEquals(RecordingIndexStore.Source.CACHE, lookup.source());
    assertTrue(lookup.origin().startsWith("cache "), lookup.origin());
  }

  /** A sidecar passes the same identity checks as a cached index: stale or broken, it misses. */
  @Test
  void aStaleOrBrokenSidecarIsAMiss() throws Exception {
    RecordingIndex index = build(recording);
    Path sidecar = RecordingIndexStore.writeSidecar(recording, index);
    Files.setLastModifiedTime(recording, FileTime.fromMillis(mtime.toMillis() + 5));
    assertEquals(Status.STALE, withSidecars().lookupSidecar(recording).status());
    assertEquals(Status.ABSENT, withSidecars().lookup(recording).status(), "the cache's outcome");
    Files.setLastModifiedTime(recording, mtime);
    assertEquals(Status.VALID, withSidecars().lookupSidecar(recording).status());
    byte[] bytes = Files.readAllBytes(sidecar);
    bytes[bytes.length / 2] ^= 1;
    Files.write(sidecar, bytes);
    assertEquals(Status.CORRUPT, withSidecars().lookupSidecar(recording).status());
    assertTrue(withSidecars().find(recording).isEmpty());
  }

  /**
   * The trust rule: a sidecar is believed only as far as the recording is. One that others may
   * write while the recording is not, or a link, is not read; one the recording's own writers alone
   * can write is.
   */
  @Test
  void aSidecarOthersMayWriteIsNotTrusted() throws Exception {
    assumePosix();
    Path sidecar = RecordingIndexStore.writeSidecar(recording, build(recording));
    Files.setPosixFilePermissions(recording, PosixFilePermissions.fromString("rw-r--r--"));
    Files.setPosixFilePermissions(sidecar, PosixFilePermissions.fromString("rw-rw-rw-"));
    RecordingIndexStore.Lookup lookup = withSidecars().lookupSidecar(recording);
    assertEquals(Status.UNTRUSTED, lookup.status(), lookup.toString());
    assertTrue(lookup.detail().contains("writable by everyone"), lookup.detail());
    Files.setPosixFilePermissions(sidecar, PosixFilePermissions.fromString("rw-rw-r--"));
    assertEquals(Status.UNTRUSTED, withSidecars().lookupSidecar(recording).status(), "group");
    // the recording is as writable: the sidecar gives nobody new power
    Files.setPosixFilePermissions(recording, PosixFilePermissions.fromString("rw-rw-r--"));
    assertEquals(Status.VALID, withSidecars().lookupSidecar(recording).status());
    Files.setPosixFilePermissions(sidecar, PosixFilePermissions.fromString("rw-r--r--"));
    assertEquals(Status.VALID, withSidecars().lookupSidecar(recording).status());
    // a link in its place
    Path elsewhere = dir.resolve("elsewhere.jfri");
    Files.move(sidecar, elsewhere);
    Files.createSymbolicLink(sidecar, elsewhere);
    assertEquals(Status.UNTRUSTED, withSidecars().lookupSidecar(recording).status(), "a link");
  }

  /**
   * On a file system without POSIX permissions (NTFS, for one) who may write a sidecar cannot be
   * told, so it is not believed; the cache index is unaffected.
   */
  @Test
  void aSidecarWithoutPosixPermissionsIsNotTrusted() throws Exception {
    Path sidecar = RecordingIndexStore.writeSidecar(recording, build(recording));
    String distrust = RecordingIndexStore.distrustSidecar(sidecar, recording, null);
    assertNotNull(distrust);
    assertTrue(distrust.contains("without POSIX permissions"), distrust);
  }

  /** A sidecar owned by someone who owns neither the recording nor runs the shell is not read. */
  @Test
  void aSidecarOfAnotherOwnerIsNotTrusted() throws Exception {
    assumePosix();
    Path sidecar = RecordingIndexStore.writeSidecar(recording, build(recording));
    try {
      Files.setOwner(
          sidecar,
          sidecar.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName("nobody"));
    } catch (IOException | UnsupportedOperationException notRoot) {
      assumeTrue(false, "changing a file's owner needs root: " + notRoot);
    }
    RecordingIndexStore.Lookup lookup = withSidecars().lookupSidecar(recording);
    assertEquals(Status.UNTRUSTED, lookup.status(), lookup.toString());
    assertTrue(lookup.detail().contains("belongs to nobody"), lookup.detail());
  }

  /**
   * What the setting means: a sidecar that passes the checks is believed, whatever it claims — so
   * it is off by default, and a lying sidecar changes nothing until the user turns it on. With it
   * on, the answer comes from the sidecar, and the lookup names it.
   */
  @Test
  void aLyingSidecarIsIgnoredUnlessTheUserOptsIn() throws Exception {
    RecordingIndex index = build(recording);
    RecordingIndex lie = doubled(index);
    try (OutputStream out = Files.newOutputStream(RecordingIndexStore.sidecarFile(recording))) {
      lie.write(out);
    }
    String sidecarBefore = System.getProperty(RecordingIndexStore.SIDECAR_PROPERTY);
    try {
      System.clearProperty(RecordingIndexStore.SIDECAR_PROPERTY);
      assertFalse(RecordingIndexStore.defaultStore().readsSidecars(), "off by default");
      assertCountsAreTheScans();
      System.setProperty(RecordingIndexStore.SIDECAR_PROPERTY, "true");
      Files.deleteIfExists(store.indexFile(recording)); // the scan above stored a cache index
      RecordingIndexStore.Lookup lookup = withSidecars().lookup(recording);
      assertEquals(RecordingIndexStore.Source.SIDECAR, lookup.source(), lookup.toString());
      assertEquals(lie, lookup.index(), "believed: the user opted in");
    } finally {
      restore(RecordingIndexStore.SIDECAR_PROPERTY, sidecarBefore);
    }
  }

  private static RecordingIndex doubled(RecordingIndex index) {
    List<ChunkStats> chunks = new ArrayList<>();
    for (ChunkStats c : index.chunks()) {
      int n = c.typeCount();
      String[] names = new String[n];
      long[] counts = new long[n];
      long[] mins = new long[n];
      long[] maxs = new long[n];
      long[] bytes = new long[n];
      for (int i = 0; i < n; i++) {
        names[i] = c.typeName(i);
        counts[i] = c.count(i) + 1;
        mins[i] = c.minStartTime(i);
        maxs[i] = c.maxStartTime(i);
        bytes[i] = c.bytes(i);
      }
      chunks.add(
          new ChunkStats(
              c.order(),
              c.offset(),
              c.size(),
              c.startNanos(),
              c.durationNanos(),
              c.startTicks(),
              c.frequency(),
              names,
              counts,
              mins,
              maxs,
              bytes));
    }
    return new RecordingIndex(
        index.recordingSize(),
        index.mtimeMillis(),
        index.chunkHeaderDigest(),
        index.builder(),
        chunks);
  }

  @Test
  void anIndexThatDoesNotDescribeTheFileIsNotSaved() throws Exception {
    RecordingIndex index = build(recording);
    Files.setLastModifiedTime(recording, FileTime.fromMillis(mtime.toMillis() + 5));
    assertFalse(store.save(recording, index));
    assertFalse(Files.exists(store.indexFile(recording)));
    assertThrows(IOException.class, () -> RecordingIndexStore.writeSidecar(recording, index));
  }

  @Test
  void anUnfinishedRecordingIsNeverIndexed() throws Exception {
    RecordingIndex index = build(recording);
    byte[] bytes = Files.readAllBytes(recording);
    // zero the second chunk's duration (header bytes 40-47): an unfinished chunk
    ByteBuffer.wrap(bytes).putLong((int) index.chunks().get(1).offset() + 40, 0L);
    Files.write(recording, bytes);
    assertFalse(RecordingIndex.fingerprint(recording).isComplete());
    assertFalse(store.save(recording, index));
    assertMiss(Status.ABSENT, "nothing was written");
  }

  @Test
  void anUnwritableCacheDirectoryIsAMissNotAnError() throws Exception {
    Path file = dir.resolve("a-file");
    Files.writeString(file, "x");
    RecordingIndexStore broken = new RecordingIndexStore(file.resolve("cache"), true);
    assertFalse(broken.save(recording, build(recording)));
    assertEquals(Status.ABSENT, broken.lookup(recording).status());
  }

  /** Concurrent writers and readers: a reader sees a whole index or none, never part of one. */
  @Test
  void concurrentWritersAndReadersNeverSeeAPartialFile() throws Exception {
    RecordingIndex index = build(recording);
    int threads = 8;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CyclicBarrier start = new CyclicBarrier(threads);
    try {
      List<Future<Status>> results = new ArrayList<>();
      for (int t = 0; t < threads; t++) {
        boolean writer = t % 2 == 0;
        results.add(
            pool.submit(
                () -> {
                  start.await();
                  Status last = null;
                  for (int i = 0; i < 20; i++) {
                    if (writer) {
                      assertTrue(store.save(recording, index));
                    } else {
                      last = store.lookup(recording).status();
                      assertTrue(
                          last == Status.VALID || last == Status.ABSENT, "reader saw " + last);
                    }
                  }
                  return last;
                }));
      }
      for (Future<Status> f : results) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }
    assertEquals(Status.VALID, store.lookup(recording).status());
    try (var files = Files.list(dir.resolve("cache"))) {
      assertEquals(1, files.count(), "temporary files are cleaned up");
    }
  }

  /**
   * The rest of test 4: whatever the stored file holds, the counts JfrPath gives are the scan's.
   * With the default store pointed at this test's cache, a miss scans (and rebuilds the index); the
   * reference is the same call with indexes off.
   */
  private void assertCountsAreTheScans() throws Exception {
    String dirBefore = System.getProperty(RecordingIndexStore.DIR_PROPERTY);
    String enabledBefore = System.getProperty(RecordingIndexStore.ENABLED_PROPERTY);
    try (JFRSession session = new JFRSession(recording, ParsingContext.create())) {
      System.setProperty(RecordingIndexStore.DIR_PROPERTY, store.directory().toString());
      JfrPathEvaluator evaluator = new JfrPathEvaluator();
      System.setProperty(RecordingIndexStore.ENABLED_PROPERTY, "false");
      Map<String, Long> scan = new TreeMap<>(evaluator.countAllEventTypes(session));
      long scanOne = count(evaluator, session, "events/jdk.GCHeapSummary | count()");
      System.setProperty(RecordingIndexStore.ENABLED_PROPERTY, "true");
      assertEquals(scanOne, count(evaluator, session, "events/jdk.GCHeapSummary | count()"));
      assertEquals(scan, new TreeMap<>(evaluator.countAllEventTypes(session)));
    } finally {
      restore(RecordingIndexStore.DIR_PROPERTY, dirBefore);
      restore(RecordingIndexStore.ENABLED_PROPERTY, enabledBefore);
    }
  }

  private static long count(JfrPathEvaluator evaluator, JFRSession session, String query)
      throws Exception {
    Object n = evaluator.evaluate(session, JfrPathParser.parse(query)).get(0).get("count");
    return ((Number) n).longValue();
  }

  // ---- helpers ----

  private void writeRaw(byte[] bytes) throws IOException {
    Path file = store.indexFile(recording);
    Files.createDirectories(file.getParent());
    Files.write(file, bytes);
  }

  private static byte[] bytes(RecordingIndex index) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    index.write(out);
    return out.toByteArray();
  }

  private static byte[] patchInt(byte[] bytes, int at, int value) {
    byte[] copy = bytes.clone();
    ByteBuffer.wrap(copy).putInt(at, value);
    return copy;
  }

  private static byte[] withCrc(byte[] bytes) {
    CRC32 crc = new CRC32();
    crc.update(bytes, 0, bytes.length - 4);
    ByteBuffer.wrap(bytes).putInt(bytes.length - 4, (int) crc.getValue());
    return bytes;
  }

  /** {@code index} with every count multiplied by {@code factor} (byte totals scaled to match). */
  static RecordingIndex withCounts(RecordingIndex index, long factor) {
    List<ChunkStats> chunks = new ArrayList<>();
    for (ChunkStats c : index.chunks()) {
      int n = c.typeCount();
      String[] names = new String[n];
      long[] counts = new long[n];
      long[] mins = new long[n];
      long[] maxs = new long[n];
      long[] bytes = new long[n];
      for (int i = 0; i < n; i++) {
        names[i] = c.typeName(i);
        counts[i] = c.count(i) * factor;
        mins[i] = c.minStartTime(i);
        maxs[i] = c.maxStartTime(i);
        bytes[i] = Math.max(c.bytes(i), counts[i] * 2);
      }
      chunks.add(
          new ChunkStats(
              c.order(),
              c.offset(),
              c.size(),
              c.startNanos(),
              c.durationNanos(),
              c.startTicks(),
              c.frequency(),
              names,
              counts,
              mins,
              maxs,
              bytes));
    }
    return new RecordingIndex(
        index.recordingSize(),
        index.mtimeMillis(),
        index.chunkHeaderDigest(),
        index.builder(),
        chunks);
  }

  private void assumePosix() throws IOException {
    assumeTrue(
        Files.getFileStore(dir).supportsFileAttributeView("posix"), "POSIX permissions only");
  }

  private static void restore(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }
}
