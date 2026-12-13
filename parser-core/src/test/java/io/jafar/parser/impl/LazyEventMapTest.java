package io.jafar.parser.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import org.junit.jupiter.api.Test;

/** The array-backed event map must behave as the {@link HashMap} it replaces, minus mutation. */
class LazyEventMapTest {
  private static final String[] KEYS = {"startTime", "eventThread", "missing", "state"};

  private static LazyEventMap map() {
    return new LazyEventMap(KEYS, new Object[] {42L, "main", null, "RUNNABLE"});
  }

  private static Map<String, Object> reference() {
    Map<String, Object> m = new HashMap<>();
    m.put("startTime", 42L);
    m.put("eventThread", "main");
    m.put("missing", null);
    m.put("state", "RUNNABLE");
    return m;
  }

  @Test
  void findsAKeyThatIsEqualButNotTheSameObject() {
    String computed = new StringBuilder("event").append("Thread").toString();
    assertEquals("main", map().get(computed));
    assertTrue(map().containsKey(computed));
  }

  @Test
  void tellsANullValueFromAnAbsentKey() {
    LazyEventMap m = map();
    assertNull(m.get("missing"));
    assertTrue(m.containsKey("missing"));
    assertNull(m.get("absent"));
    assertFalse(m.containsKey("absent"));
    assertNull(m.get(null));
    assertFalse(m.containsKey(null));
    assertNull(m.get(42));
    assertEquals("fallback", m.getOrDefault("absent", "fallback"));
  }

  @Test
  void equalsTheHashMapWithTheSameContentsInBothDirections() {
    assertEquals(reference(), map());
    assertEquals(map(), reference());
    assertEquals(reference().hashCode(), map().hashCode());
    assertEquals(4, map().size());
    assertFalse(map().isEmpty());
  }

  @Test
  void iteratesEveryFieldOnceInDeclarationOrder() {
    Map<String, Object> seen = new LinkedHashMap<>();
    for (Map.Entry<String, Object> e : map().entrySet()) {
      assertFalse(seen.containsKey(e.getKey()), e.getKey());
      seen.put(e.getKey(), e.getValue());
    }
    assertEquals(Arrays.asList(KEYS), new ArrayList<>(seen.keySet()));
    assertEquals(reference(), seen);

    List<String> viaForEach = new ArrayList<>();
    map().forEach((k, v) -> viaForEach.add(k + "=" + v));
    assertEquals(
        Arrays.asList("startTime=42", "eventThread=main", "missing=null", "state=RUNNABLE"),
        viaForEach);

    assertEquals(Arrays.asList(KEYS), new ArrayList<>(map().keySet()));
    assertEquals(Arrays.asList(42L, "main", null, "RUNNABLE"), new ArrayList<>(map().values()));
    assertEquals(4, map().entrySet().size());
  }

  @Test
  void iteratingPastTheEndFails() {
    Iterator<Map.Entry<String, Object>> it = map().entrySet().iterator();
    for (int i = 0; i < KEYS.length; i++) {
      assertTrue(it.hasNext());
      it.next();
    }
    assertFalse(it.hasNext());
    assertThrows(NoSuchElementException.class, it::next);
  }

  /** A second map of the same type shares the names; neither may change what the other shows. */
  @Test
  void rejectsEveryModification() {
    LazyEventMap m = map();
    assertThrows(UnsupportedOperationException.class, () -> m.put("state", "x"));
    assertThrows(UnsupportedOperationException.class, () -> m.remove("state"));
    assertThrows(UnsupportedOperationException.class, m::clear);
    assertThrows(
        UnsupportedOperationException.class, () -> m.entrySet().iterator().next().setValue("x"));
    Iterator<Map.Entry<String, Object>> it = m.entrySet().iterator();
    it.next();
    assertThrows(UnsupportedOperationException.class, it::remove);
    assertThrows(UnsupportedOperationException.class, () -> m.values().remove("main"));
    assertThrows(UnsupportedOperationException.class, () -> m.keySet().remove("state"));
    assertEquals(reference(), m);
    assertEquals(
        Arrays.asList("startTime", "eventThread", "missing", "state"), Arrays.asList(KEYS));
  }

  @Test
  void anEmptyMapIsEmpty() {
    LazyEventMap m = new LazyEventMap(new String[0], new Object[0]);
    assertTrue(m.isEmpty());
    assertFalse(m.entrySet().iterator().hasNext());
    assertNull(m.get("anything"));
    assertEquals(new HashMap<String, Object>(), m);
  }
}
