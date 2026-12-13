package io.jafar.pprof.api;

import io.jafar.pprof.internal.PprofReader;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Main entry point for parsing pprof profile files.
 *
 * <p>Example usage:
 *
 * <pre>{@code
 * PprofProfile.Profile profile = PprofParser.parse(Path.of("cpu.pb.gz"));
 * profile.samples().forEach(sample -> System.out.println(sample.values()));
 * }</pre>
 */
public final class PprofParser {

  private PprofParser() {}

  /**
   * Parses a gzip-compressed pprof profile file.
   *
   * @param path path to the .pb.gz or .pprof file
   * @return parsed profile
   * @throws IOException if the file cannot be read or has invalid format
   * @throws NullPointerException if path is null
   */
  public static PprofProfile.Profile parse(Path path) throws IOException {
    Objects.requireNonNull(path, "path must not be null");
    return PprofReader.read(path);
  }

  /**
   * Parses a pprof profile held in memory, gzip-compressed or not. For a caller that already has
   * the bytes, such as a server that received the profile over the network: nothing is written to
   * or read from a file. The array is only read, and the returned profile keeps no reference to it.
   *
   * @param data the profile's bytes, the whole array
   * @return the parsed profile
   * @throws IOException if the bytes are not a pprof profile
   */
  public static PprofProfile.Profile parse(byte[] data) throws IOException {
    Objects.requireNonNull(data, "data must not be null");
    return PprofReader.read(data, 0, data.length);
  }

  /**
   * Parses a pprof profile from a stream, gzip-compressed or not, reading the stream to its end.
   * The stream is not closed. A gzip-compressed profile is inflated as it is read, so the
   * compressed bytes are never held whole.
   *
   * @param in the stream, positioned at the profile's first byte
   * @return the parsed profile
   * @throws IOException if reading fails or the bytes are not a pprof profile
   */
  public static PprofProfile.Profile parse(InputStream in) throws IOException {
    Objects.requireNonNull(in, "in must not be null");
    return PprofReader.read(in);
  }
}
