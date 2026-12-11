package io.jafar.shell;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.parser.api.ParsingContext;
import io.jafar.shell.cli.CommandDispatcher;
import io.jafar.shell.core.SessionManager;
import io.jafar.shell.index.RecordingIndexStore;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

/**
 * {@code jfr-shell index [--sidecar] <recording>} and {@code jfr-shell index status <recording>},
 * and the interactive {@code index} command: what each prints, its exit code, and that what it
 * reports is what the store holds. Each test runs on a copy of {@code tck-test.jfr} with the store
 * in a temporary directory.
 */
class IndexCommandTest {
  private static final Path TCK =
      Path.of("..", "jfr-shell-tck", "src", "main", "resources", "tck-test.jfr")
          .toAbsolutePath()
          .normalize();

  @TempDir Path dir;
  private Path recording;
  private final Map<String, String> saved = new HashMap<>();

  @BeforeEach
  void setUp() throws Exception {
    recording = dir.resolve("rec").resolve("indexed.jfr");
    Files.createDirectories(recording.getParent());
    Files.copy(TCK, recording);
    for (String key :
        new String[] {
          RecordingIndexStore.DIR_PROPERTY,
          RecordingIndexStore.ENABLED_PROPERTY,
          RecordingIndexStore.SIDECAR_PROPERTY
        }) {
      saved.put(key, System.getProperty(key));
      System.clearProperty(key);
    }
    System.setProperty(RecordingIndexStore.DIR_PROPERTY, dir.resolve("cache").toString());
  }

  @AfterEach
  void restore() {
    saved.forEach(
        (k, v) -> {
          if (v == null) {
            System.clearProperty(k);
          } else {
            System.setProperty(k, v);
          }
        });
  }

  private record Run(int rc, String out, String err) {}

  private static Run run(String... args) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    PrintStream origOut = System.out;
    PrintStream origErr = System.err;
    System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
    System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
    int rc;
    try {
      rc = new CommandLine(new Main()).execute(args);
    } finally {
      System.setOut(origOut);
      System.setErr(origErr);
    }
    return new Run(rc, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
  }

  private Path cacheFile() {
    return RecordingIndexStore.defaultStore().indexFile(recording);
  }

  @Test
  void statusBeforeAndAfterBuildingTheIndex() {
    Run before = run("index", "status", recording.toString());
    assertEquals(0, before.rc(), before.err());
    assertTrue(before.out().contains("Status:     ABSENT"), before.out());
    assertTrue(before.out().contains("Answers:    none: queries read the recording"), before.out());
    assertTrue(before.out().contains("[not read: -Djafar.index.sidecar is off]"), before.out());

    Run build = run("index", recording.toString());
    assertEquals(0, build.rc(), build.err());
    assertTrue(build.out().contains("built in"), build.out());
    assertTrue(build.out().contains("stored in cache " + cacheFile()), build.out());
    assertTrue(build.out().contains("2 chunks, "), build.out());
    assertEquals(
        RecordingIndexStore.Status.VALID,
        RecordingIndexStore.defaultStore().lookup(recording).status(),
        "the command stored what it reported");

    Run after = run("index", "status", recording.toString());
    assertEquals(0, after.rc(), after.err());
    assertTrue(after.out().contains("Status:     VALID"), after.out());
    assertTrue(after.out().contains("Answers:    cache " + cacheFile()), after.out());
    assertTrue(after.out().contains("Builder:    "), after.out());
    assertTrue(after.out().contains("Contents:   2 chunks, "), after.out());

    Run again = run("index", recording.toString());
    assertEquals(0, again.rc(), again.err());
    assertTrue(again.out().contains("up to date in cache " + cacheFile()), again.out());
  }

  @Test
  void aStaleIndexIsRebuilt() throws Exception {
    assertEquals(0, run("index", recording.toString()).rc());
    Files.setLastModifiedTime(
        recording,
        java.nio.file.attribute.FileTime.fromMillis(
            Files.getLastModifiedTime(recording).toMillis() + 5000));
    Run status = run("index", "status", recording.toString());
    assertTrue(status.out().contains("Status:     STALE"), status.out());
    Run rebuilt = run("index", recording.toString());
    assertEquals(0, rebuilt.rc(), rebuilt.err());
    assertTrue(rebuilt.out().contains("(before: STALE, recording modified at"), rebuilt.out());
  }

  /** The sidecar is written on request and read only with the setting, and status says which. */
  @Test
  void aSidecarIsWrittenOnRequestAndReadOnlyWithTheSetting() throws Exception {
    Run build = run("index", "--sidecar", recording.toString());
    assertEquals(0, build.rc(), build.err());
    Path sidecar = RecordingIndexStore.sidecarFile(recording).toAbsolutePath();
    assertTrue(Files.isRegularFile(sidecar));
    assertTrue(build.out().contains("Sidecar written: " + sidecar), build.out());

    Files.delete(cacheFile());
    Run off = run("index", "status", recording.toString());
    assertTrue(off.out().contains("Answers:    none"), off.out());
    assertTrue(off.out().contains("Sidecar:    " + sidecar + ": VALID"), off.out());

    System.setProperty(RecordingIndexStore.SIDECAR_PROPERTY, "true");
    Run on = run("index", "status", recording.toString());
    assertTrue(on.out().contains("Answers:    sidecar " + sidecar), on.out());
    assertFalse(on.out().contains("[not read"), on.out());
    // the index command builds the cache's own index, it does not copy the sidecar
    Run rebuilt = run("index", recording.toString());
    assertTrue(rebuilt.out().contains("built in"), rebuilt.out());
  }

  @Test
  void indexesTurnedOffIsAFailure() {
    System.setProperty(RecordingIndexStore.ENABLED_PROPERTY, "false");
    Run r = run("index", recording.toString());
    assertEquals(1, r.rc());
    assertTrue(r.err().contains("not stored: DISABLED"), r.err());
    assertFalse(Files.exists(cacheFile()));
    Run status = run("index", "status", recording.toString());
    assertEquals(0, status.rc());
    assertTrue(status.out().contains("Status:     DISABLED"), status.out());
  }

  @Test
  void usageErrorsExitWithTwo() {
    for (String[] args :
        new String[][] {
          {"index"},
          {"index", "status"},
          {"index", "status", recording.toString(), "extra"},
          {"index", "--no-such-option", recording.toString()},
          {"index", recording.toString(), "status", recording.toString()},
          {"-b", "jafar", "index", recording.toString()}
        }) {
      Run r = run(args);
      assertEquals(Main.USAGE_ERROR, r.rc(), String.join(" ", args) + "\n" + r.err());
      assertTrue(r.err().toLowerCase(Locale.ROOT).contains("usage"), r.err());
    }
  }

  @Test
  void aMissingRecordingExitsWithOne() {
    String missing = dir.resolve("missing.jfr").toString();
    for (String[] args : new String[][] {{"index", missing}, {"index", "status", missing}}) {
      Run r = run(args);
      assertEquals(1, r.rc(), String.join(" ", args));
      assertTrue(r.err().contains("JFR file not found: " + missing), r.err());
    }
  }

  /** The interactive command, on the current session's recording (both shells dispatch here). */
  @Test
  void theInteractiveCommand() throws Exception {
    StringBuilder out = new StringBuilder();
    StringBuilder err = new StringBuilder();
    SessionManager<io.jafar.shell.core.Session> sessions =
        new SessionManager<>(
            (p, c) -> new JFRSession(p, (ParsingContext) c), ParsingContext.create());
    CommandDispatcher dispatcher =
        new CommandDispatcher(
            sessions,
            new CommandDispatcher.IO() {
              @Override
              public void println(String s) {
                out.append(s).append('\n');
              }

              @Override
              public void printf(String fmt, Object... args) {
                out.append(String.format(Locale.ROOT, fmt, args));
              }

              @Override
              public void error(String s) {
                err.append(s).append('\n');
              }
            },
            current -> {});
    dispatcher.open(recording, null);
    assertTrue(dispatcher.dispatch("index"));
    assertTrue(out.toString().contains("stored in cache " + cacheFile()), out + "\n" + err);
    out.setLength(0);
    assertTrue(dispatcher.dispatch("index status"));
    assertTrue(out.toString().contains("Answers:    cache " + cacheFile()), out.toString());
    assertEquals("", err.toString());
    assertTrue(dispatcher.dispatch("index bogus"));
    assertTrue(err.toString().contains("Usage: index [--sidecar] | index status"), err.toString());
    out.setLength(0);
    assertTrue(dispatcher.dispatch("help index"));
    assertTrue(out.toString().contains("--sidecar"), out.toString());
  }
}
