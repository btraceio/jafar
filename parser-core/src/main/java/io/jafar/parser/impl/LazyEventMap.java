package io.jafar.parser.impl;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;

/**
 * An unmodifiable event map over two parallel arrays: field names and field values, in metadata
 * order.
 *
 * <p>Generated untyped deserializers return it for events and nested structures. The names array is
 * one constant per generated class, shared by every map of that type, so an event costs this object
 * and one values array instead of a {@code HashMap}, its table and a node per field.
 *
 * <p>{@link #get(Object)} is a linear search, which is cheaper than hashing for the field counts of
 * JFR types. Iteration walks the arrays; no hash table is built. Like every {@link AbstractMap}
 * that does not override {@code put}, the map rejects modification with {@link
 * UnsupportedOperationException}.
 */
public final class LazyEventMap extends AbstractMap<String, Object> {
  // Reference to the ArrayPool to extract arrays on demand
  private final LazyMapValueBuilder.ArrayPool pool;
  private final int size;

  // Cached arrays (created on first access)
  private String[] keys;
  private Object[] values;

  public LazyEventMap(LazyMapValueBuilder.ArrayPool pool, int size) {
    this.pool = pool;
    this.size = size;
  }

  /**
   * Creates a map over arrays owned by the caller, without copying them. Used by generated untyped
   * deserializers, which pass a per-class constant {@code keys} array shared by every map they
   * return and a fresh {@code values} array per event.
   *
   * <p>Neither array may be modified afterwards. This map never writes to them: materialization and
   * {@link #keySet()} iteration copy.
   *
   * @param keys field names; may be shared between instances
   * @param values field values, same order and length as {@code keys}
   */
  public LazyEventMap(String[] keys, Object[] values) {
    if (keys.length != values.length) {
      throw new IllegalArgumentException(keys.length + " keys, " + values.length + " values");
    }
    this.pool = null;
    this.size = values.length;
    this.keys = keys;
    this.values = values;
  }

  private void ensureArrays() {
    if (keys == null) {
      keys = pool.getKeys();
      values = pool.getValues();
    }
  }

  @Override
  public Object get(Object key) {
    int i = indexOf(key);
    return i < 0 ? null : values[i];
  }

  @Override
  public boolean containsKey(Object key) {
    return indexOf(key) >= 0;
  }

  /**
   * Linear search: the maps are small, and the keys of a generated deserializer are interned
   * constants, so a caller's literal usually matches by identity.
   */
  private int indexOf(Object key) {
    ensureArrays();
    String[] k = keys;
    int n = size;
    for (int i = 0; i < n; i++) {
      if (k[i] == key) {
        return i;
      }
    }
    if (key != null) {
      for (int i = 0; i < n; i++) {
        if (key.equals(k[i])) {
          return i;
        }
      }
    }
    return -1;
  }

  @Override
  public int size() {
    return size;
  }

  @Override
  public boolean isEmpty() {
    return size == 0;
  }

  /**
   * A view over the arrays, in field order. No hash table is built; iterating creates one entry
   * object per field.
   */
  @Override
  public Set<Entry<String, Object>> entrySet() {
    ensureArrays();
    return new AbstractSet<Entry<String, Object>>() {
      @Override
      public Iterator<Entry<String, Object>> iterator() {
        return new Iterator<Entry<String, Object>>() {
          private int next;

          @Override
          public boolean hasNext() {
            return next < size;
          }

          @Override
          public Entry<String, Object> next() {
            if (next >= size) {
              throw new NoSuchElementException();
            }
            int i = next++;
            return new SimpleImmutableEntry<>(keys[i], values[i]);
          }
        };
      }

      @Override
      public int size() {
        return size;
      }
    };
  }

  @Override
  public void forEach(BiConsumer<? super String, ? super Object> action) {
    Objects.requireNonNull(action);
    ensureArrays();
    for (int i = 0; i < size; i++) {
      action.accept(keys[i], values[i]);
    }
  }

  @Override
  public Set<String> keySet() {
    ensureArrays();
    return new AbstractSet<String>() {
      @Override
      public Iterator<String> iterator() {
        return Arrays.asList(Arrays.copyOf(keys, size)).iterator();
      }

      @Override
      public int size() {
        return size;
      }

      @Override
      public boolean contains(Object o) {
        return containsKey(o);
      }
    };
  }

  @Override
  public Collection<Object> values() {
    ensureArrays();
    return Collections.unmodifiableList(Arrays.asList(values).subList(0, size));
  }
}
