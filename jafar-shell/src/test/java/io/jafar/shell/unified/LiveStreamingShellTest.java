package io.jafar.shell.unified;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.shell.core.scripting.ScriptRunner;
import io.jafar.shell.live.JmxTarget;
import io.jafar.shell.live.JvmProcess;
import io.jafar.shell.live.LiveJfrSession;
import io.jafar.shell.live.LiveStreamView;
import io.jafar.shell.live.LiveStreams;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.jline.reader.Candidate;
import org.jline.reader.impl.DefaultParser;
import org.jline.terminal.Terminal;
import org.jline.terminal.impl.DumbTerminal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Live streaming at the jafar-shell prompt: {@code connect} attaches a live session in this shell's
 * session manager and {@code tail} streams it, as in jfr-shell. The target is faked through the
 * {@link LiveStreams} seam with a session that replays a recording (no real JVM); the one-shot
 * {@code jafar-shell ps}/{@code tail} commands are routed to jfr-shell's, whose own tests cover
 * them, and were typed into the built jar (see the PR).
 */
@Timeout(120)
class LiveStreamingShellTest {

  /** Event recorded into the replayed fixture. */
  static class ProbeEvent extends jdk.jfr.Event {
    int seq;
  }

  static Path recording;

  @BeforeAll
  static void record() throws Exception {
    recording = Files.createTempFile("jafar-shell-live", ".jfr");
    try (jdk.jfr.Recording r = new jdk.jfr.Recording()) {
      r.setToDisk(true);
      r.setDestination(recording);
      r.start();
      for (int i = 0; i < 50; i++) {
        ProbeEvent e = new ProbeEvent();
        e.seq = i;
        e.commit();
      }
      r.stop();
    }
    recording.toFile().deleteOnExit();
  }

  /** A local JVM 4242 whose repository is the fixture; its live session replays it. */
  static LiveStreams fakeTarget() {
    return new LiveStreams() {
      @Override
      public List<JvmProcess> listLocalJvm() {
        return List.of(new JvmProcess(4242, "com.example.App", recording));
      }

      @Override
      public Path findRepository(int pid) throws IOException {
        if (pid == 4242) {
          return recording;
        }
        throw new IOException("No JFR event repository found for PID " + pid);
      }

      @Override
      public LiveStreamView attach(int pid, Path repository) throws IOException {
        LiveJfrSession session =
            new LiveJfrSession(pid, repository, "jfr-live", jdk.jfr.consumer.EventStream::openFile);
        session.start();
        return session;
      }

      @Override
      public LiveStreamView attachJmx(JmxTarget target, String user, char[] password)
          throws IOException {
        throw new IOException("no JMX in this test");
      }

      @Override
      public Path searchedBase() {
        return recording.getParent();
      }
    };
  }

  private static final String PROBE = "events/" + ProbeEvent.class.getName();

  private final ByteArrayOutputStream out = new ByteArrayOutputStream();
  private Terminal terminal;
  private Shell shell;

  @BeforeEach
  void setUp() throws Exception {
    terminal =
        new DumbTerminal(
            "test", "dumb", new ByteArrayInputStream(new byte[0]), out, StandardCharsets.UTF_8);
    shell = new Shell(terminal);
    shell.jfrDispatcher().setLiveStreams(fakeTarget());
  }

  @AfterEach
  void tearDown() throws Exception {
    shell.close();
  }

  @Test
  void connectListsLocalJvmsAndAttachesALiveSession() {
    String list = run("connect");
    assertTrue(list.contains("4242"), list);
    assertTrue(list.contains("com.example.App"), list);

    String connect = run("connect 4242");
    assertTrue(connect.contains("Connected to PID 4242"), connect);
    String sessions = run("sessions");
    assertTrue(sessions.contains("[jfr-live]"), sessions);
  }

  @Test
  void tailStreamsTheLiveSessionsEvents() {
    run("connect 4242");

    String tail = run("tail " + PROBE + " --limit 3");

    assertTrue(tail.contains("tail finished (limit reached): 3 events shown"), tail);
    assertEquals(3, tail.lines().filter(l -> l.contains(ProbeEvent.class.getName())).count(), tail);
  }

  @Test
  void anAggregatingTailPrintsItsResult() {
    run("connect 4242");

    String tail = run("tail \"" + PROBE + " | count()\" --limit 10");

    assertTrue(tail.contains("final result"), tail);
    assertTrue(tail.contains("| 10 "), tail);
  }

  @Test
  void aQueryAtALiveSessionIsRefusedWithTheReason() {
    run("connect 4242");

    String bare = run(PROBE + " | count()");
    String show = run("show " + PROBE);

    for (String output : List.of(bare, show)) {
      assertFalse(output.contains("Unknown command"), output);
      assertTrue(
          output.contains("Queries are not supported for a live session (use tail)"), output);
    }
  }

  @Test
  void aFileBoundCommandAtALiveSessionPointsToTail() {
    run("connect 4242");

    String metadata = run("metadata --summary");

    assertTrue(
        metadata.contains("metadata is not supported for a live session (use tail)"), metadata);
  }

  @Test
  void tailWithoutALiveSessionSaysHowToGetOne() {
    String tail = run("tail");
    assertTrue(tail.contains("No live session open"), tail);
    assertFalse(tail.contains("not supported in this shell"), tail);
  }

  @Test
  void connectAndTailAreOfferedAtThePrompt() {
    List<String> none = firstWords();
    assertTrue(none.contains("connect"), none.toString());
    assertTrue(none.contains("tail"), none.toString());

    run("open " + recording);
    List<String> jfr = firstWords();
    assertTrue(jfr.contains("connect"), jfr.toString());
    assertTrue(jfr.contains("tail"), jfr.toString());
  }

  @Test
  void aScriptsTailNeedsALimit() throws Exception {
    ByteArrayOutputStream scriptOut = new ByteArrayOutputStream();
    ByteArrayOutputStream scriptErr = new ByteArrayOutputStream();
    try (Shell scripted =
        Shell.forScript(
            new PrintStream(scriptOut, true, StandardCharsets.UTF_8),
            new PrintStream(scriptErr, true, StandardCharsets.UTF_8))) {
      scripted.jfrDispatcher().setLiveStreams(fakeTarget());

      ScriptRunner.ExecutionResult unbounded =
          scripted.runScript(
              "live.jfrs", List.of("connect 4242", "tail " + PROBE), List.of(), true);
      assertTrue(unbounded.hasErrors(), scriptErr.toString(StandardCharsets.UTF_8));
      assertTrue(
          scriptErr
              .toString(StandardCharsets.UTF_8)
              .contains("tail in script mode requires --limit"),
          scriptErr.toString(StandardCharsets.UTF_8));

      ScriptRunner.ExecutionResult bounded =
          scripted.runScript(
              "live2.jfrs", List.of("tail " + PROBE + " --limit 2"), List.of(), false);
      assertFalse(bounded.hasErrors(), scriptErr.toString(StandardCharsets.UTF_8));
      assertTrue(
          scriptOut.toString(StandardCharsets.UTF_8).contains("2 events shown"),
          scriptOut.toString(StandardCharsets.UTF_8));
    }
  }

  @Test
  void psAndTailRunAsOneShotCommands() {
    assertTrue(Main.isJfrCommandLine(new String[] {"ps"}));
    assertTrue(Main.isJfrCommandLine(new String[] {"tail", "4242", PROBE}));
    assertTrue(Main.isJfrCommandLine(new String[] {"tail", "--jmx", "host:9091"}));
  }

  private String run(String line) {
    out.reset();
    shell.handleLine(line);
    terminal.flush();
    return out.toString(StandardCharsets.UTF_8);
  }

  private List<String> firstWords() {
    List<Candidate> candidates = new ArrayList<>();
    shell.completer().complete(shell.lineReader(), new DefaultParser().parse("", 0), candidates);
    List<String> words = new ArrayList<>();
    for (Candidate c : candidates) {
      if (!words.contains(c.value())) {
        words.add(c.value());
      }
    }
    return words;
  }
}
