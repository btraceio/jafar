package io.jafar.shell.exploratory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import jdk.jfr.Recording;

/**
 * Writes {@code exploratory.jfr}, the recording the exploratory suite queries. It holds the event
 * types the examples in {@code doc/cli/JFRPath.md} name: file and socket reads, execution and
 * allocation samples, monitor contention and GC events, from threads named {@code worker-N}.
 *
 * <p>The file is checked in, so that every run sees the same events and a finding names the same
 * query each time. Regenerate it only when the doc starts naming an event type it lacks:
 *
 * <pre>
 * ./gradlew :jfr-shell:exploratoryTestClasses
 * java -cp jfr-shell/build/classes/java/exploratoryTest \
 *   io.jafar.shell.exploratory.RecordingGenerator \
 *   jfr-shell/src/exploratoryTest/resources/exploratory.jfr
 * </pre>
 */
public final class RecordingGenerator {
  private static final Object LOCK = new Object();
  private static final int ROUNDS = 40;

  private RecordingGenerator() {}

  public static void main(String[] args) throws Exception {
    Path out = Path.of(args.length > 0 ? args[0] : "exploratory.jfr");
    Path dir = Files.createTempDirectory("exploratory");
    for (int i = 0; i < 8; i++) {
      Files.write(dir.resolve("f" + i + ".txt"), new byte[1024 * (i + 1)]);
    }
    try (Recording recording = new Recording()) {
      recording.enable("jdk.ExecutionSample").withPeriod(Duration.ofMillis(10));
      recording.enable("jdk.FileRead").withThreshold(Duration.ZERO).withStackTrace();
      recording.enable("jdk.SocketRead").withThreshold(Duration.ZERO);
      recording.enable("jdk.JavaMonitorEnter").withThreshold(Duration.ZERO);
      recording.enable("jdk.ObjectAllocationSample").with("throttle", "100/s");
      recording.enable("jdk.GCHeapSummary");
      recording.enable("jdk.GCPhasePause");
      recording.enable("jdk.GarbageCollection");
      recording.enable("jdk.ThreadStart");
      recording.start();
      work(dir);
      recording.stop();
      recording.dump(out);
    }
    System.out.println("Wrote " + out.toAbsolutePath() + " (" + Files.size(out) + " bytes)");
  }

  private static void work(Path dir) throws Exception {
    try (ServerSocket server = new ServerSocket(0, 8, InetAddress.getLoopbackAddress())) {
      Thread echo =
          new Thread(
              () -> {
                try (Socket s = server.accept();
                    OutputStream o = s.getOutputStream()) {
                  for (int i = 0; i < 20; i++) {
                    o.write(new byte[512]);
                    o.flush();
                    Thread.sleep(5);
                  }
                } catch (Exception ignored) {
                  // the reader below fails the run if nothing arrives
                }
              },
              "echo-server");
      echo.start();
      List<Thread> workers = new ArrayList<>();
      for (int t = 0; t < 4; t++) {
        int id = t;
        Thread w = new Thread(() -> worker(dir, id), "worker-" + t);
        workers.add(w);
        w.start();
      }
      try (Socket s = new Socket(server.getInetAddress(), server.getLocalPort());
          InputStream in = s.getInputStream()) {
        byte[] buf = new byte[256];
        int total = 0;
        for (int n; (n = in.read(buf)) > 0; ) {
          total += n;
        }
        if (total == 0) {
          throw new IOException("no socket data read");
        }
      }
      for (Thread w : workers) {
        w.join();
      }
      echo.join();
      System.gc();
    }
  }

  private static void worker(Path dir, int id) {
    List<byte[]> keep = new ArrayList<>();
    long sink = 0;
    int round = 0;
    try {
      for (int r = 0; r < ROUNDS; r++) {
        Path file = dir.resolve("f" + (round++ % 8) + ".txt");
        try (InputStream in = new java.io.FileInputStream(file.toFile())) {
          sink += in.readAllBytes().length;
        }
        synchronized (LOCK) { // contended: four workers take it in turn
          for (int i = 0; i < 20_000_000; i++) {
            sink += (long) i * id;
          }
        }
        keep.add(new byte[64 * 1024]);
        if (keep.size() > 64) {
          keep.clear();
        }
      }
    } catch (IOException e) {
      throw new RuntimeException(e);
    }
    if (sink == 42) {
      System.out.println(sink); // keeps the loop from being optimized away
    }
  }
}
