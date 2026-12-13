package io.jafar.otlp.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.jafar.otlp.api.OtlpProfile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * What {@link OtlpReader} refuses: a file that is not a well-formed {@code ProfilesData} message.
 * Each case names what the previous reader ({@link ReferenceOtlpReader}) did with the same bytes,
 * so the difference between the two stays a decision and not an accident.
 */
class OtlpReaderStrictnessTest {

  /**
   * A file cut short is refused wherever it is cut, except between two top-level fields, where what
   * is left is a complete, shorter message. The boundaries are found here by walking the top-level
   * tags, not by the reader.
   */
  @Test
  void aFileCutShortIsRefusedUnlessCutBetweenTopLevelFields() throws IOException {
    Path real = Path.of(System.getProperty("jafar.otlp.real"));
    List<Path> files;
    try (Stream<Path> listed = Files.list(real)) {
      files =
          listed
              .filter(p -> p.toString().endsWith(".otlp") && !p.endsWith("ap41-cpu.otlp"))
              .sorted()
              .toList();
    }
    assertEquals(8, files.size(), "readable real OTLP fixtures in " + real);

    int refused = 0;
    int read = 0;
    for (Path file : files) {
      byte[] whole = Files.readAllBytes(file);
      Set<Integer> boundaries = topLevelBoundaries(whole);
      for (int cut = 0; cut <= whole.length; cut++) {
        byte[] prefix = Arrays.copyOf(whole, cut);
        String at = file.getFileName() + " cut at " + cut + " of " + whole.length;
        if (boundaries.contains(cut)) {
          assertEquals(ReferenceOtlpReader.parse(prefix), OtlpReader.parse(prefix), at);
          read++;
        } else {
          try {
            OtlpReader.parse(prefix);
            fail("read as a complete file: " + at);
          } catch (IOException expected) {
            refused++;
          }
        }
      }
    }
    // Each file is ProfilesData{resource_profiles, dictionary}: cuts at 0, between the two, and
    // at the end read; every other cut is refused.
    assertEquals(3 * files.size(), read, "cuts that leave a complete message");
    assertTrue(refused > 80_000, "cuts refused: " + refused);
  }

  /** The offsets at which a top-level field of a well-formed message ends, and 0. */
  private static Set<Integer> topLevelBoundaries(byte[] message) {
    Set<Integer> boundaries = new HashSet<>();
    int pos = 0;
    boundaries.add(0);
    while (pos < message.length) {
      assertEquals(2, message[pos] & 7, "top-level fields are length-delimited");
      pos++;
      int len = 0;
      int shift = 0;
      byte b;
      do {
        b = message[pos++];
        len |= (b & 0x7F) << shift;
        shift += 7;
      } while (b < 0);
      pos += len;
      boundaries.add(pos);
    }
    assertEquals(message.length, pos);
    return boundaries;
  }

  @Test
  void aFieldLongerThanItsMessageIsRefused() throws IOException {
    // dictionary (3 bytes) { string_table: 5 bytes "abcde" }: the string runs 3 bytes past it.
    byte[] input = hex("12 03 2a 05 61 62 63 64 65");
    assertEquals(List.of("abcde"), ReferenceOtlpReader.parse(input).dictionary().stringTable());
    assertRefused(
        input, "field of 5 bytes at offset 4 extends past the end of its message at offset 5");
  }

  @Test
  void aStringLongerThanTheFileIsRefusedWithAnIoException() {
    // dictionary (2 bytes) { string_table: 5 bytes, none of them in the file }
    byte[] input = hex("12 02 2a 05");
    assertThrows(StringIndexOutOfBoundsException.class, () -> ReferenceOtlpReader.parse(input));
    assertRefused(
        input, "field of 5 bytes at offset 4 extends past the end of its message at offset 4");
  }

  @Test
  void aSkippedFieldLongerThanTheFileIsRefused() throws IOException {
    // An unknown field 3 of 10 bytes with 1 byte left: skipping it used to end the file quietly.
    byte[] input = hex("1a 0a 01");
    assertEquals(0, ReferenceOtlpReader.parse(input).profiles().size());
    assertRefused(
        input, "field of 10 bytes at offset 2 extends past the end of its message at offset 3");
  }

  @Test
  void aLengthThatOverflowsTheCursorIsRefusedWithAnIoException() {
    // dictionary of 2^31-1 bytes
    byte[] input = hex("12 ff ff ff ff 07");
    assertThrows(ArrayIndexOutOfBoundsException.class, () -> ReferenceOtlpReader.parse(input));
    assertRefused(
        input,
        "field of 2147483647 bytes at offset 6 extends past the end of its message at offset 6");
  }

  @Test
  void aPackedFixed64FieldThatIsNotWholeElementsIsRefused() throws IOException {
    // sample { timestamps_unix_nano: 12 bytes }, then three unknown top-level varint fields: the
    // second timestamp used to take its last 4 bytes from what follows the sample.
    byte[] input =
        hex(
            "0a 14 12 12 12 10 12 0e 2a 0c"
                + " 01 00 00 00 00 00 00 00 02 00 00 00"
                + " 18 01 18 01 18 01");
    OtlpProfile.Sample lenient =
        ReferenceOtlpReader.parse(input).profiles().get(0).samples().get(0);
    assertEquals(List.of(1L, 0x0118_0118_0000_0002L), lenient.timestampsUnixNano());
    assertRefused(input, "field ends at offset 26, past the end of its message at offset 22");
  }

  @Test
  void aPackedVarintThatCrossesTheEndOfItsFieldIsRefused() throws IOException {
    // sample { values: 1 byte, 0x80 }, a varint that goes on into the next top-level field.
    byte[] input = hex("0a 09 12 07 12 05 12 03 22 01 80 08 01");
    OtlpProfile.Sample lenient =
        ReferenceOtlpReader.parse(input).profiles().get(0).samples().get(0);
    assertEquals(List.of(1024L), lenient.values());
    assertRefused(input, "field ends at offset 12, past the end of its message at offset 11");
  }

  @Test
  void aVarintFieldThatCrossesTheEndOfItsMessageIsRefused() throws IOException {
    // sample (1 byte) { stack_index: tag only }: its value used to be the byte after the sample,
    // 0x18, which is also the tag of the top-level field that follows.
    byte[] input = hex("0a 07 12 05 12 03 12 01 08 18 01");
    OtlpProfile.Sample lenient =
        ReferenceOtlpReader.parse(input).profiles().get(0).samples().get(0);
    assertEquals(0x18, lenient.stackIndex());
    assertRefused(input, "field ends at offset 10, past the end of its message at offset 9");
  }

  private static void assertRefused(byte[] input, String message) {
    IOException e = assertThrows(IOException.class, () -> OtlpReader.parse(input));
    assertEquals("Malformed protobuf: " + message, e.getMessage());
  }

  private static byte[] hex(String spaced) {
    return HexFormat.of().parseHex(spaced.replace(" ", ""));
  }
}
