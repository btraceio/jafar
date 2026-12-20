package io.jafar.parser.internal_api.metadata;

import io.jafar.parser.api.ConstantPools;
import io.jafar.parser.api.HandlerFactory;
import io.jafar.parser.impl.TypedParserContext;
import io.jafar.parser.internal_api.Deserializer;
import io.jafar.parser.internal_api.DeserializerCache;
import io.jafar.parser.internal_api.DeserializerFactory;
import io.jafar.parser.internal_api.InlineValueInterner;
import io.jafar.parser.internal_api.RecordingStream;
import io.jafar.parser.internal_api.TypeSkipper;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;

/**
 * Represents a metadata class in JFR recordings.
 *
 * <p>This class extends AbstractMetadataElement to provide specific functionality for handling
 * class metadata, including fields, annotations, settings, and deserialization.
 */
public final class MetadataClass extends AbstractMetadataElement {
  /** Flag indicating whether the hash code has been computed. */
  private boolean hasHashCode = false;

  /** Cached hash code value. */
  private int hashCode;

  /** Set of primitive type names. */
  private static final Set<String> primitiveTypeNames =
      new java.util.HashSet<String>(
          java.util.Arrays.asList(
              "byte",
              "char",
              "short",
              "int",
              "long",
              "float",
              "double",
              "boolean",
              "java.lang.String"));

  /** Map of settings associated with this class. */
  private Map<String, MetadataSetting> settings = null;

  /** List of annotations associated with this class. */
  private List<MetadataAnnotation> annotations = null;

  /** List of fields defined in this class. */
  private List<MetadataField> fields = null;

  /** The super type of this class. */
  private String superType;

  /** Cached primitive type flag. */
  private Boolean isPrimitive;

  /** Cached simple type flag. */
  private Boolean isSimpleType;

  /**
   * Tick-normalization kinds by field name, computed by {@code TemporalNormalizer} on first use.
   * Held by the instance because instances are per chunk: {@link #equals} ignores annotations and
   * field names, so a table cached under it would carry one chunk's decision into another.
   */
  private volatile Map<String, Integer> temporalKinds;

  /** Raw simple type string value. */
  private String simpleTypeVal;

  /** The chunk index associated with this class. */
  private final int associatedChunk;

  /** Atomic updater for the deserializer field. */
  @SuppressWarnings("rawtypes")
  private static final AtomicReferenceFieldUpdater<MetadataClass, Deserializer>
      DESERIALIZER_UPDATER =
          AtomicReferenceFieldUpdater.newUpdater(
              MetadataClass.class, Deserializer.class, "deserializer");

  private static final AtomicReferenceFieldUpdater<MetadataClass, TypeSkipper>
      TYPE_SKIPPER_UPDATER =
          AtomicReferenceFieldUpdater.newUpdater(
              MetadataClass.class, TypeSkipper.class, "typeSkipper");

  /** The deserializer associated with this class. */
  private volatile Deserializer<?> deserializer;

  /**
   * What reading this type as an inline array element needs; {@code null} until the first such
   * read. One field, so that the types never read that way (nearly all) stay the size they were.
   * Same single-reader contract as the decoded entries of a constant pool.
   */
  private ElementReading elementReading;

  // Read and written through TYPE_SKIPPER_UPDATER, which references the field by name —
  // invisible to unused-field analysis, visible to the updater at runtime.
  @SuppressWarnings("PMD.UnusedPrivateField")
  private volatile TypeSkipper typeSkipper;

  /** The build-time generated factory associated with this class. */
  private volatile HandlerFactory<?> factory;

  @SuppressWarnings("rawtypes")
  private static final AtomicReferenceFieldUpdater<MetadataClass, HandlerFactory> FACTORY_UPDATER =
      AtomicReferenceFieldUpdater.newUpdater(MetadataClass.class, HandlerFactory.class, "factory");

  /**
   * Constructs a new MetadataClass from the recording stream and event.
   *
   * @param stream the recording stream to read from
   * @param eventr the metadata event containing subelements
   * @throws IOException if an I/O error occurs during construction
   */
  /** The string type's name in VIREL native chunks. */
  static final String VIREL_STRING = "virel.String";

  MetadataClass(RecordingStream stream, MetadataEvent eventr) throws IOException {
    super(stream, MetadataElementKind.CLASS);
    this.associatedChunk = stream.getContext().getChunkIndex();
    readSubelements(eventr);
    if (VIREL_STRING.equals(getName())
        && io.jafar.parser.internal_api.MutableMetadataLookup.isNativeChunk(stream.getContext())) {
      // VIREL native writers name their string type virel.String (the reference reader and every
      // VIREL gate treat it as the string kind). Everything here that decodes or skips a string
      // field dispatches on java.lang.String, so the native type takes that name.
      rename("java.lang.String");
    }
    if (getName() == null) {
      // Types are dispatched on by name (primitives, java.lang.String) and registered by name; a
      // class without one cannot be decoded or skipped, only tripped over later.
      throw new IOException("Metadata class without a name attribute");
    }
    long id;
    try {
      id = getId();
    } catch (NumberFormatException e) {
      // getId() parses the "id" attribute unchecked; here the attribute came from the recording.
      throw new IOException("Metadata class " + getName() + ": invalid type id");
    }
    metadataLookup.addClass(id, this);
  }

  /**
   * Handles attributes encountered during parsing.
   *
   * @param key the attribute key
   * @param value the attribute value
   */
  @Override
  protected void onAttribute(String key, String value) {
    if ("superType".equals(key)) {
      superType = value;
    } else if ("simpleType".equals(key)) {
      simpleTypeVal = value;
    }
  }

  /**
   * Binds a deserializer to this class.
   *
   * <p>This method ensures that a deserializer is available for this class, either by retrieving an
   * existing one or creating a new one.
   */
  public void bindDeserializer() {
    DESERIALIZER_UPDATER.updateAndGet(
        this,
        v -> {
          if (v != null) {
            return v;
          }
          DeserializerFactory factory = getContext().get(DeserializerFactory.class);
          if (factory == null) {
            return Deserializer.none();
          }
          DeserializerCache cache = getContext().get(DeserializerCache.class);
          if (cache == null) {
            return Deserializer.none();
          }
          // Get target class from context (may be null for untyped parsing)
          Class<?> targetClass = null;
          if (getContext() instanceof TypedParserContext) {
            targetClass = ((TypedParserContext) getContext()).getClassTargetType(getName());
          }
          if (targetClass != null && !visibleToParser(targetClass)) {
            // An interface from a loader the parser's cannot see (a plugin's, a deployment's): the
            // JVM-wide cache would hold the generated class, the interface and its loader for good.
            // Generated per metadata class instead, and dropped with the parse.
            return factory.create(MetadataClass.this);
          }
          return cache.computeIfAbsent(
              new TypedParserContext.DeserializerKey(MetadataClass.this, targetClass),
              k -> factory.create(MetadataClass.this));
        });
  }

  /**
   * Whether the parser's class loader resolves a class to that same class; computed once per class,
   * not per metadata class of every chunk.
   */
  private static final ClassValue<Boolean> VISIBLE_TO_PARSER =
      new ClassValue<Boolean>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
          try {
            return Class.forName(type.getName(), false, MetadataClass.class.getClassLoader())
                == type;
          } catch (ClassNotFoundException | LinkageError e) {
            return false;
          }
        }
      };

  private static boolean visibleToParser(Class<?> type) {
    return VISIBLE_TO_PARSER.get(type);
  }

  /**
   * Binds a build-time generated factory to this class.
   *
   * <p>If a factory is bound, it takes precedence over runtime deserializers.
   *
   * @param handlerFactory the factory to bind
   */
  public void bindFactory(HandlerFactory<?> handlerFactory) {
    FACTORY_UPDATER.set(this, handlerFactory);
  }

  /**
   * Gets the bound factory, if any.
   *
   * @return the factory, or null if none is bound
   */
  public HandlerFactory<?> getFactory() {
    return factory;
  }

  /**
   * Get the associated deserializer. Used in the generated handler classes.
   *
   * @return the associated deserializer
   */
  public Deserializer<?> getDeserializer() {
    Deserializer<?> ret = deserializer;
    if (ret == null) {
      bindDeserializer();
      ret = deserializer;
    }
    return ret == Deserializer.none() ? null : ret;
  }

  /**
   * The interner of this type's values where they are stored inline as array elements, created on
   * first use. Used by both typed handler generators.
   *
   * @return the interner, or {@code null} if values of this type are not interned
   */
  public InlineValueInterner elementInterner() {
    return elementReading().interner;
  }

  /**
   * The deserializer for an element of an inline array of this type: {@link #getDeserializer()},
   * behind {@link #elementInterner()} where there is one, so that elements with the same bytes are
   * decoded once and shared. Used in the generated handler classes.
   *
   * @return the deserializer, or {@code null} if the type has none
   */
  public Deserializer<?> getElementDeserializer() {
    ElementReading reading = elementReading();
    Deserializer<?> ret = reading.deserializer;
    if (ret == null) {
      Deserializer<?> plain = getDeserializer();
      ret =
          plain == null || reading.interner == null
              ? plain
              : new InterningDeserializer(plain, reading.interner);
      reading.deserializer = ret;
    }
    return ret;
  }

  private ElementReading elementReading() {
    ElementReading reading = elementReading;
    if (reading == null) {
      reading = new ElementReading(InlineValueInterner.forType(this));
      elementReading = reading;
    }
    return reading;
  }

  private static final class ElementReading {
    final InlineValueInterner interner;
    Deserializer<?> deserializer;

    ElementReading(InlineValueInterner interner) {
      this.interner = interner;
    }
  }

  private static final class InterningDeserializer extends Deserializer<Object> {
    private final Deserializer<?> plain;
    private final InlineValueInterner interner;

    InterningDeserializer(Deserializer<?> plain, InlineValueInterner interner) {
      this.plain = plain;
      this.interner = interner;
    }

    @Override
    public void skip(RecordingStream stream) throws Exception {
      plain.skip(stream);
    }

    @Override
    public Object deserialize(RecordingStream stream) throws Exception {
      int slot = interner.find(stream);
      if (slot >= 0) {
        return interner.valueAt(slot);
      }
      Object value = plain.deserialize(stream);
      if (slot != InlineValueInterner.NONE) {
        interner.put(slot, value);
      }
      return value;
    }
  }

  /**
   * Gets the super type of this class.
   *
   * @return the super type name, or null if none
   */
  public String getSuperType() {
    return superType;
  }

  /**
   * Checks if this class represents a primitive type.
   *
   * @return true if this is a primitive type, false otherwise
   */
  public boolean isPrimitive() {
    if (isPrimitive == null) {
      isPrimitive = primitiveTypeNames.contains(getName());
    }
    return isPrimitive;
  }

  /**
   * Checks if this class represents a simple type.
   *
   * @return true if this is a simple type, false otherwise
   */
  /**
   * Returns this class's tick-normalization kinds by field name, computing them once with {@code
   * compute}. For {@code io.jafar.parser.impl.TemporalNormalizer}; not part of the stable API.
   *
   * @param compute builds the table from this class's fields and their annotations
   * @return the table; never null
   */
  public Map<String, Integer> temporalKinds(
      java.util.function.Function<MetadataClass, Map<String, Integer>> compute) {
    Map<String, Integer> kinds = temporalKinds;
    if (kinds == null) {
      // Computing it twice under contention is harmless: the result is the same.
      kinds = compute.apply(this);
      temporalKinds = kinds;
    }
    return kinds;
  }

  public boolean isSimpleType() {
    if (isSimpleType == null) {
      isSimpleType = Boolean.parseBoolean(simpleTypeVal);
    }
    return isSimpleType;
  }

  /**
   * Handles subelements encountered during parsing.
   *
   * @param count the total count of subelements
   * @param element the subelement that was read
   */
  protected void onSubelement(int count, AbstractMetadataElement element) throws IOException {
    if (element.getKind() == MetadataElementKind.SETTING) {
      if (settings == null) {
        settings = new HashMap<>(count * 2, 0.5f);
      }
      MetadataSetting setting = (MetadataSetting) element;
      settings.put(setting.getName(), setting);
    } else if (element.getKind() == MetadataElementKind.ANNOTATION) {
      if (annotations == null) {
        annotations = new ArrayList<>(count);
      }
      annotations.add((MetadataAnnotation) element);
    } else if (element.getKind() == MetadataElementKind.FIELD) {
      if (fields == null) {
        fields = new ArrayList<>(count);
      }
      MetadataField field = (MetadataField) element;
      fields.add(field);
    } else {
      throw unexpectedSubelement(element);
    }
  }

  @Override
  public void accept(MetadataVisitor visitor) {
    visitor.visitClass(this);
    if (settings != null) {
      settings.values().forEach(s -> s.accept(visitor));
    }
    if (annotations != null) {
      annotations.forEach(a -> a.accept(visitor));
    }
    if (fields != null) {
      fields.forEach(f -> f.accept(visitor));
    }
    visitor.visitEnd(this);
  }

  /**
   * Gets the list of metadata fields for this class.
   *
   * @return an unmodifiable list of metadata fields
   */
  public List<MetadataField> getFields() {
    return Collections.unmodifiableList(fields == null ? Collections.emptyList() : fields);
  }

  /**
   * Returns class-level JFR metadata annotations declared on this metadata class.
   *
   * <p>The returned list is an unmodifiable snapshot; it may be empty if the class has no
   * annotations. Each entry provides access to the annotation type and value via {@link
   * MetadataAnnotation#getType()} and {@link MetadataAnnotation#getValue()}.
   *
   * @return an unmodifiable list of class annotations (possibly empty)
   */
  public List<MetadataAnnotation> getAnnotations() {
    return Collections.unmodifiableList(
        annotations == null ? Collections.emptyList() : annotations);
  }

  /**
   * Returns a summary view of class settings keyed by setting name.
   *
   * <p>Each value is a map with keys:
   *
   * <ul>
   *   <li>"type" — fully qualified type name (String)
   *   <li>"defaultValue" — default value string, may be null
   * </ul>
   *
   * The returned map is unmodifiable and may be empty.
   *
   * @return an unmodifiable map from setting name to a summary map
   */
  public Map<String, Map<String, Object>> getSettingsByName() {
    if (settings == null || settings.isEmpty()) return java.util.Collections.emptyMap();
    Map<String, Map<String, Object>> out = new HashMap<>(settings.size());
    for (Map.Entry<String, MetadataSetting> e : settings.entrySet()) {
      MetadataSetting s = e.getValue();
      Map<String, Object> m = new HashMap<>();
      m.put("type", s.getType() != null ? s.getType().getName() : null);
      m.put("defaultValue", s.getValue());
      out.put(e.getKey(), m);
    }
    return Collections.unmodifiableMap(out);
  }

  /**
   * Skips over the data for this class in the recording stream.
   *
   * <p>If a {@link Deserializer} is bound to this class, its {@code skip} implementation is used
   * (which may delegate to {@link TypeSkipper} or to a generated skip handler). Otherwise falls
   * back to {@link #skipDirect}. Prefer {@link #skipDirect} when pure stream advancement is the
   * only goal and no deserializer needs to be initialised, as it avoids any static reachability
   * path to ASM-based code generation.
   *
   * @param stream the recording stream to skip over
   * @throws IOException if an I/O error occurs during skipping
   */
  public void skip(RecordingStream stream) throws IOException {
    Deserializer<?> d = getDeserializer(); // lazily initialize deserializer
    if (d == null) {
      // no deserializer; use type skipper
      skipDirect(stream);
    } else {
      try {
        d.skip(stream);
      } catch (Exception e) {
        throw new IOException(e);
      }
    }
  }

  /**
   * Skips over the data for this class using the pseudo-instruction interpreter ({@link
   * TypeSkipper}) directly, without consulting any generated deserializer. This avoids any
   * reachability path to ASM-based code generation and is safe for use in environments where
   * dynamic class loading is not available (e.g. GraalVM native-image).
   *
   * @param stream the recording stream to skip over
   * @throws IOException if an I/O error occurs during skipping
   */
  public void skipDirect(RecordingStream stream) throws IOException {
    // A plain volatile read first: this runs once per constant-pool entry while a checkpoint is
    // indexed, and the compare-and-set is only needed the first time.
    TypeSkipper skipper = TYPE_SKIPPER_UPDATER.get(this);
    if (skipper == null) {
      skipper =
          TYPE_SKIPPER_UPDATER.updateAndGet(
              this, ts -> ts == null ? TypeSkipper.createSkipper(this) : ts);
    }
    skipper.skip(stream);
  }

  /**
   * Reads and deserializes data for this class from the recording stream.
   *
   * @param <T> the expected type of the deserialized object
   * @param stream the recording stream to read from
   * @return the deserialized object, or null if no deserializer is available
   * @throws RuntimeException if deserialization fails
   */
  @SuppressWarnings("unchecked")
  public <T> T read(RecordingStream stream) {
    // Check if build-time factory is available (priority path)
    HandlerFactory<?> f = factory;
    if (f != null) {
      try {
        // Factory path: get ConstantPools from context automatically
        ConstantPools constantPools = getContext().getConstantPools();
        return (T) f.get(stream, this, constantPools);
      } catch (Exception e) {
        throw new RuntimeException(e);
      }
    }

    // Fall back to runtime deserializer path
    Deserializer<?> d = getDeserializer();
    if (d == null) {
      return null;
    }
    try {
      return (T) d.deserialize(stream);
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }

  /**
   * Reads a constant pool entry of this type. Like {@link #read}, except that a build-time factory
   * is asked for a new instance ({@link HandlerFactory#create}) rather than its reused one, because
   * the pool caches the result for every later reference.
   *
   * @param stream the recording stream positioned at the entry
   * @param <T> the type of the result
   * @return the deserialized entry, or null if no deserializer is available
   * @throws RuntimeException if deserialization fails
   */
  @SuppressWarnings("unchecked")
  public <T> T readPooled(RecordingStream stream) {
    HandlerFactory<?> f = factory;
    if (f != null) {
      try {
        return (T) f.create(stream, this, getContext().getConstantPools());
      } catch (Exception e) {
        throw new RuntimeException(e);
      }
    }
    return read(stream);
  }

  @Override
  public String toString() {
    return "MetadataClass{"
        + "id='"
        + getId()
        + '\''
        + ", chunk="
        + associatedChunk
        + ", name='"
        + getName()
        + "'"
        + ", superType='"
        + superType
        + '\''
        + '}';
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) return true;
    if (o == null || getClass() != o.getClass()) return false;
    MetadataClass that = (MetadataClass) o;
    return getId() == that.getId()
        && Objects.equals(getName(), that.getName())
        && Objects.equals(superType, that.superType)
        && Objects.equals(fields, that.fields);
  }

  @Override
  public int hashCode() {
    if (!hasHashCode) {
      long mixed =
          getId() * 0x9E3779B97F4A7C15L
              + Objects.hashCode(getName()) * 0xC6BC279692B5C323L
              + Objects.hashCode(superType) * 0xD8163841FDE6A8F9L
              + Objects.hashCode(fields) * 0xA3B195354A39B70DL;
      hashCode = Long.hashCode(mixed);
      hasHashCode = true;
    }
    return hashCode;
  }
}
