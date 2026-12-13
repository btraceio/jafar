package io.jafar.parser.internal_api;

import io.jafar.parser.ParsingUtils;
import io.jafar.parser.internal_api.collections.IntGrowableArray;
import io.jafar.parser.internal_api.metadata.MetadataClass;
import io.jafar.parser.internal_api.metadata.MetadataField;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;

/**
 * Utility class for efficiently skipping over JFR data without deserializing it.
 *
 * <p>This class generates instruction sequences for skipping over different types of JFR data
 * structures, allowing efficient navigation through recordings without the overhead of full
 * deserialization.
 */
public final class TypeSkipper {
  /**
   * Skips over a single field's data in the stream.
   *
   * <p>Uses the same instructions as skipping the field inside its owning type, so a constant pool
   * reference is one varint (also as array elements), a primitive is skipped by its encoding, and a
   * simple type is skipped as the value it wraps. The instructions are built once per field and
   * cached on it ({@link MetadataField#skipper()}).
   *
   * <p>This used to call {@code fieldType.skipDirect(stream)} for anything that was neither an
   * array nor a constant pool reference. A primitive class has no fields, so its skipper has no
   * instructions and nothing was skipped: a build-time generated handler (the only caller) then
   * read every field after an undeclared {@code long startTime} from the wrong bytes. An array of
   * constant pool references was skipped as whole values instead of as varints.
   *
   * @param field the metadata field to skip
   * @param stream the recording stream to skip over
   * @throws IOException if an I/O error occurs during skipping
   */
  public static void skip(MetadataField field, RecordingStream stream) throws IOException {
    if (field.getType() != null) {
      field.skipper().skip(stream);
    }
  }

  /**
   * Creates a TypeSkipper for one field's value, as it appears inside its owning type.
   *
   * @param field the field, whose type must be resolved
   * @return a skipper for the field's value
   */
  public static TypeSkipper createFieldSkipper(MetadataField field) {
    IntGrowableArray instructions = new IntGrowableArray(4);
    fillSkipper(field, instructions);
    return new TypeSkipper(instructions.toIntArray());
  }

  /**
   * Creates a TypeSkipper for the specified metadata class.
   *
   * @param clz the metadata class to create a skipper for
   * @return a new TypeSkipper instance
   */
  public static TypeSkipper createSkipper(MetadataClass clz) {
    IntGrowableArray instructions = new IntGrowableArray(20);

    // Special case: java.lang.String has 0 fields but needs to skip string data
    // When used in constant pools, the string data is stored directly
    if ("java.lang.String".equals(clz.getName())) {
      instructions.add(Instructions.STRING);
      return new TypeSkipper(instructions.toIntArray());
    }

    // Special case: simple types in constant pools store unwrapped field values
    // The CP entries contain the raw unwrapped type data, not the simple type structure
    if (clz.isSimpleType() && clz.getFields().size() == 1 && unwrappable(clz.getFields().get(0))) {
      MetadataField singleField = clz.getFields().get(0);
      MetadataClass fieldType = singleField.getType();

      // Recursively unwrap nested simple types to get the actual field type. Bounded, and checked
      // for types the metadata does not declare, like the unwrapping in fillSkipper.
      for (int unwrapped = 0; ; unwrapped++) {
        if (fieldType == null) {
          throw malformed(
              "Type "
                  + clz.getName()
                  + ": cannot skip a value of a type not declared in the metadata");
        }
        if (unwrapped > MAX_TYPE_DEPTH) {
          throw malformed(
              "Type " + clz.getName() + ": type nesting exceeds " + MAX_TYPE_DEPTH + " levels");
        }
        if (!(fieldType.isSimpleType()
            && fieldType.getFields().size() == 1
            && unwrappable(fieldType.getFields().get(0)))) {
          break;
        }
        fieldType = fieldType.getFields().get(0).getType();
      }

      // Add skip instruction for the unwrapped type (without CP flag)
      // because in CP context, the data is already unwrapped
      String typeName = fieldType.getName();
      switch (typeName) {
        case "byte":
        case "boolean":
          instructions.add(Instructions.BYTE);
          break;
        case "char":
        case "short":
        case "int":
        case "long":
          instructions.add(Instructions.VARINT);
          break;
        case "float":
          instructions.add(Instructions.FLOAT);
          break;
        case "double":
          instructions.add(Instructions.DOUBLE);
          break;
        case "java.lang.String":
          instructions.add(Instructions.STRING);
          break;
        default:
          // Complex unwrapped type - should not happen for simple types
          for (MetadataField fld : fieldType.getFields()) {
            fillSkipper(fld, instructions);
          }
          break;
      }
      return new TypeSkipper(instructions.toIntArray());
    }

    for (MetadataField fld : clz.getFields()) {
      fillSkipper(fld, instructions);
    }
    return new TypeSkipper(instructions.toIntArray());
  }

  /**
   * Whether a simple type's single field is encoded inline as a plain value, so that the field's
   * type can stand in for the simple type. An array or pooled field keeps its own framing and has
   * to go through {@link #fillSkipper}: {@code jdk.types.ChunkHeader} is a simple type whose only
   * field is {@code byte[] payload}, and unwrapping it to {@code byte} skipped one byte of a
   * 68-byte array. Mirrors {@code unwrappable} in {@code go-parser/jfr/constantpool.go}.
   */
  private static boolean unwrappable(MetadataField field) {
    // a scalar field's dimension is -1 (no dimension attribute), not 0: "== 0" never matched, so
    // simple types were never unwrapped here, unlike the Go parser
    return field.getDimension() <= 0 && !field.hasConstantPool();
  }

  /**
   * Fills the instruction list with skipping instructions for a field.
   *
   * @param fld the metadata field to generate instructions for
   * @param instructions the instruction list to fill
   */
  private static void fillSkipper(MetadataField fld, IntGrowableArray instructions) {
    fillSkipper(fld, instructions, 0);
  }

  /**
   * Upper bound on the nesting of inline types while compiling a skipper; the same bound as {@code
   * GenericValueReader.MAX_VALUE_DEPTH}, for the same reason: the metadata decides what nests, and
   * a type that contains itself inline never ends.
   */
  private static final int MAX_TYPE_DEPTH = 64;

  /**
   * The failure for metadata no skipper can be compiled from. Unchecked because skippers are
   * created lazily from call sites that declare no checked exception; the cause is the {@link
   * IOException} that describes the recording's defect.
   */
  private static UncheckedIOException malformed(String message) {
    return new UncheckedIOException(new IOException(message));
  }

  private static void fillSkipper(MetadataField fld, IntGrowableArray instructions, int depth) {
    if (depth > MAX_TYPE_DEPTH) {
      throw malformed(
          "Field " + fld.getName() + ": type nesting exceeds " + MAX_TYPE_DEPTH + " levels");
    }
    int startingSize = instructions.size();
    int arraySizeIdx = -1;
    MetadataClass fldClz = fld.getType();
    if (fldClz == null) {
      throw malformed(
          "Field "
              + fld.getName()
              + ": cannot skip a value of a type not declared in the metadata");
    }
    if (fld.getDimension() > 0) {
      instructions.add(Instructions.ARRAY);
      arraySizeIdx = instructions.size();
      instructions.add(0); // reserve slot for the array size
    }
    if (fld.hasConstantPool()) {
      // A pooled field holds one varint, the entry's index, whatever the entry's type. Decided
      // before unwrapping, as Go's skipFieldValue does: a pooled field of a primitive (byte,
      // boolean, float, double) or of a simple type wrapping one would otherwise be skipped as
      // that primitive.
      instructions.add(Instructions.CP_ENTRY);
      if (fld.getDimension() > 0) {
        instructions.set(arraySizeIdx, instructions.size() - startingSize - 2);
      }
      return;
    }
    // Bounded like the recursion below: a simple type whose single field is of its own type would
    // otherwise be unwrapped forever.
    for (int unwrapped = 0; fldClz.isSimpleType(); unwrapped++) {
      List<MetadataField> fl = fldClz.getFields();
      if (fl.size() != 1 || !unwrappable(fl.get(0))) {
        break; // skipped field by field below, keeping the inner field's own framing
      }
      fldClz = fl.get(0).getType();
      if (fldClz == null || unwrapped >= MAX_TYPE_DEPTH) {
        throw malformed(
            "Field "
                + fld.getName()
                + (fldClz == null
                    ? ": cannot skip a value of a type not declared in the metadata"
                    : ": type nesting exceeds " + MAX_TYPE_DEPTH + " levels"));
      }
    }
    String name = fldClz.getName();
    switch (name) {
      case "byte":
      case "boolean":
        instructions.add(Instructions.BYTE);
        break;
      case "char":
      case "short":
      case "int":
      case "long":
        instructions.add(Instructions.VARINT);
        break;
      case "float":
        instructions.add(Instructions.FLOAT);
        break;
      case "double":
        instructions.add(Instructions.DOUBLE);
        break;
      case "java.lang.String":
        instructions.add(Instructions.STRING);
        break;
      default:
        for (MetadataField subField : fldClz.getFields()) {
          fillSkipper(subField, instructions, depth + 1);
        }
        break;
    }
    if (fld.getDimension() > 0) {
      instructions.set(arraySizeIdx, instructions.size() - startingSize - 2);
    }
  }

  /** Constants defining the different types of skipping instructions. */
  private static final class Instructions {
    /** Instruction to handle array data. */
    public static final int ARRAY = 1;

    /** Instruction to skip a single byte. */
    public static final int BYTE = 2;

    /** Instruction to skip a float value. */
    public static final int FLOAT = 3;

    /** Instruction to skip a double value. */
    public static final int DOUBLE = 4;

    /** Instruction to skip a string value. */
    public static final int STRING = 5;

    /** Instruction to skip a variable-length integer. */
    public static final int VARINT = 6;

    /** Instruction to skip a constant pool entry. */
    public static final int CP_ENTRY = 7;
  }

  /**
   * Listener interface for monitoring skip operations.
   *
   * <p>This interface allows monitoring of skip operations with callbacks for each skipped section
   * of data.
   */
  public interface Listener {
    /** A no-operation listener that does nothing. */
    Listener NOOP = (idx, from, to) -> {};

    /**
     * Called when a section of data is skipped.
     *
     * @param idx the instruction index
     * @param from the starting position
     * @param to the ending position
     */
    void onSkip(int idx, long from, long to);
  }

  /** The array of skipping instructions. */
  private final int[] instructions;

  /**
   * For each index, how many instructions from it on are varints ({@link Instructions#VARINT} or
   * {@link Instructions#CP_ENTRY}) without a break; 0 where the instruction is not one. A run is
   * skipped with one call. The slot after an {@link Instructions#ARRAY} holds a count, not an
   * instruction, and is never used as a start; a run never reaches over it, because the {@code
   * ARRAY} before it ends any run.
   */
  private final int[] varintRun;

  /**
   * Constructs a new TypeSkipper with the specified instructions.
   *
   * @param instructions the array of skipping instructions
   */
  public TypeSkipper(int[] instructions) {
    this.instructions = instructions;
    this.varintRun = new int[instructions.length];
    for (int i = instructions.length - 1; i >= 0; i--) {
      if (instructions[i] == Instructions.VARINT || instructions[i] == Instructions.CP_ENTRY) {
        varintRun[i] = 1 + (i + 1 < instructions.length ? varintRun[i + 1] : 0);
      }
    }
  }

  /**
   * Skips over the data in the stream using the default no-op listener.
   *
   * @param stream the recording stream to skip over
   * @throws IOException if an I/O error occurs during skipping
   */
  public void skip(RecordingStream stream) throws IOException {
    skip(stream, Listener.NOOP);
  }

  /**
   * Skips over the data in the stream using the specified listener.
   *
   * @param stream the recording stream to skip over
   * @param listener the listener to notify of skip operations
   * @throws IOException if an I/O error occurs during skipping
   */
  public void skip(RecordingStream stream, Listener listener) throws IOException {
    int i = 0;
    if (listener == Listener.NOOP) {
      // nobody is told about single instructions, so a run of varints is skipped in one call
      while (i < instructions.length) {
        int run = varintRun[i];
        if (run > 0) {
          stream.skipVarints(run);
          i += run;
        } else {
          i = skipOne(i, stream);
        }
      }
      return;
    }
    while (i < instructions.length) {
      long from = stream.position();
      int next = skipOne(i, stream);
      listener.onSkip(i, from, stream.position());
      i = next;
    }
  }

  /**
   * Skips the value described by the instruction at {@code i} and returns the index of the next
   * instruction. An {@link Instructions#ARRAY} instruction is followed by the number of
   * instructions describing one element; those may themselves contain arrays (an array of an inline
   * type that has an array field), so elements are skipped recursively. The loop this replaced
   * executed nested array instructions as no-ops and their element counts as instructions.
   */
  private int skipOne(int i, RecordingStream stream) throws IOException {
    int instruction = instructions[i];
    if (instruction != Instructions.ARRAY) {
      skip(instruction, stream);
      return i + 1;
    }
    int first = i + 2;
    int end = first + instructions[i + 1];
    long declared = stream.readVarint();
    // As in ParsingUtils.arrayLength: a length beyond the bytes that are left cannot be honest,
    // and an element type that occupies no bytes would otherwise spin here for the whole count.
    if (declared < 0 || declared > stream.available()) {
      throw new IOException("Implausible array length " + declared);
    }
    int count = (int) declared;
    if (end > first && varintRun[first] >= end - first) {
      // every part of an element is a varint: the whole array is count * parts of them
      stream.skipVarints((long) count * (end - first));
      return end;
    }
    for (int j = 0; j < count; j++) {
      for (int k = first; k < end; ) {
        k = skipOne(k, stream);
      }
    }
    return end;
  }

  private static void skip(int instruction, RecordingStream stream) throws IOException {
    switch (instruction) {
      case Instructions.VARINT:
      case Instructions.CP_ENTRY:
        stream.readVarint();
        break;
      case Instructions.BYTE:
        stream.skip(1);
        break;
      case Instructions.FLOAT:
        stream.skip(4);
        break;
      case Instructions.DOUBLE:
        stream.skip(8);
        break;
      case Instructions.STRING:
        ParsingUtils.skipUTF8(stream);
        break;
    }
  }
}
