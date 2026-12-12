package io.jafar.mcp;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.JsonNode;

/** Regression coverage for the real local shadow-JAR stdio progress-token path. */
@Tag("e2e")
class McpEndToEndTest {

  @Test
  @Timeout(120)
  void serverSurvivesOpenQueryDiagnoseSequence() throws Exception {
    try (McpStdioProcessHarness mcp = new McpStdioProcessHarness("diagnose-progress")) {
      JsonNode open =
          mcp.call("jfr_open", Map.of("path", findTestJfr().toString(), "alias", "tier1-jfr"));
      assertNotNull(mcp.contentJson(open).path("sessionId"));

      JsonNode query =
          mcp.call(
              "jfr_query",
              Map.of("query", "events/jdk.JVMInformation | select(jvmVersion, jvmName)"));
      assertFalse(
          mcp.contentJson(query).path("results").isMissingNode(), () -> "query payload=" + query);

      JsonNode diagnose = mcp.call("jfr_diagnose", Map.of(), 4);
      assertFalse(mcp.contentJson(diagnose).isMissingNode(), () -> "diagnose payload=" + diagnose);
      mcp.assertProgress(4);
      mcp.call("jfr_close", Map.of("sessionId", "tier1-jfr"));
      mcp.call("jfr_help", Map.of("topic", "tools"));
    }
  }

  /**
   * {@code jfr_open} with {@code index: true} through the real transport: the first open builds and
   * stores the recording's index in the server's index directory, the next finds it valid, and a
   * ranged count gives the same answer as with the index file removed.
   */
  @Test
  @Timeout(120)
  void openWithIndexBuildsThenFindsTheIndex() throws Exception {
    try (McpStdioProcessHarness mcp = new McpStdioProcessHarness("open-index")) {
      Path recording = mcp.root().resolve("indexed.jfr");
      Files.copy(findTestJfr(), recording);
      JsonNode first =
          mcp.contentJson(
              mcp.call("jfr_open", Map.of("path", recording.toString(), "index", true)));
      org.junit.jupiter.api.Assertions.assertEquals(
          "built", first.at("/index/status").asString(), first::toString);
      Path file = Path.of(first.at("/index/file").asString());
      org.junit.jupiter.api.Assertions.assertTrue(
          file.startsWith(mcp.indexDir()) && Files.isRegularFile(file), first::toString);
      org.junit.jupiter.api.Assertions.assertTrue(
          first.at("/index/chunks").asInt() > 0, first::toString);

      JsonNode second =
          mcp.contentJson(
              mcp.call(
                  "jfr_open",
                  Map.of("path", recording.toString(), "alias", "again", "index", true)));
      org.junit.jupiter.api.Assertions.assertEquals(
          "valid", second.at("/index/status").asString(), second::toString);

      JsonNode plain = mcp.contentJson(mcp.call("jfr_open", Map.of("path", recording.toString())));
      org.junit.jupiter.api.Assertions.assertTrue(
          plain.path("index").isMissingNode(), "no index work unless asked: " + plain);

      String query = "events/jdk.ExecutionSample[startTime > 0] | count()";
      long indexed =
          mcp.contentJson(mcp.call("jfr_query", Map.of("query", query, "sessionId", "again")))
              .at("/results/0/count")
              .asLong();
      Files.delete(file);
      long scanned =
          mcp.contentJson(mcp.call("jfr_query", Map.of("query", query, "sessionId", "again")))
              .at("/results/0/count")
              .asLong();
      org.junit.jupiter.api.Assertions.assertEquals(scanned, indexed);
    }
  }

  @Test
  @Timeout(120)
  void serverSurvivesUseMethodAfterOpen() throws Exception {
    try (McpStdioProcessHarness mcp = new McpStdioProcessHarness("use-progress")) {
      mcp.call("jfr_open", Map.of("path", findTestJfr().toString(), "alias", "tier1-use"));
      mcp.call("jfr_use", Map.of(), 3);
      mcp.assertProgress(3);
      mcp.call("jfr_close", Map.of("sessionId", "tier1-use"));
      mcp.call("jfr_help", Map.of("topic", "tools"));
    }
  }

  @Test
  @Timeout(120)
  void profileCompareReadsARecordingAndAPprofProfile() throws Exception {
    try (McpStdioProcessHarness mcp = new McpStdioProcessHarness("profile-compare")) {
      io.jafar.pprof.MinimalPprofBuilder b = new io.jafar.pprof.MinimalPprofBuilder();
      b.addSampleType(b.addString("cpu"), b.addString("nanoseconds"));
      b.setDurationNanos(10_000_000_000L);
      long leaf =
          b.addLocation(b.addFunction(b.addString("java/lang/String.indexOf"), b.addString("")), 1);
      b.addSample(java.util.List.of(leaf), java.util.List.of(10_000_000L), java.util.List.of());
      Path profile = b.write(mcp.root());

      mcp.call("jfr_open", Map.of("path", findTestJfr().toString(), "alias", "rec"));
      mcp.call("pprof_open", Map.of("path", profile.toString(), "alias", "prof"));
      JsonNode result =
          mcp.contentJson(
              mcp.call(
                  "profile_compare",
                  Map.of(
                      "baseline", Map.of("format", "jfr", "sessionId", "rec"),
                      "candidate", Map.of("format", "pprof", "sessionId", "prof"))));
      org.junit.jupiter.api.Assertions.assertEquals(
          "pprof", result.at("/candidate/format").asString(), result::toString);
      org.junit.jupiter.api.Assertions.assertEquals(
          "cpu/nanoseconds", result.at("/candidate/eventType").asString(), result::toString);
      org.junit.jupiter.api.Assertions.assertFalse(
          result.at("/candidate/sampleCountKnown").asBoolean(), result::toString);
      // No count column and no period: shares, but nothing judged.
      org.junit.jupiter.api.Assertions.assertTrue(
          result.at("/findings").toString().contains("regression:not-judged"), result::toString);
    }
  }

  @Test
  @Timeout(120)
  void profileCompareReadsARecordingAndItsOtlpConversion() throws Exception {
    // async-profiler 4.6: one run as JFR and as jfrconv's OTLP (otlp-shell's real fixtures).
    Path real =
        Path.of("..", "otlp-shell", "src", "test", "resources", "real")
            .toAbsolutePath()
            .normalize();
    try (McpStdioProcessHarness mcp = new McpStdioProcessHarness("profile-compare-otlp")) {
      mcp.call("jfr_open", Map.of("path", real.resolve("ap-cpu.jfr").toString(), "alias", "rec"));
      mcp.call("otlp_open", Map.of("path", real.resolve("conv-cpu.otlp").toString(), "alias", "o"));
      JsonNode result =
          mcp.contentJson(
              mcp.call(
                  "profile_compare",
                  Map.of(
                      "baseline", Map.of("format", "jfr", "sessionId", "rec"),
                      "candidate", Map.of("format", "otlp", "sessionId", "o"))));
      org.junit.jupiter.api.Assertions.assertEquals(
          "otlp", result.at("/candidate/format").asString(), result::toString);
      org.junit.jupiter.api.Assertions.assertEquals(
          216, result.at("/candidate/samples").asInt(), result::toString);
      org.junit.jupiter.api.Assertions.assertEquals(
          216, result.at("/baseline/samples").asInt(), result::toString);
      // The same run on both sides: no frame moved, so no regression finding.
      org.junit.jupiter.api.Assertions.assertFalse(
          result.at("/findings").toString().contains("regression:frame"), result::toString);
    }
  }

  static Path findTestJfr() {
    String override = System.getProperty("mcp.e2e.jfr");
    if (override != null) {
      Path supplied = Path.of(override).toAbsolutePath().normalize();
      if (!Files.exists(supplied)) {
        throw new IllegalArgumentException("JFR file from mcp.e2e.jfr not found: " + supplied);
      }
      return supplied;
    }
    Path fixture = Paths.get("../demo/src/test/resources/test-dd.jfr").normalize();
    if (!Files.exists(fixture)) {
      fixture = Paths.get("demo/src/test/resources/test-dd.jfr").normalize();
    }
    if (!Files.exists(fixture)) {
      throw new IllegalStateException("test-dd.jfr not found — ensure the demo module is present");
    }
    return fixture.toAbsolutePath();
  }
}
