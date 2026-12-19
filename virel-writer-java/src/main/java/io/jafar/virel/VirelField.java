package io.jafar.virel;

/** One field of a class definition: a name, the id of its type, and how it is stored. */
public final class VirelField {
  final String name;
  final long classId;
  final boolean pooled;
  final boolean array;

  private VirelField(String name, long classId, boolean pooled, boolean array) {
    if (name == null || name.isEmpty()) {
      throw new IllegalArgumentException("VIREL field: name must be non-empty");
    }
    this.name = name;
    this.classId = classId;
    this.pooled = pooled;
    this.array = array;
  }

  /** A field of the type with id {@code classId}, stored inline. */
  public static VirelField of(String name, long classId) {
    return new VirelField(name, classId, false, false);
  }

  /**
   * This field as a pool reference: events write a key into the type's constant pool ({@link
   * VirelWriter#putRef}, or {@link VirelWriter#putStringRef} for strings).
   */
  public VirelField pooled() {
    return new VirelField(name, classId, true, array);
  }

  /** This field as an array: a length, then the elements. */
  public VirelField array() {
    return new VirelField(name, classId, pooled, true);
  }

  @Override
  public String toString() {
    return name + ":" + classId + (pooled ? " pooled" : "") + (array ? "[]" : "");
  }
}
