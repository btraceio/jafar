package io.jafar.otlp.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.otlp.MinimalOtlpBuilder;
import io.jafar.otlp.api.OtlpProfile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The lists of numbers {@link OtlpReader} puts in the model are its own classes over primitives,
 * not the JDK's immutable lists. A caller must not be able to tell, except by asking for the class:
 * this checks them as lists, at each of their three shapes (empty, one number, an array).
 */
class NumberListTest {

  @TempDir static Path tempDir;

  private static OtlpProfile.ProfilesData data;

  @BeforeAll
  static void parse() throws IOException {
    MinimalOtlpBuilder b = new MinimalOtlpBuilder();
    b.setSampleType(b.addString("cpu"), b.addString("count"));
    int fn = b.addFunction(b.addString("f"), b.addString("F.java"));
    int l1 = b.addLocation(fn, 1);
    int l2 = b.addLocation(fn, 2);
    int l3 = b.addLocation(fn, 3);
    int a1 = b.addAttribute(b.addString("k"), "v1");
    int a2 = b.addAttribute(b.addString("k"), "v2");
    b.addSample(b.addStack(List.of()), List.of(), List.of());
    b.addSample(b.addStack(List.of(l2)), List.of(a2), List.of(1L << 40));
    b.addSample(b.addStack(List.of(l3, l1, l2)), List.of(a1, a2), List.of(7L, -1L, 1L << 40));
    data = OtlpReader.parse(Files.readAllBytes(b.write(tempDir)));
  }

  @Test
  void numberListsBehaveAsImmutableLists() {
    List<OtlpProfile.Sample> samples = data.profiles().get(0).samples();
    List<OtlpProfile.Stack> stacks = data.dictionary().stackTable();

    check(samples.get(0).values(), List.of());
    check(samples.get(1).values(), List.of(1L << 40));
    check(samples.get(2).values(), List.of(7L, -1L, 1L << 40));
    check(samples.get(0).attributeIndices(), List.of());
    check(samples.get(1).attributeIndices(), List.of(2));
    check(samples.get(2).attributeIndices(), List.of(1, 2));
    check(stacks.get(samples.get(0).stackIndex()).locationIndices(), List.of());
    check(stacks.get(samples.get(1).stackIndex()).locationIndices(), List.of(2));
    check(stacks.get(samples.get(2).stackIndex()).locationIndices(), List.of(3, 1, 2));
  }

  private static <E> void check(List<E> actual, List<E> expected) {
    String what = expected.toString();
    assertEquals(expected, actual, what);
    assertEquals(actual, expected, what);
    assertEquals(actual, new ArrayList<>(expected), what);
    assertEquals(expected.hashCode(), actual.hashCode(), what);
    assertEquals(expected.toString(), actual.toString(), what);
    assertEquals(expected.size(), actual.size(), what);
    assertEquals(expected.isEmpty(), actual.isEmpty(), what);
    assertEquals(expected, List.copyOf(actual), what);
    assertEquals(expected, actual.stream().toList(), what);

    List<E> iterated = new ArrayList<>();
    Iterator<E> it = actual.iterator();
    while (it.hasNext()) iterated.add(it.next());
    assertEquals(expected, iterated, what);
    assertThrows(NoSuchElementException.class, it::next, what);

    List<E> visited = new ArrayList<>();
    actual.forEach(visited::add);
    assertEquals(expected, visited, what);

    for (int i = 0; i < expected.size(); i++) {
      assertEquals(expected.get(i), actual.get(i), what);
      assertEquals(i, actual.indexOf(expected.get(i)), what);
      assertTrue(actual.contains(expected.get(i)), what);
    }
    assertFalse(actual.contains("not a number"), what);
    assertFalse(actual.contains(null), what);
    assertEquals(-1, actual.indexOf(null), what);
    assertThrows(IndexOutOfBoundsException.class, () -> actual.get(expected.size()), what);
    assertThrows(IndexOutOfBoundsException.class, () -> actual.get(-1), what);
    if (expected.size() > 1) {
      assertEquals(expected.subList(1, expected.size()), actual.subList(1, actual.size()), what);
    }

    // Every mutator fails, on the empty list too and whether or not it would change anything.
    E element = expected.isEmpty() ? null : expected.get(0);
    Class<UnsupportedOperationException> refused = UnsupportedOperationException.class;
    assertThrows(refused, () -> actual.add(element), what);
    assertThrows(refused, () -> actual.add(0, element), what);
    assertThrows(refused, () -> actual.addAll(List.of()), what);
    assertThrows(refused, () -> actual.addAll(0, List.of()), what);
    assertThrows(refused, () -> actual.remove("absent"), what);
    assertThrows(refused, () -> actual.removeAll(List.of()), what);
    assertThrows(refused, () -> actual.retainAll(expected), what);
    assertThrows(refused, () -> actual.removeIf(e -> false), what);
    assertThrows(refused, () -> actual.replaceAll(e -> e), what);
    assertThrows(refused, () -> actual.sort(null), what);
    assertThrows(refused, actual::clear, what);
    if (!expected.isEmpty()) {
      assertThrows(refused, () -> actual.set(0, element), what);
      assertThrows(refused, () -> actual.remove(0), what);
      assertThrows(refused, () -> actual.remove(element), what);
      assertThrows(refused, () -> actual.subList(0, 1).clear(), what);
      Iterator<E> removing = actual.iterator();
      removing.next();
      assertThrows(refused, removing::remove, what);
      var listIterator = actual.listIterator();
      listIterator.next();
      assertThrows(refused, () -> listIterator.set(element), what);
      assertThrows(refused, () -> listIterator.add(element), what);
    }
    assertEquals(expected, actual, what + " after the refused mutations");
  }
}
