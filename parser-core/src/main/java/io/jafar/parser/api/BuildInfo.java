package io.jafar.parser.api;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

/**
 * The Jafar build this parser came from, read from the resource the build writes ({@code
 * parser-core/build.gradle}, task {@code generateBuildInfo}): what {@link
 * RecordingIndex#currentBuilder()} returns.
 */
final class BuildInfo {
  /** The resource, next to this class. */
  static final String RESOURCE = "jafar-parser-build.properties";

  /** {@code jafar-parser <version>[+<commit>]}, or {@code jafar-parser unknown}. */
  static final String BUILDER = load();

  private BuildInfo() {}

  private static String load() {
    String version = null;
    String commit = null;
    try (InputStream in = BuildInfo.class.getResourceAsStream(RESOURCE)) {
      if (in != null) {
        Properties properties = new Properties();
        properties.load(in);
        version = properties.getProperty("version");
        commit = properties.getProperty("commit");
      }
    } catch (IOException e) {
      // Treated like a missing resource: an unknown build. An index then still has to match this
      // exact string, so a build without the resource only ever reads indexes it wrote itself.
    }
    StringBuilder builder = new StringBuilder("jafar-parser ");
    builder.append(version == null || version.trim().isEmpty() ? "unknown" : version.trim());
    if (commit != null && !commit.trim().isEmpty()) {
      builder.append('+').append(commit.trim());
    }
    return builder.toString();
  }
}
