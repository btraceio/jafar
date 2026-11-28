package io.jafar.shell.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.shell.core.llm.LlmBackend;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Command-level behaviour with a fake host.
 *
 * <p>These cover the degraded paths a user actually hits — no module, no credentials, feature
 * disabled — which are the ones most likely to be wrong and least likely to be noticed.
 *
 * <p>{@code llm-core} <em>is</em> on this module's test runtime classpath, so the real Anthropic
 * backend is discoverable here. Every test therefore pins {@code llm.backend} to an id that does
 * not exist, so no test can ever reach a real backend — without that, running the suite on a
 * machine with {@code ANTHROPIC_API_KEY} set would issue live, billable API calls.
 */
class LlmCommandsTest {

  private static final class FakeHost implements LlmCommands.Host {
    final List<String> output = new ArrayList<>();
    final List<String> errors = new ArrayList<>();
    final Map<String, String> settings = new HashMap<>();
    final List<String> queriesRun = new ArrayList<>();
    String moduleId = "jfr";
    List<String> types = List.of("jdk.ExecutionSample", "jdk.FileRead");

    FakeHost() {
      // Never resolve a real backend from a unit test. See the class comment.
      settings.put("llm.backend", "test-nonexistent");
    }

    @Override
    public void println(String line) {
      output.add(line);
    }

    @Override
    public void error(String line) {
      output.add(line);
      errors.add(line);
    }

    @Override
    public Optional<String> currentModuleId() {
      return Optional.ofNullable(moduleId);
    }

    @Override
    public List<String> availableTypes() {
      return types;
    }

    @Override
    public List<Map<String, Object>> runQuery(String query) {
      queriesRun.add(query);
      return List.of(Map.of("count", 42));
    }

    @Override
    public void renderRows(List<Map<String, Object>> rows) {
      output.add("[rows: " + rows.size() + "]");
    }

    @Override
    public String setting(String name) {
      return settings.get(name);
    }

    String text() {
      return String.join("\n", output);
    }
  }

  /**
   * A command that did not do what it was asked reports its headline through {@code Host.error},
   * which the shells count, so a failing {@code ask}/{@code as-query}/{@code explain} line fails a
   * script. The advice after the headline stays ordinary output.
   */
  @Test
  void failuresReportTheirHeadlineAsAnError() {
    FakeHost usage = new FakeHost();
    new LlmCommands(usage).asQuery("   ");
    assertEquals(List.of("Usage: as-query [--dry-run] <question>"), usage.errors);

    FakeHost noBackend = new FakeHost();
    new LlmCommands(noBackend).asQuery("why slow?");
    assertEquals(List.of("No LLM backend is installed."), noBackend.errors, noBackend.text());
    assertTrue(noBackend.text().contains("plugin catalog"), noBackend.text());

    FakeHost askNoBackend = new FakeHost();
    new LlmCommands(askNoBackend).analyze("why slow?");
    assertEquals(1, askNoBackend.errors.size(), askNoBackend.text());

    FakeHost askUsage = new FakeHost();
    new LlmCommands(askUsage).analyze("");
    assertEquals(1, askUsage.errors.size(), askUsage.text());
    assertTrue(askUsage.errors.get(0).startsWith("Usage: ask"), askUsage.text());

    FakeHost nothingToExplain = new FakeHost();
    new LlmCommands(nothingToExplain).explain("");
    assertEquals(1, nothingToExplain.errors.size(), nothingToExplain.text());

    FakeHost unknown = new FakeHost();
    new LlmCommands(unknown).llm(List.of("frobnicate"));
    assertEquals(List.of("Unknown: llm frobnicate"), unknown.errors);
  }

  @Test
  void statusIsNotAFailure() {
    FakeHost host = new FakeHost();
    new LlmCommands(host).llm(List.of());
    assertTrue(host.text().contains("Configuration"), host.text());
    assertTrue(host.errors.isEmpty(), String.join("\n", host.errors));
  }

  @Test
  void asQueryWithoutAQuestionShowsUsage() {
    FakeHost host = new FakeHost();
    new LlmCommands(host).asQuery("   ");
    assertTrue(host.text().contains("Usage: as-query [--dry-run] <question>"));
    assertTrue(host.queriesRun.isEmpty());
  }

  @Test
  void asQueryReportsWhenDisabledRatherThanFailingObscurely() {
    FakeHost host = new FakeHost();
    host.settings.put("llm.enabled", "false");
    new LlmCommands(host).asQuery("why slow?");
    assertTrue(host.text().contains("disabled"));
    assertTrue(host.text().contains("set llm.enabled = true"));
    assertTrue(host.queriesRun.isEmpty(), "nothing may run when the feature is off");
  }

  @Test
  void asQueryWithoutBackendsInstalledReportsTheInstallRemedy() {
    FakeHost host = new FakeHost();
    new LlmCommands(host).asQuery("why slow?");
    String text = host.text();
    assertTrue(text.contains("No LLM backend is installed."), text);
    assertTrue(text.contains("plugin catalog"), text);
    assertTrue(host.queriesRun.isEmpty());
  }

  @Test
  void offlineTheRemedyDoesNotPointAtTheCatalog() {
    String saved = System.getProperty(io.jafar.shell.plugin.NetworkPolicy.PROPERTY);
    System.setProperty(io.jafar.shell.plugin.NetworkPolicy.PROPERTY, "true");
    try {
      FakeHost host = new FakeHost();
      new LlmCommands(host).asQuery("why slow?");
      String text = host.text();
      assertTrue(text.contains("No LLM backend is installed."), text);
      assertTrue(text.contains("Offline mode does not install them"), text);
      assertTrue(text.contains("--install-plugin <jar>"), text);
      assertFalse(text.contains("on first explicit use"), text);
    } finally {
      if (saved == null) {
        System.clearProperty(io.jafar.shell.plugin.NetworkPolicy.PROPERTY);
      } else {
        System.setProperty(io.jafar.shell.plugin.NetworkPolicy.PROPERTY, saved);
      }
    }
  }

  @Test
  void theShellArtifactBundlesNoLlmBackends() {
    // The release jar slimmed: NO LLM backend ships with the shell — the Anthropic and the
    // OpenAI-compatible ones install from the plugin catalog on first explicit use. If a backend
    // sneaks back into the shell classpath, discovery re-lists it here and the jar grows back.
    List<io.jafar.shell.core.llm.LlmBackend> backends =
        io.jafar.shell.core.llm.LlmBackend.discover();
    assertTrue(
        backends.isEmpty(),
        "the shell must not bundle LLM backends (they install from the plugin catalog): "
            + backends.stream().map(io.jafar.shell.core.llm.LlmBackend::id).toList());
  }

  @Test
  void explainWithoutAPriorResultSaysSo() {
    FakeHost host = new FakeHost();
    new LlmCommands(host).explain();
    assertTrue(host.text().contains("Nothing to explain yet"));
  }

  @Test
  void statusWithNoBackendsInstalledSaysHowToInstall() {
    FakeHost host = new FakeHost();
    new LlmCommands(host).status();
    String text = host.text();
    assertTrue(text.contains("Configuration"));
    assertTrue(text.contains("none installed"), text);
    assertTrue(text.contains("set llm.backend"), text);
  }

  @Test
  void offlineStatusDoesNotPointAtTheCatalog() {
    String saved = System.getProperty(io.jafar.shell.plugin.NetworkPolicy.PROPERTY);
    System.setProperty(io.jafar.shell.plugin.NetworkPolicy.PROPERTY, "true");
    try {
      FakeHost host = new FakeHost();
      new LlmCommands(host).status();
      String text = host.text();
      assertTrue(text.contains("none installed"), text);
      assertTrue(text.contains("--install-plugin <jar>"), text);
      assertFalse(text.contains("installs from the plugin catalog on first use"), text);
    } finally {
      if (saved == null) {
        System.clearProperty(io.jafar.shell.plugin.NetworkPolicy.PROPERTY);
      } else {
        System.setProperty(io.jafar.shell.plugin.NetworkPolicy.PROPERTY, saved);
      }
    }
  }

  @Test
  void statusShowsRedactionOffProminently() {
    FakeHost host = new FakeHost();
    host.settings.put("llm.redact", "false");
    new LlmCommands(host).status();
    assertTrue(host.text().contains("OFF"));
  }

  @TempDir Path tempDir;

  @Test
  void statusReportsTheFailedToLoadSectionForABrokenProviderJar() throws Exception {
    // A fixture jar whose service file names a provider class that cannot initialize — the shape
    // of a broken installed plugin jar. Installed as a local override jar the same way
    // StartupLogTest does it, so the test does not care whether the plugin system was already
    // initialized by an earlier test in this JVM (test order is not guaranteed).
    Path jar = tempDir.resolve("broken-llm-provider.jar");
    try (JarOutputStream out = new JarOutputStream(new FileOutputStream(jar.toFile()))) {
      out.putNextEntry(new ZipEntry("META-INF/services/" + LlmBackend.class.getName()));
      out.write((BrokenPluginLlmBackend.class.getName() + "\n").getBytes(StandardCharsets.UTF_8));
      out.closeEntry();
    }
    System.setProperty("jfr.shell.backend.jars", jar.toAbsolutePath().toString());
    try {
      io.jafar.shell.plugin.PluginManager
          .reinitialize(); // rebuild the plugin loader with the override
      FakeHost host = new FakeHost();
      new LlmCommands(host).status();
      String text = host.text();
      assertTrue(text.contains("Failed to load"), text);
      assertTrue(text.contains(BrokenPluginLlmBackend.class.getName()), text);
    } finally {
      System.clearProperty("jfr.shell.backend.jars");
      io.jafar.shell.plugin.PluginManager.reinitialize(); // drop the override for later tests
    }
  }

  @Test
  void theOldLlmDryRunStillWorksAsAnAlias() {
    // `llm dry-run` is kept working but no longer advertised, so anyone who learned it from an
    // early draft is not left with a broken command. It points at the new form.
    FakeHost host = new FakeHost();
    new LlmCommands(host).llm(List.of("dry-run"));
    assertTrue(host.text().contains("Usage: as-query --dry-run <question>"), host.text());
  }

  @Test
  void unknownSubcommandIsReported() {
    FakeHost host = new FakeHost();
    new LlmCommands(host).llm(List.of("frobnicate"));
    assertTrue(host.text().contains("Unknown: llm frobnicate"));
  }

  @Test
  void bareLlmDefaultsToStatus() {
    FakeHost host = new FakeHost();
    new LlmCommands(host).llm(List.of());
    assertTrue(host.text().contains("Configuration"));
  }

  @Test
  void noteResultEnablesExplain() {
    FakeHost host = new FakeHost();
    LlmCommands commands = new LlmCommands(host);
    commands.noteResult("events/jdk.FileRead | count()", List.of(Map.of("count", 1)));
    commands.explain();
    // It cannot explain without a resolvable backend, but it must get past the guard.
    assertFalse(host.text().contains("Nothing to explain yet"));
  }

  @Test
  void helpTextNamesTheCommandsAndTheAuthModes() {
    String help = LlmCommands.helpText();
    assertTrue(help.contains("ask [--dry-run] <q>"), help);
    assertTrue(help.contains("--dry-run"), help);
    // Provider-neutral: naming one vendor's environment variable here would go stale the moment a
    // second backend shipped, which is exactly what happened. 'llm status' is the live answer.
    assertTrue(help.contains("llm status"), help);
    assertTrue(help.contains("llm.backend"), help);
    assertTrue(help.contains("llm.base-url"), help);
    assertFalse(help.contains("%s"), "the template placeholder was never formatted: " + help);
  }

  // ── --dry-run as a flag ────────────────────────────────────────────────────

  @Test
  void askStripsTheDryRunFlagFromTheQuestion() {
    FakeHost host = new FakeHost();
    new LlmCommands(host).asQuery("--dry-run which threads used the most CPU?");

    // The backend is unreachable in tests, so the interesting assertion is that the flag never
    // reached the question: if it had, the shell would ask the model about "--dry-run".
    String all = String.join("\n", host.output);
    assertFalse(all.contains("--dry-run which threads"), all);
    assertTrue(host.queriesRun.isEmpty(), "a dry run must not run a query");
  }

  @Test
  void theFlagIsRecognisedAfterTheQuestionToo() {
    FakeHost host = new FakeHost();
    new LlmCommands(host).asQuery("which threads used the most CPU? --dry-run");

    // Someone typing the flag at the end means it, and treating it as part of the question would
    // send the very request they were trying not to send.
    assertTrue(host.queriesRun.isEmpty(), "a dry run must not run a query");
  }

  @Test
  void askWithOnlyTheFlagShowsUsage() {
    FakeHost host = new FakeHost();
    new LlmCommands(host).asQuery("--dry-run");

    String all = String.join("\n", host.output);
    assertTrue(all.contains("Usage: as-query [--dry-run] <question>"), all);
  }

  @Test
  void explainDryRunNeedsSomethingToExplain() {
    FakeHost host = new FakeHost();
    new LlmCommands(host).explain("--dry-run");

    String all = String.join("\n", host.output);
    assertTrue(all.contains("Nothing to explain yet"), all);
  }

  @Test
  void plainExplainStillWorks() {
    FakeHost host = new FakeHost();
    new LlmCommands(host).explain("");

    String all = String.join("\n", host.output);
    assertTrue(all.contains("Nothing to explain yet"), all);
  }

  @Test
  void helpTextDocumentsTheFlagAndNotTheOldSubcommand() {
    String help = LlmCommands.helpText();
    assertTrue(help.contains("ask [--dry-run]"), help);
    assertTrue(help.contains("explain [--dry-run]"), help);
    assertFalse(help.contains("llm dry-run"), "the old form should not be advertised: " + help);
  }
}
