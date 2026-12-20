package io.jafar.shell.exploratory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runs entries in a shell jar, the way a user's script runs: {@code java -jar <shell> script -
 * --continue-on-error}, with the entries on standard input. One JVM runs a whole batch.
 *
 * <p>Each entry is preceded by {@code echo @@EXP <n>}, so standard output splits into one answer
 * per entry. Errors are not read from where they are printed: standard error is buffered apart from
 * standard output. They are read from the summary both shells end a failed script with, {@code Line
 * <n>: <message>}, which names the script line that failed.
 */
final class ShellScript {
  private static final String MARK = "@@EXP ";
  private static final Pattern FAILED_LINE = Pattern.compile("^Line (\\d+): (.*)$");

  /** The two shells, by the system property that names each one's jar. */
  enum Shell {
    JFR_SHELL("jfr.shell.jar"),
    JAFAR_SHELL("jafar.shell.jar");

    final String jarProperty;

    Shell(String jarProperty) {
      this.jarProperty = jarProperty;
    }
  }

  /** What one entry printed, and the error the shell reported for it ({@code null} if none). */
  record Outcome(String output, String error) {
    boolean failed() {
      return error != null;
    }

    @Override
    public String toString() {
      return failed() ? "error: " + error : output;
    }
  }

  private static final Pattern WRITTEN_FILE = Pattern.compile("file://(/\\S+)");

  private ShellScript() {}

  /**
   * The output with each {@code file://} path the shell wrote replaced by a digest of the file: the
   * file's name is random (a flame graph's is), what it holds is the answer.
   */
  static String withFileDigests(String output) {
    Matcher m = WRITTEN_FILE.matcher(output);
    StringBuilder sb = new StringBuilder();
    while (m.find()) {
      String digest;
      try {
        byte[] bytes = Files.readAllBytes(Path.of(m.group(1)));
        digest =
            java.util.HexFormat.of()
                .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes))
                .substring(0, 16);
      } catch (Exception e) {
        digest = "unreadable";
      }
      m.appendReplacement(sb, Matcher.quoteReplacement("<file sha256:" + digest + ">"));
    }
    m.appendTail(sb);
    return sb.toString();
  }

  /**
   * Runs {@code entries} against {@code recording}; an entry is one or more script lines. Returns
   * one outcome per entry, in order.
   */
  static List<Outcome> run(Shell shell, Path recording, List<List<String>> entries, Path work)
      throws Exception {
    List<String> script = new ArrayList<>();
    script.add("open " + recording);
    List<Integer> owners = new ArrayList<>(); // script line (1-based) - 1 -> entry index
    owners.add(-1); // line 1: open
    for (int i = 0; i < entries.size(); i++) {
      script.add("echo " + MARK + i);
      owners.add(-1);
      for (String line : entries.get(i)) {
        script.add(line);
        owners.add(i);
      }
    }
    script.add("echo " + MARK + "END");
    owners.add(-1);

    Path dir = Files.createTempDirectory(work, shell.name().toLowerCase());
    Path in = dir.resolve("script.jfrs");
    Path out = dir.resolve("stdout.txt");
    Path err = dir.resolve("stderr.txt");
    Files.write(in, script, StandardCharsets.UTF_8);
    Path tmp = Files.createDirectories(dir.resolve("tmp"));
    List<String> command =
        List.of(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-Duser.home=" + dir.resolve("home"), // no installed plugins, settings or history
            "-Djava.io.tmpdir=" + tmp, // flame graphs and other files the shell writes stay here
            "-Djfr.shell.registry.remote=false",
            "-Djfr.shell.backend.jars=" + System.getProperty("jfr.shell.jafar.backend.jar"),
            "-jar",
            System.getProperty(shell.jarProperty),
            "script",
            "-",
            "--continue-on-error");
    ProcessBuilder builder =
        new ProcessBuilder(command)
            .redirectInput(in.toFile())
            .redirectOutput(out.toFile())
            .redirectError(err.toFile());
    builder.environment().remove("JFR_SHELL_VERBOSE");
    builder.environment().remove("JFRSHELL_BACKEND");
    Process process = builder.start();
    if (!process.waitFor(10, TimeUnit.MINUTES)) {
      process.destroyForcibly();
      throw new AssertionError(shell + " did not finish within 10 minutes; script: " + in);
    }

    List<String> stdout = Files.readAllLines(out, StandardCharsets.UTF_8);
    String[] outputs = new String[entries.size()];
    int current = -1;
    StringBuilder text = new StringBuilder();
    boolean ended = false;
    for (String line : stdout) {
      if (line.startsWith(MARK)) {
        if (current >= 0) {
          outputs[current] = text.toString().strip();
        }
        text.setLength(0);
        String id = line.substring(MARK.length()).strip();
        if (id.equals("END")) {
          ended = true;
          break;
        }
        current = Integer.parseInt(id);
      } else if (current >= 0) {
        text.append(line).append('\n');
      }
    }
    if (!ended) {
      throw new AssertionError(
          shell
              + " stopped before the end of the script (exit "
              + process.exitValue()
              + "); see "
              + out
              + " and "
              + err);
    }

    String[] errors = new String[entries.size()];
    List<String> stderr = Files.readAllLines(err, StandardCharsets.UTF_8);
    int summary = stderr.indexOf("Script completed with errors:");
    if (summary >= 0) {
      Integer entry = null;
      StringBuilder message = new StringBuilder();
      for (String line : stderr.subList(summary + 1, stderr.size())) {
        Matcher m = FAILED_LINE.matcher(line);
        if (m.matches()) {
          int scriptLine = Integer.parseInt(m.group(1));
          int index = scriptLine - 1 < owners.size() ? owners.get(scriptLine - 1) : -1;
          if (index < 0) {
            throw new AssertionError(shell + " failed on script line " + line + "; see " + in);
          }
          entry = index;
          message.setLength(0);
          message.append(m.group(2));
        } else if (entry != null && line.startsWith("  Command:")) {
          errors[entry] = errors[entry] == null ? message.toString() : errors[entry];
          entry = null;
        } else if (entry != null) {
          message.append('\n').append(line);
        }
      }
    }

    List<Outcome> outcomes = new ArrayList<>();
    for (int i = 0; i < entries.size(); i++) {
      outcomes.add(new Outcome(withFileDigests(outputs[i] == null ? "" : outputs[i]), errors[i]));
    }
    return outcomes;
  }
}
