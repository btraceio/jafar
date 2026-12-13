package io.jafar.otlp.api;

import io.jafar.otlp.internal.OtlpReader;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Main entry point for parsing OTLP profiling signal files.
 *
 * <p>Example usage:
 *
 * <pre>{@code
 * OtlpProfile.ProfilesData data = OtlpParser.parse(Path.of("profiles.otlp"));
 * data.profiles().forEach(profile -> System.out.println(profile.samples().size()));
 * }</pre>
 */
public final class OtlpParser {

  private OtlpParser() {}

  /**
   * Parses a binary-encoded OTLP {@code ProfilesData} file.
   *
   * @param path path to the OTLP profiling signal file
   * @return parsed profiles data
   * @throws IOException if the file cannot be read or has invalid format
   * @throws NullPointerException if path is null
   */
  public static OtlpProfile.ProfilesData parse(Path path) throws IOException {
    Objects.requireNonNull(path, "path must not be null");
    return OtlpReader.read(path);
  }

  /**
   * Parses a binary-encoded OTLP {@code ProfilesData} message held in memory. For a caller that
   * already has the bytes, such as a server that received them over the network: nothing is written
   * to or read from a file. The array is only read, and the returned data keeps no reference to it.
   *
   * @param data the message's bytes, the whole array
   * @return the parsed profiles data
   * @throws IOException if the bytes are not a {@code ProfilesData} message
   */
  public static OtlpProfile.ProfilesData parse(byte[] data) throws IOException {
    Objects.requireNonNull(data, "data must not be null");
    return OtlpReader.parse(data);
  }

  /**
   * Parses a binary-encoded OTLP {@code ProfilesData} message from a stream, reading the stream to
   * its end. The stream is not closed.
   *
   * @param in the stream, positioned at the message's first byte
   * @return the parsed profiles data
   * @throws IOException if reading fails or the bytes are not a {@code ProfilesData} message
   */
  public static OtlpProfile.ProfilesData parse(InputStream in) throws IOException {
    Objects.requireNonNull(in, "in must not be null");
    return OtlpReader.parse(in.readAllBytes());
  }
}
