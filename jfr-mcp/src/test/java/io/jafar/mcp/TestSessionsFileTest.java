package io.jafar.mcp;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * The test JVM's MCP session file is this module's own, per test task (jfr-mcp/build.gradle): never
 * {@code java.io.tmpdir}, which other checkouts testing at the same time share, and never the
 * user's state directory, where {@code SessionPersistenceStore} writes without the property.
 */
class TestSessionsFileTest {

  @Test
  void theSessionFileIsInThisModulesBuildDirectory() {
    String property = System.getProperty("jafar.mcp.sessions.file");
    assertNotNull(property, "jafar.mcp.sessions.file is not set for the test JVM");
    Path file = Path.of(property).toAbsolutePath().normalize();
    Path build = Path.of("build").toAbsolutePath().normalize(); // the test JVM runs in jfr-mcp/
    assertTrue(
        file.startsWith(build.resolve("tmp")),
        "the session file " + file + " is not under " + build.resolve("tmp"));
    Path tmp = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize();
    assertTrue(
        !file.getParent().equals(tmp),
        "the session file " + file + " is directly in java.io.tmpdir");
  }
}
