package io.jafar.parser.internal_api;

import io.jafar.parser.ParsingUtils;
import io.jafar.parser.api.ConstantPool;
import io.jafar.parser.api.ConstantPools;
import io.jafar.parser.api.JafarSerializationException;
import io.jafar.parser.api.JfrField;
import io.jafar.parser.api.JfrIgnore;
import io.jafar.parser.api.MetadataLookup;
import io.jafar.parser.api.ParserContext;
import io.jafar.parser.impl.TypedParserContext;
import io.jafar.parser.internal_api.metadata.MetadataClass;
import io.jafar.parser.internal_api.metadata.MetadataField;
import java.io.PrintStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class CodeGenerator {

  private static final boolean LOGS_ENABLED = false;
  private static final Logger log = LoggerFactory.getLogger(CodeGenerator.class);

  /** Global counter for generating unique class names across parser instances. */
  private static final AtomicLong CLASS_COUNTER = new AtomicLong(0);

  /**
   * Mutable tracker for local variable indices during bytecode generation. This ensures that nested
   * recursive calls (e.g., when skipping arrays of complex types with nested arrays) properly
   * allocate non-overlapping variable slots.
   */
  private static final class VarIndexTracker {
    private int nextVarIdx;

    VarIndexTracker(int initialIdx) {
      this.nextVarIdx = initialIdx;
    }

    /** Allocates and returns the next available variable index. */
    int allocate() {
      return ++nextVarIdx;
    }

    /** Returns the current highest allocated variable index (for informational purposes). */
    int current() {
      return nextVarIdx;
    }
  }

  private static void addLogIntWithMsg(MethodVisitor mv, String msg) {
    if (LOGS_ENABLED) {
      // [int]
      mv.visitInsn(Opcodes.DUP); // [int, int]
      mv.visitFieldInsn(
          Opcodes.GETSTATIC,
          Type.getInternalName(System.class),
          "out",
          Type.getDescriptor(PrintStream.class)); // [int, int, out]
      mv.visitInsn(Opcodes.DUP); // [int, int, out, out]
      mv.visitLdcInsn(msg); // [int, int, out, out, msg]
      mv.visitMethodInsn(
          Opcodes.INVOKEVIRTUAL,
          Type.getInternalName(PrintStream.class),
          "print",
          Type.getMethodDescriptor(Type.VOID_TYPE, Type.getType(String.class)),
          false); // [int, int, out]
      mv.visitInsn(Opcodes.SWAP); // [int, out, int]
      mv.visitMethodInsn(
          Opcodes.INVOKEVIRTUAL,
          Type.getInternalName(PrintStream.class),
          "println",
          Type.getMethodDescriptor(Type.VOID_TYPE, Type.getType(int.class)),
          false); // [int]
    }
  }

  static void handleFieldRef(
      ClassVisitor cv,
      String clzName,
      long typeId,
      boolean isArray,
      Class<?> fldType,
      String fldName,
      FieldMapping mapping,
      boolean generateRefField,
      boolean generatePoolCache,
      MetadataField originalField) {
    if (fldType == null && !mapping.raw()) {
      // field is never accessed directly, can skip the rest
      return;
    }
    clzName = clzName.replace('.', '/');
    String fldRefName = fldName + "_ref";

    if (generateRefField) {
      cv.visitField(
              Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL,
              fldRefName,
              (isArray ? "[" : "") + "J",
              null,
              null)
          .visitEnd();
    }
    if (mapping.raw()) {
      assert !isArray;
      MethodVisitor mv =
          cv.visitMethod(
              Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, mapping.method(), "()J", null, null);
      mv.visitCode();
      mv.visitVarInsn(Opcodes.ALOAD, 0); // stack: [this]
      mv.visitFieldInsn(Opcodes.GETFIELD, clzName, fldRefName, "J"); // stack: [fld]
      mv.visitInsn(Opcodes.LRETURN); // stack: []
      mv.visitMaxs(0, 0);
      mv.visitEnd();
      return;
    }

    String fldCpName = fldName + "_cp";
    String mthdCpName = fldCpName + "$get";

    MethodVisitor mv;
    // The pool cache (<field>_cp and <field>_cp$get) exists once per field: every accessor of a
    // field (two methods mapped to one JFR field by @JfrField) reads its reference through it.
    // Emitting it per accessor defined the field twice: ClassFormatError, duplicate field name.
    if (generatePoolCache) {
      cv.visitField(
              Opcodes.ACC_PRIVATE, fldCpName, Type.getDescriptor(ConstantPool.class), null, null)
          .visitEnd();

      mv =
          cv.visitMethod(
              Opcodes.ACC_PRIVATE,
              mthdCpName,
              Type.getMethodDescriptor(Type.getType(ConstantPool.class)),
              null,
              null);
      mv.visitCode();
      Label l = new Label();
      mv.visitVarInsn(Opcodes.ALOAD, 0); // stack: [this]
      mv.visitFieldInsn(
          Opcodes.GETFIELD,
          clzName,
          fldCpName,
          Type.getDescriptor(ConstantPool.class)); // stack: [pool]
      mv.visitInsn(Opcodes.DUP); // stack: [pool, pool]
      mv.visitJumpInsn(Opcodes.IFNONNULL, l); // stack: [pool]
      mv.visitInsn(Opcodes.POP); // stack: []
      mv.visitVarInsn(Opcodes.ALOAD, 0); // stack: [this]
      mv.visitInsn(Opcodes.DUP); // stack: [this, this]
      mv.visitFieldInsn(
          Opcodes.GETFIELD,
          clzName,
          "context",
          Type.getDescriptor(TypedParserContext.class)); // stack: [this, context]
      mv.visitMethodInsn(
          Opcodes.INVOKEVIRTUAL,
          Type.getInternalName(TypedParserContext.class),
          "getConstantPools",
          Type.getMethodDescriptor(Type.getType(ConstantPools.class)),
          false); // stack: [this, pools]
      mv.visitLdcInsn(typeId); // stack: [this, pools, type]
      mv.visitMethodInsn(
          Opcodes.INVOKEINTERFACE,
          Type.getInternalName(ConstantPools.class),
          "getConstantPool",
          Type.getMethodDescriptor(Type.getType(ConstantPool.class), Type.LONG_TYPE),
          true); // stack: [this, pool]
      mv.visitInsn(Opcodes.DUP_X1); // stack: [pool, this, pool]
      mv.visitFieldInsn(
          Opcodes.PUTFIELD, clzName, fldCpName, Type.getDescriptor(ConstantPool.class)); // [pool]
      mv.visitInsn(Opcodes.ARETURN);
      mv.visitLabel(l); // stack: [pool]
      mv.visitInsn(Opcodes.ARETURN);
      mv.visitMaxs(3, 2);
      mv.visitEnd();
    }

    // Generate accessor method: fldType methodName()
    mv =
        cv.visitMethod(
            Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL,
            mapping.method(),
            "()" + (isArray ? "[" : "") + Type.getDescriptor(fldType),
            null,
            null);
    mv.visitCode();
    Label cpNonNull = new Label();
    mv.visitVarInsn(Opcodes.ALOAD, 0); // [this]
    mv.visitMethodInsn(
        Opcodes.INVOKEVIRTUAL,
        clzName,
        mthdCpName,
        Type.getMethodDescriptor(Type.getType(ConstantPool.class)),
        false); // [cp]
    mv.visitInsn(Opcodes.DUP); // [cp, cp]
    mv.visitVarInsn(Opcodes.ASTORE, 1); // [cp] ; local1 = cp
    // Check if CP is null - if so, return null (or empty array for array types)
    mv.visitJumpInsn(Opcodes.IFNONNULL, cpNonNull); // []
    if (isArray) {
      mv.visitLdcInsn(0); // [0]
      mv.visitTypeInsn(Opcodes.ANEWARRAY, Type.getInternalName(fldType)); // [empty_array]
    } else {
      mv.visitInsn(Opcodes.ACONST_NULL); // [null]
    }
    mv.visitInsn(Opcodes.ARETURN); // []
    mv.visitLabel(cpNonNull); // []
    mv.visitVarInsn(Opcodes.ALOAD, 0); // [this]
    if (isArray) {
      mv.visitFieldInsn(
          Opcodes.GETFIELD, clzName, fldRefName, "[" + Type.LONG_TYPE.getDescriptor()); // [fld]
      mv.visitInsn(Opcodes.DUP); // [fld, fld]
      mv.visitVarInsn(Opcodes.ASTORE, 2); // [fld]
      mv.visitInsn(Opcodes.ARRAYLENGTH); // [int]
      mv.visitInsn(Opcodes.DUP); // [int, int]
      mv.visitVarInsn(Opcodes.ISTORE, 3); // [int]
      mv.visitTypeInsn(Opcodes.ANEWARRAY, Type.getInternalName(fldType)); // [array]
      mv.visitLdcInsn(0); // [array, int]
      mv.visitVarInsn(Opcodes.ISTORE, 4); // [array]
      Label l1 = new Label();
      Label l2 = new Label();
      mv.visitLabel(l1);
      mv.visitVarInsn(Opcodes.ILOAD, 3); // [array, int]
      mv.visitVarInsn(Opcodes.ILOAD, 4); // [array, int, int]
      mv.visitJumpInsn(Opcodes.IF_ICMPEQ, l2); // [array]
      mv.visitInsn(Opcodes.DUP); // [array, array]
      mv.visitVarInsn(Opcodes.ILOAD, 4); // [array, array, int]
      mv.visitInsn(Opcodes.DUP); // [array, array, int, int]
      mv.visitVarInsn(Opcodes.ALOAD, 1); // [array, array, int, int, cp]
      mv.visitInsn(Opcodes.SWAP); // [array, array, int, cp, int]
      mv.visitVarInsn(Opcodes.ALOAD, 2); // [array, array, int, cp, int, fld]
      mv.visitInsn(Opcodes.SWAP); // [array, array, int, cp, fld, int]
      mv.visitInsn(Opcodes.LALOAD); // [array, array, int, cp, long]
      mv.visitMethodInsn(
          Opcodes.INVOKEINTERFACE,
          Type.getInternalName(ConstantPool.class),
          "get",
          Type.getMethodDescriptor(Type.getType(Object.class), Type.LONG_TYPE),
          true); // [array, array, int, obj]

      mv.visitTypeInsn(
          Opcodes.CHECKCAST, Type.getInternalName(fldType)); // [array, array, int, fldval]

      mv.visitInsn(Opcodes.AASTORE); // [array]
      mv.visitIincInsn(4, 1); // [array]
      mv.visitJumpInsn(Opcodes.GOTO, l1);
      mv.visitLabel(l2);
    } else {
      // Stack after label: [this] (from ALOAD 0 above)
      // Pop this, load in correct order for cp.get(long)
      mv.visitInsn(Opcodes.POP); // []
      mv.visitVarInsn(Opcodes.ALOAD, 1); // [cp]
      mv.visitVarInsn(Opcodes.ALOAD, 0); // [cp, this]
      mv.visitFieldInsn(
          Opcodes.GETFIELD, clzName, fldRefName, Type.LONG_TYPE.getDescriptor()); // [cp, long_ref]
      mv.visitMethodInsn(
          Opcodes.INVOKEINTERFACE,
          Type.getInternalName(ConstantPool.class),
          "get",
          Type.getMethodDescriptor(Type.getType(Object.class), Type.LONG_TYPE),
          true); // [obj]

      // Simple types are automatically unwrapped during deserialization,
      // so the CP already contains the final value (e.g., String, not Symbol)
      mv.visitTypeInsn(Opcodes.CHECKCAST, Type.getInternalName(fldType)); // [fldval]
    }
    mv.visitInsn(Opcodes.ARETURN);
    mv.visitMaxs(0, 0);
    mv.visitEnd();
  }

  static void handleField(
      ClassVisitor cv,
      String clzName,
      boolean isArray,
      Class<?> fldType,
      String fieldName,
      String methodName,
      Class<?> expectedReturnType,
      boolean generateField) {
    if (fldType == null) {
      // field is never accessed directly, can skip the rest
      return;
    }

    // Determine the return type for the generated accessor.
    // When the interface declares a wider primitive type (e.g. long for a JFR int/uint field),
    // use that type in the method descriptor and insert a widening conversion instruction.
    Class<?> returnType =
        (expectedReturnType != null && isPrimitiveWidening(fldType, expectedReturnType))
            ? expectedReturnType
            : fldType;

    String fldDescriptor = (isArray ? "[" : "") + Type.getDescriptor(fldType);
    // The field exists once; every accessor of it (two methods mapped to one JFR field by
    // @JfrField) reads it. Declaring it per accessor: ClassFormatError, duplicate field name.
    if (generateField) {
      cv.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, fieldName, fldDescriptor, null, null)
          .visitEnd();
    }
    MethodVisitor mv =
        cv.visitMethod(
            Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL,
            methodName,
            "()" + (isArray ? "[" : "") + Type.getDescriptor(returnType),
            null,
            null);
    mv.visitCode();
    mv.visitVarInsn(Opcodes.ALOAD, 0); // [this]
    mv.visitFieldInsn(
        Opcodes.GETFIELD, clzName.replace('.', '/'), fieldName, fldDescriptor); // [fld]
    if (isArray) {
      mv.visitInsn(Opcodes.ARETURN);
    } else {
      addWideningConversion(mv, fldType, returnType);
      mv.visitInsn(Type.getType(returnType).getOpcode(Opcodes.IRETURN));
    }
    mv.visitMaxs(0, 0);
    mv.visitEnd();
  }

  /**
   * Returns true if {@code from} can be widened to {@code to} via a JLS 5.1.2 primitive widening
   * conversion. Only numeric primitives are considered; reference types and boolean always return
   * false.
   */
  private static boolean isPrimitiveWidening(Class<?> from, Class<?> to) {
    if (from == to || !from.isPrimitive() || !to.isPrimitive()) {
      return false;
    }
    // JLS 5.1.2 widening primitive conversions (boolean is intentionally excluded)
    if (to == short.class) {
      return from == byte.class;
    }
    if (to == int.class) {
      return from == byte.class || from == short.class || from == char.class;
    }
    if (to == long.class) {
      return from == byte.class || from == short.class || from == char.class || from == int.class;
    }
    if (to == float.class) {
      return from == byte.class
          || from == short.class
          || from == char.class
          || from == int.class
          || from == long.class;
    }
    if (to == double.class) {
      return from == byte.class
          || from == short.class
          || from == char.class
          || from == int.class
          || from == long.class
          || from == float.class;
    }
    return false;
  }

  /** Emits a JLS 5.1.2 widening conversion instruction from {@code from} to {@code to}. */
  private static void addWideningConversion(MethodVisitor mv, Class<?> from, Class<?> to) {
    if (from == to) {
      return;
    }
    if (to == short.class || to == int.class) {
      // byte/short/char GETFIELD already sign/zero-extends to int on the JVM stack;
      // no explicit conversion instruction is needed. The method descriptor uses the
      // target type (e.g. ()I or ()S) and IRETURN handles all sub-int returns.
      return;
    }
    if (to == long.class) {
      // byte/short/char/int are all represented as int on the JVM stack after GETFIELD
      mv.visitInsn(Opcodes.I2L);
    } else if (to == double.class) {
      if (from == float.class) {
        mv.visitInsn(Opcodes.F2D);
      } else if (from == long.class) {
        mv.visitInsn(Opcodes.L2D);
      } else {
        // byte/short/char/int -> double
        mv.visitInsn(Opcodes.I2D);
      }
    } else if (to == float.class) {
      if (from == long.class) {
        mv.visitInsn(Opcodes.L2F);
      } else {
        // byte/short/char/int -> float
        mv.visitInsn(Opcodes.I2F);
      }
    }
  }

  static void addFieldSkipper(
      MethodVisitor mv, MetadataField fld, int streamIdx, VarIndexTracker varTracker) {
    // stack: [stream]
    if (fld.hasConstantPool()) {
      if (fld.getDimension() > 0) {
        skipArrayRef(varTracker, mv); // []
      } else {
        skipSimpleRef(mv); // []
      }
    } else {
      if (fld.getDimension() > 0) {
        skipArrayField(fld, streamIdx, varTracker, mv); // []
      } else {
        skipSimpleField(fld.getType(), streamIdx, varTracker, false, mv); // []
      }
    }
  }

  static void addFieldLoader(
      MethodVisitor mv,
      MetadataField fld,
      String className,
      int streamIdx,
      int metadataIdx,
      int lastVarIdx,
      TypedParserContext context) {
    // stack: [this, stream]
    if (fld.hasConstantPool()) {
      if (fld.getDimension() > 0) {
        handleArrayRef(fld, className, metadataIdx, mv); // []
      } else {
        handleSimpleRef(fld, className, mv); // []
      }
    } else {
      if (fld.getDimension() > 0) {
        handleArrayField(fld, className, streamIdx, metadataIdx, lastVarIdx, context, mv); // []
      } else {
        handleSimpleField(fld, className, metadataIdx, lastVarIdx, context, mv); // []
      }
    }
  }

  private static void skipArrayRef(VarIndexTracker varTracker, MethodVisitor mv) {
    // stack: [stream]
    int arraySizeIdx = varTracker.allocate();
    Label l1 = new Label();
    Label l2 = new Label();
    Label l3 = new Label();
    mv.visitInsn(Opcodes.DUP); // [stream, stream]
    mv.visitMethodInsn(
        Opcodes.INVOKEVIRTUAL,
        Type.getInternalName(RecordingStream.class),
        "readVarint",
        Type.getMethodDescriptor(Type.LONG_TYPE),
        false); // [stream, long]
    mv.visitInsn(Opcodes.L2I); // [stream, int]
    mv.visitInsn(Opcodes.DUP); // [stream, int, int]
    mv.visitVarInsn(Opcodes.ISTORE, arraySizeIdx); // [stream, int]
    mv.visitJumpInsn(Opcodes.IFEQ, l2); // [stream]
    mv.visitLabel(l1);
    mv.visitInsn(Opcodes.DUP); // [stream, stream]
    mv.visitMethodInsn(
        Opcodes.INVOKEVIRTUAL,
        Type.getInternalName(RecordingStream.class),
        "readVarint",
        Type.getMethodDescriptor(Type.LONG_TYPE),
        false); // [stream, long]
    mv.visitInsn(Opcodes.POP2); // [stream]
    mv.visitVarInsn(Opcodes.ILOAD, arraySizeIdx); // [stream, int]
    mv.visitLdcInsn(1); // [stream, int, 1]
    mv.visitInsn(Opcodes.ISUB); // [stream, int]
    mv.visitInsn(Opcodes.DUP); // [stream, int, int]
    mv.visitVarInsn(Opcodes.ISTORE, arraySizeIdx); // [stream, int]
    mv.visitJumpInsn(Opcodes.IFNE, l1); // [stream]
    mv.visitInsn(Opcodes.POP); // []
    mv.visitJumpInsn(Opcodes.GOTO, l3);
    mv.visitLabel(l2); // [stream]
    mv.visitInsn(Opcodes.POP); // []
    mv.visitLabel(l3); // []
  }

  private static void handleArrayRef(
      MetadataField fld, String className, int lastVarIdx, MethodVisitor mv) {
    // stack: [this, stream]
    int arrayCounterIdx = lastVarIdx + 1;
    int arraySizeIdx = arrayCounterIdx + 1;
    Label l1 = new Label();
    Label l2 = new Label();
    mv.visitMethodInsn(
        Opcodes.INVOKEVIRTUAL,
        Type.getInternalName(RecordingStream.class),
        "readVarint",
        Type.getMethodDescriptor(Type.LONG_TYPE),
        false); // [this, long]
    mv.visitInsn(Opcodes.L2I); // [this, int]
    mv.visitInsn(Opcodes.DUP); // [this, int, int]
    mv.visitVarInsn(Opcodes.ISTORE, arraySizeIdx); // [this, int]
    mv.visitIntInsn(Opcodes.NEWARRAY, Opcodes.T_LONG); // [this, array]
    mv.visitLdcInsn(0); // [this, array, int]
    mv.visitVarInsn(Opcodes.ISTORE, arrayCounterIdx); // [this, array]
    mv.visitLabel(l1);
    mv.visitVarInsn(Opcodes.ILOAD, arraySizeIdx); // [this, array, int]
    mv.visitVarInsn(Opcodes.ILOAD, arrayCounterIdx); // [this, array, int, int]
    mv.visitJumpInsn(Opcodes.IF_ICMPEQ, l2); // [this, array]
    mv.visitInsn(Opcodes.DUP); // [this, array, array]
    mv.visitVarInsn(Opcodes.ILOAD, arrayCounterIdx); // [this, array, array, int]
    mv.visitVarInsn(Opcodes.ALOAD, 1); // [this, array, array, int, stream]
    mv.visitMethodInsn(
        Opcodes.INVOKEVIRTUAL,
        Type.getInternalName(RecordingStream.class),
        "readVarint",
        Type.getMethodDescriptor(Type.LONG_TYPE),
        false); // [this, array, array, int, long]
    mv.visitInsn(Opcodes.LASTORE); // [this, array]
    mv.visitIincInsn(arrayCounterIdx, 1); // [this, array]
    mv.visitJumpInsn(Opcodes.GOTO, l1); // [this, array]
    mv.visitLabel(l2);
    mv.visitFieldInsn(
        Opcodes.PUTFIELD,
        className,
        fld.getName() + "_ref",
        "[" + Type.LONG_TYPE.getDescriptor()); // []
  }

  private static void skipSimpleRef(MethodVisitor mv) {
    // stack: [stream]
    mv.visitMethodInsn(
        Opcodes.INVOKEVIRTUAL,
        Type.getInternalName(RecordingStream.class),
        "readVarint",
        Type.getMethodDescriptor(Type.LONG_TYPE),
        false); // [long]
    mv.visitInsn(Opcodes.POP2); // []
  }

  private static void handleSimpleRef(MetadataField fld, String className, MethodVisitor mv) {
    // stack: [this, stream]
    mv.visitMethodInsn(
        Opcodes.INVOKEVIRTUAL,
        Type.getInternalName(RecordingStream.class),
        "readVarint",
        Type.getMethodDescriptor(Type.LONG_TYPE),
        false); // [this, long_ref]
    mv.visitFieldInsn(
        Opcodes.PUTFIELD, className, fld.getName() + "_ref", Type.LONG_TYPE.getDescriptor()); // []
  }

  private static void skipArrayField(
      MetadataField fld, int streamIdx, VarIndexTracker varTracker, MethodVisitor mv) {
    // stack: [stream]
    String fldTypeName = fld.getType().getName();
    int arraySizeIdx = varTracker.allocate();

    Type fldType = null;
    Type dataType = null;

    switch (fldTypeName) {
      case "byte":
      case "boolean":
        {
          fldType = fldTypeName.equals("byte") ? Type.BYTE_TYPE : Type.BOOLEAN_TYPE;
          dataType = Type.BYTE_TYPE;
          break;
        }
      case "short":
      case "char":
      case "int":
      case "long":
        {
          dataType = Type.LONG_TYPE;
          switch (fldTypeName) {
            case "short":
              {
                fldType = Type.SHORT_TYPE;
                break;
              }
            case "char":
              {
                fldType = Type.CHAR_TYPE;
                break;
              }
            case "int":
              {
                fldType = Type.INT_TYPE;
                break;
              }
            case "long":
              {
                fldType = Type.LONG_TYPE;
                break;
              }
          }
          break;
        }
      case "float":
        {
          dataType = Type.FLOAT_TYPE;
          fldType = Type.FLOAT_TYPE;
          break;
        }
      case "double":
        {
          dataType = Type.DOUBLE_TYPE;
          fldType = Type.DOUBLE_TYPE;
          break;
        }
    }
    if (fldType != null) {
      skipPrimitiveArray(dataType, arraySizeIdx, mv); // []
    } else if (fldTypeName.equals("java.lang.String")) {
      skipStringArray(arraySizeIdx, mv); // []
    } else {
      skipObjectArray(fld.getType(), arraySizeIdx, streamIdx, varTracker, false, mv); // []
    }
  }

  private static void skipPrimitiveArray(Type dataType, int arraySizeIdx, MethodVisitor mv) {
    String operation = getPrimitiveReadOperation(dataType);
    // stack: [stream]
    Label l1 = new Label();
    Label l2 = new Label();
    Label l3 = new Label();
    mv.visitInsn(Opcodes.DUP); // [stream, stream]
    mv.visitMethodInsn(
        Opcodes.INVOKEVIRTUAL,
        Type.getInternalName(RecordingStream.class),
        "readVarint",
        Type.getMethodDescriptor(Type.LONG_TYPE),
        false); // [stream, long]
    mv.visitInsn(Opcodes.L2I); // [stream, int]
    mv.visitInsn(Opcodes.DUP); // [stream, int, int]
    mv.visitVarInsn(Opcodes.ISTORE, arraySizeIdx); // [stream, int]
    mv.visitJumpInsn(Opcodes.IFEQ, l2); // [stream]
    mv.visitLabel(l1);
    mv.visitInsn(Opcodes.DUP); // [stream, stream]
    mv.visitMethodInsn(
        Opcodes.INVOKEVIRTUAL,
        Type.getInternalName(RecordingStream.class),
        operation,
        Type.getMethodDescriptor(dataType),
        false); // [stream, value]
    mv.visitInsn(dataType.getSize() == 2 ? Opcodes.POP2 : Opcodes.POP); // [stream]
    mv.visitVarInsn(Opcodes.ILOAD, arraySizeIdx); // [stream, int]
    mv.visitLdcInsn(1); // [stream, int, 1]
    mv.visitInsn(Opcodes.ISUB); // [stream, int]
    mv.visitInsn(Opcodes.DUP); // [stream, int, int]
    mv.visitVarInsn(Opcodes.ISTORE, arraySizeIdx); // [stream, int]
    mv.visitJumpInsn(Opcodes.IFNE, l1); // [stream]
    mv.visitInsn(Opcodes.POP); // []
    mv.visitJumpInsn(Opcodes.GOTO, l3);
    mv.visitLabel(l2); // [stream]
    mv.visitInsn(Opcodes.POP); // []
    mv.visitLabel(l3); // []
  }

  private static void skipStringArray(int arraySizeIdx, MethodVisitor mv) {
    // stack: [stream]
    Label l1 = new Label();
    Label l2 = new Label();
    mv.visitInsn(Opcodes.DUP); // [stream, stream]
    mv.visitMethodInsn(
        Opcodes.INVOKEVIRTUAL,
        Type.getInternalName(RecordingStream.class),
        "readVarint",
        Type.getMethodDescriptor(Type.LONG_TYPE),
        false); // [stream, long]
    mv.visitInsn(Opcodes.L2I); // [stream, int]
    mv.visitInsn(Opcodes.DUP); // [stream, int, int]
    mv.visitVarInsn(Opcodes.ISTORE, arraySizeIdx); // [stream, int]
    mv.visitJumpInsn(Opcodes.IFEQ, l2); // [stream]
    mv.visitLabel(l1);
    mv.visitInsn(Opcodes.DUP); // [stream, stream]
    mv.visitMethodInsn(
        Opcodes.INVOKESTATIC,
        Type.getInternalName(ParsingUtils.class),
        "skipUTF8",
        Type.getMethodDescriptor(Type.VOID_TYPE, Type.getType(RecordingStream.class)),
        false); // [stream]
    mv.visitVarInsn(Opcodes.ILOAD, arraySizeIdx); // [stream, int]
    mv.visitLdcInsn(1); // [stream, int, 1]
    mv.visitInsn(Opcodes.ISUB); // [stream, int]
    mv.visitInsn(Opcodes.DUP); // [stream, int, int]
    mv.visitVarInsn(Opcodes.ISTORE, arraySizeIdx); // [stream, int]
    mv.visitJumpInsn(Opcodes.IFNE, l1); // [stream]
    mv.visitLabel(l2); // [stream]
    mv.visitInsn(Opcodes.POP); // []
  }

  private static void skipObjectArray(
      MetadataClass fldType,
      int arraySizeIdx,
      int streamIdx,
      VarIndexTracker varTracker,
      boolean keepStream,
      MethodVisitor mv) {
    // stack: [stream]
    Label l1 = new Label();
    Label l2 = new Label();
    Label l3 = new Label();
    mv.visitMethodInsn(
        Opcodes.INVOKEVIRTUAL,
        Type.getInternalName(RecordingStream.class),
        "readVarint",
        Type.getMethodDescriptor(Type.LONG_TYPE),
        false); // [long]
    mv.visitInsn(Opcodes.L2I); // [int]
    addLogIntWithMsg(mv, "Array size: "); // [int]
    mv.visitInsn(Opcodes.DUP); // [int, int]
    mv.visitJumpInsn(Opcodes.IFEQ, l2); // [int]
    mv.visitVarInsn(Opcodes.ISTORE, arraySizeIdx); // []
    mv.visitVarInsn(Opcodes.ALOAD, streamIdx); // [stream]
    mv.visitLabel(l1);
    skipSimpleField(fldType, streamIdx, varTracker, true, mv); // [stream]
    mv.visitIincInsn(arraySizeIdx, -1); // [stream]
    mv.visitVarInsn(Opcodes.ILOAD, arraySizeIdx); // [stream, int]
    mv.visitJumpInsn(Opcodes.IFNE, l1); // [stream]
    if (!keepStream) {
      mv.visitInsn(Opcodes.POP); // []
    }
    mv.visitJumpInsn(Opcodes.GOTO, l3);
    mv.visitLabel(l2); // [int]
    mv.visitInsn(Opcodes.POP); // []
    mv.visitLabel(l3); // []
  }

  private static void skipSimpleField(
      MetadataClass fldType,
      int streamIdx,
      VarIndexTracker varTracker,
      boolean keepStream,
      MethodVisitor mv) {
    // stack: [stream]
    String fldTypeName = fldType.getName();
    switch (fldTypeName) {
      case "byte":
      case "boolean":
        {
          if (keepStream) {
            mv.visitInsn(Opcodes.DUP); // [stream, stream]
          }
          mv.visitMethodInsn(
              Opcodes.INVOKEVIRTUAL,
              Type.getInternalName(RecordingStream.class),
              "read",
              Type.getMethodDescriptor(Type.BYTE_TYPE),
              false); // [<stream>, byte]
          mv.visitInsn(Opcodes.POP); // [<stream>]
          return;
        }
      case "short":
      case "char":
      case "int":
      case "long":
        {
          if (keepStream) {
            mv.visitInsn(Opcodes.DUP); // [stream, stream]
          }
          mv.visitMethodInsn(
              Opcodes.INVOKEVIRTUAL,
              Type.getInternalName(RecordingStream.class),
              "readVarint",
              Type.getMethodDescriptor(Type.LONG_TYPE),
              false); // [<stream>, long]
          mv.visitInsn(Opcodes.POP2); // [<stream>]
          return;
        }
      case "float":
        {
          if (keepStream) {
            mv.visitInsn(Opcodes.DUP); // [stream, stream]
          }
          mv.visitMethodInsn(
              Opcodes.INVOKEVIRTUAL,
              Type.getInternalName(RecordingStream.class),
              "readFloat",
              Type.getMethodDescriptor(Type.FLOAT_TYPE),
              false); // [<stream>, float]
          mv.visitInsn(Opcodes.POP); // [<stream>]
          return;
        }
      case "double":
        {
          if (keepStream) {
            mv.visitInsn(Opcodes.DUP); // [stream, stream]
          }
          mv.visitMethodInsn(
              Opcodes.INVOKEVIRTUAL,
              Type.getInternalName(RecordingStream.class),
              "readDouble",
              Type.getMethodDescriptor(Type.DOUBLE_TYPE),
              false); // [<stream>, double]
          mv.visitInsn(Opcodes.POP2); // [<stream>]
          return;
        }
      case "java.lang.String":
        {
          if (keepStream) {
            mv.visitInsn(Opcodes.DUP); // [stream, stream]
          }
          mv.visitMethodInsn(
              Opcodes.INVOKESTATIC,
              Type.getInternalName(ParsingUtils.class),
              "skipUTF8",
              Type.getMethodDescriptor(Type.VOID_TYPE, Type.getType(RecordingStream.class)),
              false); // [<stream>]
          return;
        }
    }
    for (MetadataField fld : fldType.getFields()) {
      mv.visitInsn(Opcodes.DUP); // [stream, stream]
      addFieldSkipper(mv, fld, streamIdx, varTracker); // [stream]
    }
    if (!keepStream) {
      mv.visitInsn(Opcodes.POP); // []
    }
  }

  private static void handleArrayField(
      MetadataField fld,
      String className,
      int streamIdx,
      int metadataIdx,
      int lastVarIdx,
      TypedParserContext context,
      MethodVisitor mv) {
    // stack: [this, stream]
    int arrayCounterIdx = lastVarIdx + 1;
    int arraySizeIdx = arrayCounterIdx + 1;
    lastVarIdx = arraySizeIdx;

    String fldTypeName = fld.getType().getName();
    Type fldType = null;
    Type dataType = null;
    int arrayOpcode = 0;

    switch (fldTypeName) {
      case "byte":
      case "boolean":
        {
          fldType = fldTypeName.equals("byte") ? Type.BYTE_TYPE : Type.BOOLEAN_TYPE;
          arrayOpcode = fldTypeName.equals("byte") ? Opcodes.T_BYTE : Opcodes.T_BOOLEAN;
          dataType = Type.BYTE_TYPE;
          break;
        }
      case "short":
      case "char":
      case "int":
      case "long":
        {
          dataType = Type.LONG_TYPE;
          switch (fldTypeName) {
            case "short":
              {
                fldType = Type.SHORT_TYPE;
                arrayOpcode = Opcodes.T_SHORT;
                break;
              }
            case "char":
              {
                fldType = Type.CHAR_TYPE;
                arrayOpcode = Opcodes.T_CHAR;
                break;
              }
            case "int":
              {
                fldType = Type.INT_TYPE;
                arrayOpcode = Opcodes.T_INT;
                break;
              }
            case "long":
              {
                fldType = Type.LONG_TYPE;
                arrayOpcode = Opcodes.T_LONG;
                break;
              }
          }
          break;
        }
      case "float":
        {
          dataType = Type.FLOAT_TYPE;
          fldType = Type.FLOAT_TYPE;
          arrayOpcode = Opcodes.T_FLOAT;
          break;
        }
      case "double":
        {
          dataType = Type.DOUBLE_TYPE;
          fldType = Type.DOUBLE_TYPE;
          arrayOpcode = Opcodes.T_DOUBLE;
          break;
        }
    }
    if (fldType != null) {
      readIntoPrimitiveArray(
          mv,
          className,
          fld.getName(),
          fldType,
          arrayOpcode,
          dataType,
          streamIdx,
          arraySizeIdx,
          arrayCounterIdx);
    } else if (fldTypeName.equals("java.lang.String")) {
      readIntoStringArray(className, fld.getName(), streamIdx, arraySizeIdx, arrayCounterIdx, mv);
    } else {
      // fall-back to the registered deserializer
      Class<?> fldClz = context.getClassTargetType(fld.getType().getName());
      if (fldClz == null) {
        throw new RuntimeException("No class found for type: " + fld.getType().getName());
      }
      readIntoObjectArray(
          className,
          fld.getName(),
          fld.getType(),
          Type.getType(fldClz),
          fldClz,
          streamIdx,
          arraySizeIdx,
          arrayCounterIdx,
          metadataIdx,
          lastVarIdx,
          mv);
    }
  }

  private static void readIntoPrimitiveArray(
      MethodVisitor mv,
      String className,
      String fldName,
      Type fldType,
      int arrayType,
      Type dataType,
      int streamIdx,
      int arraySizeIdx,
      int arrayCounterIdx) {
    String operation = getPrimitiveReadOperation(fldType);
    // stack: [this, stream]
    Label l1 = new Label();
    Label l2 = new Label();
    mv.visitMethodInsn(
        Opcodes.INVOKEVIRTUAL,
        Type.getInternalName(RecordingStream.class),
        "readVarint",
        Type.getMethodDescriptor(Type.LONG_TYPE),
        false); // [this, long]
    mv.visitInsn(Opcodes.L2I); // [this, int]
    mv.visitInsn(Opcodes.DUP); // [this, int, int]
    mv.visitVarInsn(Opcodes.ISTORE, arraySizeIdx); // [this, int]
    mv.visitIntInsn(Opcodes.NEWARRAY, arrayType); // [this, array]
    mv.visitLdcInsn(0); // [this, array, int]
    mv.visitVarInsn(Opcodes.ISTORE, arrayCounterIdx); // [this, array]
    mv.visitLabel(l1);
    mv.visitVarInsn(Opcodes.ILOAD, arraySizeIdx); // [this, array, int]
    mv.visitVarInsn(Opcodes.ILOAD, arrayCounterIdx); // [this, array, int, int]
    mv.visitJumpInsn(Opcodes.IF_ICMPEQ, l2); // [this, array]
    mv.visitInsn(Opcodes.DUP); // [this, array, array]
    mv.visitVarInsn(Opcodes.ILOAD, arrayCounterIdx); // [this, array, array, int]
    mv.visitVarInsn(Opcodes.ALOAD, streamIdx); // [this, array, array, int, stream]
    mv.visitMethodInsn(
        Opcodes.INVOKEVIRTUAL,
        Type.getInternalName(RecordingStream.class),
        operation,
        Type.getMethodDescriptor(dataType),
        false); // [this, array, array, int, value]
    if (dataType.getSort() == Type.LONG && fldType.getSort() != Type.LONG) {
      // the value is read as a long varint, need to convert to the target type (int, short, char)
      mv.visitInsn(Opcodes.L2I); // [this, array, array, int, int_value]
    }
    mv.visitInsn(fldType.getOpcode(Opcodes.IASTORE)); // [this, array]
    mv.visitIincInsn(arrayCounterIdx, 1); // [this, array]
    mv.visitJumpInsn(Opcodes.GOTO, l1); // [this, array]
    mv.visitLabel(l2);
    mv.visitFieldInsn(Opcodes.PUTFIELD, className, fldName, "[" + fldType.getDescriptor()); // []
  }

  private static void readIntoStringArray(
      String className,
      String fldName,
      int streamIdx,
      int arraySizeIdx,
      int arrayCounterIdx,
      MethodVisitor mv) {
    // stack: [this, stream]
    Label l1 = new Label();
    Label l2 = new Label();
    mv.visitMethodInsn(
        Opcodes.INVOKEVIRTUAL,
        Type.getInternalName(RecordingStream.class),
        "readVarint",
        Type.getMethodDescriptor(Type.LONG_TYPE),
        false); // [this, long]
    mv.visitInsn(Opcodes.L2I); // [this, int]
    mv.visitInsn(Opcodes.DUP); // [this, int, int]
    mv.visitVarInsn(Opcodes.ISTORE, arraySizeIdx); // [this, int]
    mv.visitTypeInsn(
        Opcodes.ANEWARRAY, Type.getType(String.class).getInternalName()); // [this, array]
    mv.visitLdcInsn(0); // [this, array, int]
    mv.visitVarInsn(Opcodes.ISTORE, arrayCounterIdx); // [this, array]
    mv.visitLabel(l1);
    mv.visitVarInsn(Opcodes.ILOAD, arraySizeIdx); // [this, array, int]
    mv.visitVarInsn(Opcodes.ILOAD, arrayCounterIdx); // [this, array, int, int]
    mv.visitJumpInsn(Opcodes.IF_ICMPEQ, l2); // [this, array]
    mv.visitInsn(Opcodes.DUP); // [this, array, array]
    mv.visitVarInsn(Opcodes.ILOAD, arrayCounterIdx); // [this, array, array, int]
    mv.visitVarInsn(Opcodes.ALOAD, streamIdx); // [this, array, array, int, stream]
    mv.visitMethodInsn(
        Opcodes.INVOKEVIRTUAL,
        Type.getInternalName(RecordingStream.class),
        "readUTF8",
        Type.getMethodDescriptor(Type.getType(String.class)),
        false); // [this, string]
    mv.visitInsn(Opcodes.AASTORE); // [this, array]
    mv.visitIincInsn(arrayCounterIdx, 1); // [this, array]
    mv.visitJumpInsn(Opcodes.GOTO, l1); // [this, array]
    mv.visitLabel(l2);
    mv.visitFieldInsn(
        Opcodes.PUTFIELD,
        className,
        fldName,
        "[" + Type.getType(String.class).getDescriptor()); // []
  }

  private static void readIntoObjectArray(
      String className,
      String fldName,
      MetadataClass fldClassType,
      Type fldType,
      Class<?> fldClz,
      int streamIdx,
      int arraySizeIdx,
      int arrayCounterIdx,
      int metadataIdx,
      int lastVarIdx,
      MethodVisitor mv) {
    // stack: [this, stream]
    int deserializerIdx = lastVarIdx + 1;
    mv.visitVarInsn(Opcodes.ALOAD, metadataIdx); // [this, stream, metadata]
    mv.visitLdcInsn(fldClassType.getId()); // [this, stream, metadata, long]
    mv.visitMethodInsn(
        Opcodes.INVOKEINTERFACE,
        Type.getInternalName(MetadataLookup.class),
        "getClass",
        Type.getMethodDescriptor(Type.getType(MetadataClass.class), Type.LONG_TYPE),
        true); // [this, stream, mclass]
    mv.visitMethodInsn(
        Opcodes.INVOKEVIRTUAL,
        Type.getInternalName(MetadataClass.class),
        "getElementDeserializer",
        Type.getMethodDescriptor(Type.getType(Deserializer.class)),
        false); // [this, stream, deserializer]
    mv.visitVarInsn(Opcodes.ASTORE, deserializerIdx); // [this, stream]

    Label l1 = new Label();
    Label l2 = new Label();
    mv.visitMethodInsn(
        Opcodes.INVOKEVIRTUAL,
        Type.getInternalName(RecordingStream.class),
        "readVarint",
        Type.getMethodDescriptor(Type.LONG_TYPE),
        false); // [this, long]
    mv.visitInsn(Opcodes.L2I); // [this, int]
    mv.visitInsn(Opcodes.DUP); // [this, int, int]
    mv.visitVarInsn(Opcodes.ISTORE, arraySizeIdx); // [this, int]
    mv.visitTypeInsn(Opcodes.ANEWARRAY, fldType.getInternalName()); // [this, array]
    mv.visitLdcInsn(0); // [this, array, int]
    mv.visitVarInsn(Opcodes.ISTORE, arrayCounterIdx); // [this, array]
    mv.visitLabel(l1);
    mv.visitVarInsn(Opcodes.ILOAD, arraySizeIdx); // [this, array, int]
    mv.visitJumpInsn(Opcodes.IFEQ, l2); // [this, array]
    mv.visitInsn(Opcodes.DUP); // [this, array, array]
    mv.visitVarInsn(Opcodes.ILOAD, arrayCounterIdx); // [this, array, array, int]
    mv.visitVarInsn(Opcodes.ALOAD, deserializerIdx); // [this, array, array, int, deserializer]
    mv.visitVarInsn(Opcodes.ALOAD, streamIdx); // [this, array, array, int, deserializer,  stream]
    mv.visitMethodInsn(
        Opcodes.INVOKEVIRTUAL,
        Type.getInternalName(Deserializer.class),
        "deserialize",
        Type.getMethodDescriptor(Type.getType(Object.class), Type.getType(RecordingStream.class)),
        false); // [this, obj]
    mv.visitTypeInsn(Opcodes.CHECKCAST, fldType.getInternalName()); // [this, fldval]
    mv.visitInsn(Opcodes.AASTORE); // [this, array]
    mv.visitIincInsn(arrayCounterIdx, 1); // [this, array]
    mv.visitIincInsn(arraySizeIdx, -1); // [this, array]
    mv.visitJumpInsn(Opcodes.GOTO, l1); // [this, array]
    mv.visitLabel(l2);
    mv.visitFieldInsn(Opcodes.PUTFIELD, className, fldName, "[" + fldType.getDescriptor()); // []
  }

  private static String getPrimitiveReadOperation(Type type) {
    switch (type.getSort()) {
      case Type.BYTE:
      case Type.BOOLEAN:
        return "read";
      case Type.SHORT:
      case Type.CHAR:
      case Type.INT:
      case Type.LONG:
        return "readVarint";
      case Type.FLOAT:
        return "readFloat";
      case Type.DOUBLE:
        return "readDouble";
      default:
        throw new RuntimeException("Unexpected type: " + type.getDescriptor());
    }
  }

  private static void handleSimpleField(
      MetadataField fld,
      String className,
      int metadataIdx,
      int lastVarIdx,
      TypedParserContext context,
      MethodVisitor mv) {
    // stack: [this, stream]);
    String fldTypeName = fld.getType().getName();
    switch (fldTypeName) {
      case "byte":
      case "boolean":
        {
          mv.visitMethodInsn(
              Opcodes.INVOKEVIRTUAL,
              Type.getInternalName(RecordingStream.class),
              "read",
              Type.getMethodDescriptor(Type.BYTE_TYPE),
              false); // [this, int]
          mv.visitFieldInsn(
              Opcodes.PUTFIELD,
              className,
              fld.getName(),
              fld.getType().getName().equals("byte")
                  ? Type.BYTE_TYPE.getDescriptor()
                  : Type.BOOLEAN_TYPE.getDescriptor()); // []
          break;
        }
      case "short":
      case "char":
      case "int":
      case "long":
        {
          mv.visitMethodInsn(
              Opcodes.INVOKEVIRTUAL,
              Type.getInternalName(RecordingStream.class),
              "readVarint",
              Type.getMethodDescriptor(Type.LONG_TYPE),
              false); // [this, long]
          switch (fldTypeName) {
            case "short":
              {
                mv.visitInsn(Opcodes.L2I); // [this, int]
                mv.visitFieldInsn(
                    Opcodes.PUTFIELD,
                    className,
                    fld.getName(),
                    Type.SHORT_TYPE.getDescriptor()); // []
                break;
              }
            case "char":
              {
                mv.visitInsn(Opcodes.L2I); // [this, int]
                mv.visitFieldInsn(
                    Opcodes.PUTFIELD,
                    className,
                    fld.getName(),
                    Type.CHAR_TYPE.getDescriptor()); // []
                break;
              }
            case "int":
              {
                mv.visitInsn(Opcodes.L2I); // [this, int]
                mv.visitFieldInsn(
                    Opcodes.PUTFIELD,
                    className,
                    fld.getName(),
                    Type.INT_TYPE.getDescriptor()); // []
                break;
              }
            case "long":
              {
                mv.visitFieldInsn(
                    Opcodes.PUTFIELD,
                    className,
                    fld.getName(),
                    Type.LONG_TYPE.getDescriptor()); // []
                break;
              }
          }
          break;
        }
      case "float":
        {
          mv.visitMethodInsn(
              Opcodes.INVOKEVIRTUAL,
              Type.getInternalName(RecordingStream.class),
              "readFloat",
              Type.getMethodDescriptor(Type.FLOAT_TYPE),
              false); // [this, float]
          mv.visitFieldInsn(
              Opcodes.PUTFIELD, className, fld.getName(), Type.FLOAT_TYPE.getDescriptor()); // []
          break;
        }
      case "double":
        {
          mv.visitMethodInsn(
              Opcodes.INVOKEVIRTUAL,
              Type.getInternalName(RecordingStream.class),
              "readDouble",
              Type.getMethodDescriptor(Type.DOUBLE_TYPE),
              false); // [this, double]
          mv.visitFieldInsn(
              Opcodes.PUTFIELD, className, fld.getName(), Type.DOUBLE_TYPE.getDescriptor()); // []
          break;
        }
      case "java.lang.String":
        mv.visitMethodInsn(
            Opcodes.INVOKEVIRTUAL,
            Type.getInternalName(RecordingStream.class),
            "readUTF8",
            Type.getMethodDescriptor(Type.getType(String.class)),
            false); // [this, string]
        mv.visitFieldInsn(
            Opcodes.PUTFIELD,
            className,
            fld.getName(),
            Type.getType(String.class).getDescriptor()); // []
        break;
      default:
        {
          // fall-back to the metadata deserializer
          Class<?> fldClz = context.getClassTargetType(fldTypeName);
          mv.visitVarInsn(Opcodes.ALOAD, metadataIdx); // [this, stream, metadata]
          mv.visitLdcInsn(fld.getType().getId()); // [this, stream, metadata, long]
          mv.visitMethodInsn(
              Opcodes.INVOKEINTERFACE,
              Type.getInternalName(MetadataLookup.class),
              "getClass",
              Type.getMethodDescriptor(Type.getType(MetadataClass.class), Type.LONG_TYPE),
              true); // [this, stream, mclass]
          mv.visitMethodInsn(
              Opcodes.INVOKEVIRTUAL,
              Type.getInternalName(MetadataClass.class),
              "getDeserializer",
              Type.getMethodDescriptor(Type.getType(Deserializer.class)),
              false); // [this, stream, deserializer]
          mv.visitInsn(Opcodes.SWAP); // [this, deserializer, stream]
          mv.visitMethodInsn(
              Opcodes.INVOKEVIRTUAL,
              Type.getInternalName(Deserializer.class),
              "deserialize",
              Type.getMethodDescriptor(
                  Type.getType(Object.class), Type.getType(RecordingStream.class)),
              false); // [this, value]
          mv.visitTypeInsn(Opcodes.CHECKCAST, Type.getInternalName(fldClz)); // [this, fldval]
          mv.visitFieldInsn(
              Opcodes.PUTFIELD, className, fld.getName(), Type.getDescriptor(fldClz)); // []
        }
    }
  }

  static void prepareConstructor(
      ClassVisitor cv,
      String clzName,
      MetadataClass clz,
      List<MetadataField> allFields,
      Set<MetadataField> appliedFields,
      TypedParserContext context) {
    MethodVisitor mv =
        cv.visitMethod(
            Opcodes.ACC_PUBLIC,
            "<init>",
            Type.getMethodDescriptor(Type.VOID_TYPE, Type.getType(RecordingStream.class)),
            null,
            null);
    mv.visitCode();
    int contextIdx = 2;
    int metadataIdx = 3;
    int lastVarIdx = metadataIdx; // guard
    VarIndexTracker varTracker = new VarIndexTracker(metadataIdx);

    mv.visitVarInsn(Opcodes.ALOAD, 0);
    mv.visitMethodInsn(
        Opcodes.INVOKESPECIAL,
        Type.getInternalName(Object.class),
        "<init>",
        Type.getMethodDescriptor(Type.VOID_TYPE),
        false);
    // store context field
    mv.visitVarInsn(Opcodes.ALOAD, 0); // [this]
    mv.visitVarInsn(Opcodes.ALOAD, 1); // [this, stream]
    mv.visitMethodInsn(
        Opcodes.INVOKEVIRTUAL,
        Type.getInternalName(RecordingStream.class),
        "getContext",
        Type.getMethodDescriptor(Type.getType(ParserContext.class)),
        false); // [this, ctx]
    mv.visitTypeInsn(
        Opcodes.CHECKCAST, Type.getInternalName(TypedParserContext.class)); // [this, ctx]
    mv.visitInsn(Opcodes.DUP); // [this, ctx, ctx]
    mv.visitVarInsn(Opcodes.ASTORE, contextIdx); // [this, ctx]
    mv.visitInsn(Opcodes.DUP); // [this, ctx, ctx]
    mv.visitMethodInsn(
        Opcodes.INVOKEVIRTUAL,
        Type.getInternalName(TypedParserContext.class),
        "getMetadataLookup",
        Type.getMethodDescriptor(Type.getType(MetadataLookup.class)),
        false); // [this, ctx, metadata]
    mv.visitVarInsn(Opcodes.ASTORE, metadataIdx); // [this, ctx]
    mv.visitFieldInsn(
        Opcodes.PUTFIELD,
        clzName.replace('.', '/'),
        "context",
        Type.getDescriptor(TypedParserContext.class)); // []

    for (MetadataField fld : allFields) {
      if (!appliedFields.contains(fld)) {
        // skip
        mv.visitVarInsn(Opcodes.ALOAD, 1); // [stream]
        addFieldSkipper(mv, fld, 1, varTracker); // []
        continue;
      }
      mv.visitVarInsn(Opcodes.ALOAD, 0); // [this]
      mv.visitVarInsn(Opcodes.ALOAD, 1); // [this, stream]
      addFieldLoader(mv, fld, clzName.replace('.', '/'), 1, metadataIdx, lastVarIdx, context); // []
    }
    mv.visitInsn(Opcodes.RETURN);
    mv.visitMaxs(0, 0);
    mv.visitEnd();
  }

  static void prepareFactory(ClassVisitor cv, String clzInternalName) {
    // public static Object create(RecordingStream stream) { return new <clz>(stream); }
    MethodVisitor mv =
        cv.visitMethod(
            Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
            "create",
            Type.getMethodDescriptor(
                Type.getType(Object.class), Type.getType(RecordingStream.class)),
            null,
            null);
    mv.visitCode();
    mv.visitTypeInsn(Opcodes.NEW, clzInternalName);
    mv.visitInsn(Opcodes.DUP);
    mv.visitVarInsn(Opcodes.ALOAD, 0);
    mv.visitMethodInsn(
        Opcodes.INVOKESPECIAL,
        clzInternalName,
        "<init>",
        Type.getMethodDescriptor(Type.VOID_TYPE, Type.getType(RecordingStream.class)),
        false);
    mv.visitInsn(Opcodes.ARETURN);
    mv.visitMaxs(0, 0);
    mv.visitEnd();
  }

  static void prepareSkipHandler(ClassVisitor cv, MetadataClass clz) {
    MethodVisitor mv =
        cv.visitMethod(
            Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
            "skip",
            Type.getMethodDescriptor(Type.VOID_TYPE, Type.getType(RecordingStream.class)),
            null,
            null);
    mv.visitCode();
    int streamIdx = 0;
    VarIndexTracker varTracker = new VarIndexTracker(streamIdx);

    for (MetadataField fld : clz.getFields()) {
      mv.visitVarInsn(Opcodes.ALOAD, streamIdx); // [stream]
      addFieldSkipper(mv, fld, streamIdx, varTracker); // []
    }
    mv.visitInsn(Opcodes.RETURN);
    try {
      mv.visitMaxs(0, 0);
    } catch (Throwable t) {
      t.printStackTrace();
    }
    mv.visitEnd();
  }

  /**
   * Implements an accessor of a field this class reads but could not generate for the accessor's
   * declared type (a narrowing primitive, a raw accessor not returning {@code long}, an object type
   * with no generated class): it throws, naming the accessor and the field, when called. It was
   * left unimplemented, and called it threw {@code AbstractMethodError}. Generation does not fail
   * here, so a parse that never calls the accessor still runs.
   */
  static void prepareUnreadableAccessor(
      Method m, String jfrType, MetadataField field, Class<?> target, ClassVisitor cv) {
    String message =
        target.getName()
            + "."
            + m.getName()
            + "() declares "
            + m.getReturnType().getTypeName()
            + ", which the runtime-generated class cannot return for JFR field "
            + jfrType
            + "."
            + field.getName()
            + " (stored as "
            + (field.hasConstantPool() ? "a constant pool reference to " : "")
            + field.getType().getName()
            + (field.getDimension() > 0 ? "[]" : "")
            + ")";
    MethodVisitor mv =
        cv.visitMethod(Opcodes.ACC_PUBLIC, m.getName(), Type.getMethodDescriptor(m), null, null);
    mv.visitCode();
    mv.visitTypeInsn(Opcodes.NEW, Type.getInternalName(IllegalStateException.class));
    mv.visitInsn(Opcodes.DUP);
    mv.visitLdcInsn(message);
    mv.visitMethodInsn(
        Opcodes.INVOKESPECIAL,
        Type.getInternalName(IllegalStateException.class),
        "<init>",
        "(Ljava/lang/String;)V",
        false);
    mv.visitInsn(Opcodes.ATHROW);
    mv.visitMaxs(0, 0);
    mv.visitEnd();
  }

  static void prepareEmptyMethod(Method m, ClassVisitor cv) {
    MethodVisitor mv =
        cv.visitMethod(Opcodes.ACC_PUBLIC, m.getName(), Type.getMethodDescriptor(m), null, null);
    mv.visitCode();
    Type retType = Type.getReturnType(m);
    if (retType.getSort() == Type.ARRAY) {
      mv.visitInsn(Opcodes.ACONST_NULL);
      mv.visitInsn(Opcodes.ARETURN);
    } else {
      switch (retType.getSort()) {
        case Type.VOID:
          mv.visitInsn(Opcodes.RETURN);
          break;
        case Type.OBJECT:
          mv.visitInsn(Opcodes.ACONST_NULL);
          mv.visitInsn(Opcodes.ARETURN);
          break;
        case Type.BYTE:
        case Type.BOOLEAN:
        case Type.SHORT:
        case Type.CHAR:
        case Type.INT:
          mv.visitLdcInsn(0);
          mv.visitInsn(Opcodes.IRETURN);
          break;
        case Type.LONG:
          mv.visitLdcInsn(0L);
          mv.visitInsn(Opcodes.LRETURN);
          break;
        case Type.FLOAT:
          mv.visitLdcInsn(0.0f);
          mv.visitInsn(Opcodes.FRETURN);
          break;
        case Type.DOUBLE:
          mv.visitLdcInsn(0.0d);
          mv.visitInsn(Opcodes.DRETURN);
          break;
        default:
          throw new RuntimeException("Unsupported type: " + retType);
      }
    }

    mv.visitMaxs(0, 0);
    mv.visitEnd();
  }

  /**
   * Resolves a deserializer for the given metadata class, using primitive lookup for primitive
   * types and bytecode generation for complex types.
   */
  private static Deserializer<?> resolveDeserializer(MetadataClass clazz) {
    if (clazz.isPrimitive()) {
      return Deserializer.forPrimitive(clazz.getName());
    }
    try {
      return generateDeserializer(clazz);
    } catch (JafarSerializationException e) {
      throw new RuntimeException("Failed to generate deserializer for " + clazz.getName(), e);
    }
  }

  /**
   * Generates a simple deserializer for a simple type that reads and returns the single field
   * value, unwrapping the simple type wrapper.
   *
   * <p>Simple types are JFR types marked with {@code isSimpleType()=true} that contain exactly one
   * field. They act as transparent wrappers around their single field value. For example,
   * jdk.types.Symbol is a simple type containing a single "string" field.
   *
   * <p><b>Nested Simple Types:</b> This method handles arbitrarily nested simple types through
   * recursion. When {@code resolveDeserializer(fieldType)} is called on line 1379, if the field
   * type is also a simple type, it will recursively call this method again, creating a chain of
   * deserializers that unwrap all layers:
   *
   * <pre>
   * Example: SimpleType1 → SimpleType2 → String
   * - resolveDeserializer(SimpleType1) calls generateSimpleTypeDeserializer(SimpleType1)
   * - Which calls resolveDeserializer(SimpleType2) for the single field
   * - Which calls generateSimpleTypeDeserializer(SimpleType2)
   * - Which calls resolveDeserializer(String) for its single field
   * - Final result: reading SimpleType1 directly returns the String value
   * </pre>
   *
   * <p>Real-world example: jdk.types.Method.name is of type jdk.types.Symbol (simple type with one
   * "string" field). When deserializing Method.name, this creates a Symbol deserializer that
   * unwraps to return the String directly.
   *
   * @param <T> the type to deserialize
   * @param clz the metadata class representing the simple type
   * @param singleField the single field of the simple type
   * @return a deserializer that reads and returns the single field value, recursively unwrapping
   *     nested simple types
   */
  @SuppressWarnings("unchecked")
  private static <T> Deserializer<T> generateSimpleTypeDeserializer(
      MetadataClass clz, MetadataField singleField) {
    // Get the deserializer for the single field type
    // IMPORTANT: If fieldType is also a simple type, resolveDeserializer() will recursively
    // call generateDeserializer(), creating a chain that unwraps all nested simple types
    MetadataClass fieldType = singleField.getType();
    Deserializer<?> fieldDeserializer = resolveDeserializer(fieldType);

    // Return a deserializer that just reads the single field value
    return (Deserializer<T>)
        new Deserializer<Object>() {
          @Override
          public void skip(RecordingStream stream) throws Exception {
            fieldDeserializer.skip(stream);
          }

          @Override
          public Object deserialize(RecordingStream stream) throws Exception {
            // Simple type is transparent - just read and return the single field value
            // For nested simple types, this recursively unwraps all layers
            return fieldDeserializer.deserialize(stream);
          }
        };
  }

  @SuppressWarnings("unchecked")
  public static <T> Deserializer<T> generateDeserializer(MetadataClass clz)
      throws JafarSerializationException {
    ParserContext ctx = clz.getContext();
    if (!(ctx instanceof TypedParserContext)) {
      throw new JafarSerializationException("Invalid parser context type", clz.getName());
    }
    TypedParserContext context = (TypedParserContext) ctx;
    Class<T> target = (Class<T>) context.getClassTargetType(clz.getName());
    if (target != null && !target.isInterface()) {
      throw new RuntimeException("Unsupported type: " + clz.getName());
    }
    if (target == null) {
      // For simple types, generate a deserializer that reads all fields and returns the single
      // field value
      if (clz.isSimpleType() && clz.getFields().size() == 1) {
        MetadataField singleField = clz.getFields().get(0);
        return generateSimpleTypeDeserializer(clz, singleField);
      }
      // No target mapping requested; generate a skipper-only deserializer
      return new Deserializer.Generated<>(null, null, TypeSkipper.createSkipper(clz));
    }
    String origClzName = target != null ? target.getName() : clz.getName();
    String origSimpleName = target != null ? target.getSimpleName() : clz.getSimpleName();
    String clzName =
        CodeGenerator.class.getPackage().getName()
            + "."
            + (target != null ? target.getSimpleName() : clz.getSimpleName())
            + "$"
            + CLASS_COUNTER.incrementAndGet();
    // generate handler class
    // Every method emitted, as name + descriptor: an interface method is implemented only by a
    // method of the same descriptor, so a method of the accessor's name but another type (a
    // narrowing int accessor generated as ()J) leaves it unimplemented.
    Set<String> emitted = new HashSet<>();
    ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
    ClassVisitor cw =
        new ClassVisitor(Opcodes.ASM9, writer) {
          @Override
          public MethodVisitor visitMethod(
              int access, String name, String descriptor, String signature, String[] exceptions) {
            emitted.add(name + descriptor);
            return super.visitMethod(access, name, descriptor, signature, exceptions);
          }
        };
    // Generate classes compatible with Java 8+ to support running on JDK 8
    // while still being usable on newer JDKs.
    cw.visit(
        Opcodes.V1_8,
        Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL,
        clzName.replace('.', '/'),
        null,
        "java/lang/Object",
        target != null ? new String[] {origClzName.replace('.', '/')} : null);
    cw.visitField(
            Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL,
            "context",
            Type.getDescriptor(TypedParserContext.class),
            null,
            null)
        .visitEnd();

    Map<String, Set<FieldMapping>> fieldMap = new HashMap<>();
    Set<String> usedAttributes = collectUsedAttributes(target, fieldMap);

    Deque<MetadataClass> stack = new ArrayDeque<>();
    stack.push(clz);
    // TODO ignore inheritence for now
    //                        while (true) {
    //                            MetadataClass superMd = context.getMetadataLookup().;
    //                            String superName = mdClass.getSuperType();
    //                            if (superName != null) {
    //
    // stack.push(context.getMetadataLookup().getClass(mdClass.getId()));
    //                            } else {
    //                                break;
    //                            }
    //                        }

    List<MetadataField> allFields = new ArrayList<>();
    // The fields this class reads, by identity: MetadataField.equals is structural (type id,
    // pool flag, dimension, declaring type) and ignores the name, so in a HashSet reading
    // jdk.ExecutionSample.sampledThread counted eventThread (also a pooled java.lang.Thread) as
    // read, and the constructor stored it into an eventThread_ref no accessor had declared.
    Set<MetadataField> appliedFields = Collections.newSetFromMap(new IdentityHashMap<>());
    // accessor name -> the JFR field it reads, for the message of an accessor left unimplemented
    Map<String, MetadataField> accessorFields = new HashMap<>();

    while (!stack.isEmpty()) {
      MetadataClass current = stack.pop();
      if (target != null) {
        for (MetadataField field : current.getFields()) {
          String fieldName = field.getName().replace('.', '_');
          allFields.add(field);
          if (usedAttributes.contains(fieldName)) {
            appliedFields.add(field);
          }
          Set<FieldMapping> mappings = fieldMap.get(fieldName);
          if (mappings == null) {
            // No accessor reads this field: the constructor skips it, so nothing is generated for
            // it. A getter named after the field used to be, and it collided with an accessor of
            // that name reading another field (@JfrField("bytecodeIndex") int lineNumber():
            // ClassFormatError, duplicate method name), or replaced an interface's default method.
            continue;
          }

          // A simple type is read as the value it wraps (a jdk.types.Symbol as its String),
          // unless an accessor of this field declares the interface registered for one of its
          // layers: PState state() for a pooled jdk.types.ThreadState. Then the field is of that
          // interface, as in the build-time handlers, and its pool decodes into it
          // (generateDeserializer with that target). Unwrapping it too generated state()
          // returning String, which does not implement PState state(): AbstractMethodError.
          MetadataClass fldType = field.getType();
          Class<?> simpleTypeTarget = null;
          while (fldType.isSimpleType()) {
            Class<?> registered = context.getClassTargetType(fldType.getName());
            if (registered != null
                && declaresAccessorOf(target, fieldName, fieldMap.get(fieldName), registered)) {
              simpleTypeTarget = registered;
              break;
            }
            List<MetadataField> fl = fldType.getFields();
            fldType = fl.get(0).getType();
          }

          String fldTypeNameResolved = fldType.getName();
          Class<?> fldClz;
          if (simpleTypeTarget != null) {
            fldClz = simpleTypeTarget;
          } else {
            switch (fldTypeNameResolved) {
              case "byte":
                fldClz = byte.class;
                break;
              case "boolean":
                fldClz = boolean.class;
                break;
              case "short":
                fldClz = short.class;
                break;
              case "char":
                fldClz = char.class;
                break;
              case "int":
                fldClz = int.class;
                break;
              case "long":
                fldClz = long.class;
                break;
              case "float":
                fldClz = float.class;
                break;
              case "double":
                fldClz = double.class;
                break;
              case "java.lang.String":
                fldClz = String.class;
                break;
              default:
                fldClz = context.getClassTargetType(fldTypeNameResolved);
            }
          }
          boolean withConstantPool = field.hasConstantPool();
          // Several accessors may read one JFR field. A fixed order (FieldMapping has identity
          // equality, so the set's order varies by run): what is emitted once per field must not
          // depend on which accessor comes first. jafar-processor reads such a field once per
          // accessor instead, each as a field of its own (doc/agents/Architecture.md).
          // One mapping per accessor: getMethods() lists a method declared by two superinterfaces
          // twice, and two mappings of one method emitted it twice (duplicate method name).
          Map<String, FieldMapping> byAccessor = new HashMap<>();
          for (FieldMapping mapping : mappings) {
            byAccessor.putIfAbsent(mapping.method() + (mapping.raw() ? "#raw" : ""), mapping);
          }
          List<FieldMapping> ordered = new ArrayList<>(byAccessor.values());
          ordered.sort(Comparator.comparing(FieldMapping::method).thenComparing(FieldMapping::raw));
          requireOneTypePerField(target, field, fieldName, fldClz, withConstantPool, ordered);
          boolean generateRefField = true;
          boolean generatePoolCache = true;
          boolean generateField = true;
          for (FieldMapping mapping : ordered) {
            if (withConstantPool) {
              boolean isArray = field.getDimension() > 0;
              if (mapping.raw() && isArray) {
                throw new RuntimeException("CP identity is not supported for arrays");
              }
              // Use the field's type ID for constant pool lookup
              // For simple types, the CP is under the simple type's ID,
              // but the deserializer reads only the inner field value
              handleFieldRef(
                  cw,
                  clzName,
                  field.getType().getId(),
                  isArray,
                  fldClz,
                  fieldName,
                  mapping,
                  generateRefField,
                  generatePoolCache && !mapping.raw(),
                  field);
              // handleFieldRef declares <field>_ref unless it returned early (an object accessor of
              // a type with no generated class, fldClz == null): a raw accessor after it still
              // needs the field (NoSuchFieldError otherwise, once accessors had a fixed order).
              if (mapping.raw() || fldClz != null) {
                generateRefField = false;
              }
              if (!mapping.raw()) {
                generatePoolCache = false;
              }
            } else {
              if (mapping.raw()) {
                throw new RuntimeException("Field " + fieldName + " is not a constant pool entry");
              }
              handleField(
                  cw,
                  clzName,
                  field.getDimension() > 0,
                  fldClz,
                  fieldName,
                  mapping.method(),
                  mapping.expectedReturnType(),
                  generateField);
              generateField = false;
            }
            accessorFields.putIfAbsent(mapping.method(), field);
          }
        }

        prepareConstructor(cw, clzName, current, allFields, appliedFields, context);
      }
      prepareSkipHandler(cw, current);
      ;
    }
    if (target != null) {
      // getMethods() of an interface lists its superinterfaces' methods too. A default method is
      // left to the interface, as the build-time handlers do: an empty method replaced it, so a
      // @JfrIgnore default returned 0 or null.
      for (Method m : target.getMethods()) {
        if (m.isDefault()
            || Modifier.isStatic(m.getModifiers())
            || emitted.contains(m.getName() + Type.getMethodDescriptor(m))) {
          continue;
        }
        // an accessor takes no parameters: foo(int) next to an accessor foo() is not one
        MetadataField read = m.getParameterCount() == 0 ? accessorFields.get(m.getName()) : null;
        if (read != null) {
          prepareUnreadableAccessor(m, clz.getName(), read, target, cw);
        } else {
          // no such field in this recording: the accessor returns the type's default value
          prepareEmptyMethod(m, cw);
        }
      }
      // add factory method returning the created instance
      prepareFactory(cw, clzName.replace('.', '/'));
      cw.visitEnd();
    }
    byte[] classData = writer.toByteArray();

    Path debugPath = null;
    if (log.isDebugEnabled()) {
      debugPath = Paths.get("/tmp/" + origSimpleName + ".class");
      try {
        Files.write(debugPath, classData);
      } catch (Exception e) {
        log.warn("Failed to write debug bytecode to {}", debugPath, e);
        debugPath = null;
      }
    }

    try {
      // Define the class using the best available strategy for the current JDK
      Class<?> implClz;
      try {
        if (target != null && !visibleToParser(target)) {
          // The class implements the interface, so its loader must see it: CodeGenerator's
          // loader does not (a plugin's or a deployment's child loader), see BridgeLoader.
          if (log.isDebugEnabled()) {
            log.debug("Generating typed class for {} in a bridge class loader", target.getName());
          }
          implClz = BridgeLoader.of(target.getClassLoader()).define(clzName, classData);
        } else {
          ClassDefiner definer = ClassDefiners.best();
          if (log.isDebugEnabled()) {
            log.debug("Generating typed class using definer: {}", definer.name());
          }
          implClz = definer.define(classData, CodeGenerator.class);
        }
      } catch (Throwable t) {
        throw new Exception(t);
      }

      MethodHandle createHandle = null;
      if (target != null) {
        Method mCreate = implClz.getDeclaredMethod("create", RecordingStream.class);
        mCreate.setAccessible(true);
        createHandle = MethodHandles.lookup().unreflect(mCreate);
      }

      Method mSkip = implClz.getDeclaredMethod("skip", RecordingStream.class);
      mSkip.setAccessible(true);
      MethodHandle skipHandle = MethodHandles.lookup().unreflect(mSkip);

      return new Deserializer.Generated<>(createHandle, skipHandle, TypeSkipper.createSkipper(clz));
    } catch (Exception e) {
      log.error(
          "Failed to load generated handler class for {}, bytecode can be found at {}",
          clz,
          debugPath,
          e);
      if (debugPath != null) {
        throw JafarSerializationException.bytecodeGenerationFailed(clz.getName(), debugPath, e);
      } else {
        throw JafarSerializationException.bytecodeGenerationFailed(clz.getName(), e);
      }
    }
  }

  /**
   * Fails generation, naming the accessors, when several accessors of one JFR field declare types
   * the one generated field cannot serve: every accessor of a field returns the field's class
   * ({@code fldClz}), or, for an inline primitive field, a wider primitive. Such an interface used
   * to fail defining the class (duplicate field); without this check it would define, and the
   * accessor whose type differs would fail when called (AbstractMethodError, or ClassCastException
   * from the pool). A single accessor is not checked here.
   */
  private static void requireOneTypePerField(
      Class<?> target,
      MetadataField field,
      String fieldName,
      Class<?> fldClz,
      boolean pooled,
      List<FieldMapping> mappings)
      throws JafarSerializationException {
    List<FieldMapping> accessors = new ArrayList<>();
    for (FieldMapping mapping : mappings) {
      if (!mapping.raw() && mapping.expectedReturnType() != null) {
        accessors.add(mapping);
      }
    }
    if (accessors.size() < 2 || fldClz == null) {
      return;
    }
    boolean isArray = field.getDimension() > 0;
    for (FieldMapping mapping : accessors) {
      Class<?> declared = mapping.expectedReturnType();
      Class<?> element = declared.isArray() ? declared.getComponentType() : declared;
      boolean fits =
          declared.isArray() == isArray
              && (element == fldClz
                  || (!pooled && !isArray && isPrimitiveWidening(fldClz, element)));
      if (!fits) {
        StringBuilder names = new StringBuilder();
        for (FieldMapping m : accessors) {
          names
              .append(names.length() == 0 ? "" : ", ")
              .append(m.expectedReturnType().getSimpleName())
              .append(' ')
              .append(m.method())
              .append("()");
        }
        throw new JafarSerializationException(
            target.getName()
                + ": accessors "
                + names
                + " all read JFR field '"
                + field.getName()
                + "', which is generated once, as "
                + (isArray ? fldClz.getSimpleName() + "[]" : fldClz.getSimpleName())
                + "; "
                + mapping.method()
                + "() cannot return it. Declare one type for the field's accessors"
                + (pooled ? "" : " (or a wider primitive)"),
            field.getName());
      }
    }
  }

  /**
   * Whether an accessor of {@code fieldName} in {@code target} (by its mappings, or by the field's
   * own name when it has none) returns a type that {@code registered} implements, or an array of
   * one.
   */
  private static boolean declaresAccessorOf(
      Class<?> target, String fieldName, Set<FieldMapping> mappings, Class<?> registered) {
    Set<String> names = new HashSet<>();
    if (mappings == null) {
      names.add(fieldName);
    } else {
      for (FieldMapping mapping : mappings) {
        if (!mapping.raw()) {
          names.add(mapping.method());
        }
      }
    }
    for (Method m : target.getMethods()) {
      if (m.getParameterCount() != 0 || !names.contains(m.getName())) {
        continue;
      }
      Class<?> returned = m.getReturnType();
      if (returned.isArray()) {
        returned = returned.getComponentType();
      }
      if (returned.isInterface() && returned.isAssignableFrom(registered)) {
        return true;
      }
    }
    return false;
  }

  /** Whether {@code CodeGenerator}'s class loader resolves {@code type} to that same class. */
  private static boolean visibleToParser(Class<?> type) {
    try {
      return Class.forName(type.getName(), false, CodeGenerator.class.getClassLoader()) == type;
    } catch (ClassNotFoundException | LinkageError e) {
      return false;
    }
  }

  /**
   * Defines a runtime class implementing an interface {@code CodeGenerator}'s loader cannot see, or
   * sees as another class. The parser's classes (and the JDK's) resolve through its parent, {@code
   * CodeGenerator}'s loader, to the ones the generated code was written against; everything else,
   * the interface and the types it returns, through the interface's loader first. Generated code
   * uses only public members of the parser, so a class defined here needs no access to its package.
   *
   * <p>One per interface loader, held weakly both ways: the classes defined here keep it alive, and
   * it does not keep the interface's loader alive once they are gone. Their deserializers stay out
   * of the JVM-wide handler cache ({@code MetadataClass.bindDeserializer}), which would.
   */
  static final class BridgeLoader extends ClassLoader {
    private static final Map<ClassLoader, WeakReference<BridgeLoader>> BRIDGES =
        new WeakHashMap<>();

    static {
      registerAsParallelCapable();
    }

    private final ClassLoader interfaceLoader;

    private BridgeLoader(ClassLoader interfaceLoader) {
      super(CodeGenerator.class.getClassLoader());
      this.interfaceLoader = interfaceLoader;
    }

    static BridgeLoader of(ClassLoader interfaceLoader) {
      synchronized (BRIDGES) {
        WeakReference<BridgeLoader> ref = BRIDGES.get(interfaceLoader);
        BridgeLoader bridge = ref == null ? null : ref.get();
        if (bridge == null) {
          bridge = new BridgeLoader(interfaceLoader);
          BRIDGES.put(interfaceLoader, new WeakReference<>(bridge));
        }
        return bridge;
      }
    }

    /**
     * The interface's loader first, so a child-first loader's own copy of the interface (and of the
     * types it returns) is the one implemented, even when the parser's loader has another copy; the
     * parent first only for the JDK and the parser's own packages, which the generated code was
     * written against.
     */
    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
      synchronized (getClassLoadingLock(name)) {
        Class<?> c = findLoadedClass(name);
        if (c == null) {
          ClassLoader first = parserOrPlatform(name) ? getParent() : interfaceLoader;
          ClassLoader second = first == interfaceLoader ? getParent() : interfaceLoader;
          try {
            c = first.loadClass(name);
          } catch (ClassNotFoundException e) {
            c = second.loadClass(name);
          }
        }
        if (resolve) {
          resolveClass(c);
        }
        return c;
      }
    }

    private static boolean parserOrPlatform(String name) {
      return name.startsWith("java.")
          || name.startsWith("javax.")
          || name.startsWith("jdk.")
          || name.startsWith("sun.")
          || name.startsWith("io.jafar.parser.api.")
          || name.startsWith("io.jafar.parser.impl.")
          || name.startsWith("io.jafar.parser.internal_api.");
    }

    Class<?> define(String name, byte[] bytes) {
      return defineClass(name, bytes, 0, bytes.length);
    }
  }

  private static Set<String> collectUsedAttributes(
      Class<?> clz, Map<String, Set<FieldMapping>> fieldToMethodMap) {
    Set<String> usedAttributes = new HashSet<>();
    Class<?> c = clz;
    while (c != null) {
      usedAttributes.addAll(
          Arrays.stream(c.getMethods())
              // Accessors only, as jafar-processor takes them: a default method is the interface's
              // own code, so it is never bound to a field, @JfrIgnore or not; nor is a static
              // method or one taking parameters.
              .filter(
                  m ->
                      m.getAnnotation(JfrIgnore.class) == null
                          && !m.isDefault()
                          && !Modifier.isStatic(m.getModifiers())
                          && m.getParameterCount() == 0)
              .map(
                  m -> {
                    String name = m.getName();
                    JfrField fieldAnnotation = m.getAnnotation(JfrField.class);
                    if (fieldAnnotation != null) {
                      name = fieldAnnotation.value();
                      fieldToMethodMap
                          .computeIfAbsent(name, k -> new HashSet<>())
                          .add(
                              new FieldMapping(
                                  m.getName(), fieldAnnotation.raw(), m.getReturnType()));
                    } else {
                      fieldToMethodMap
                          .computeIfAbsent(name, k -> new HashSet<>())
                          .add(new FieldMapping(m.getName(), false, m.getReturnType()));
                    }
                    return name;
                  })
              .collect(Collectors.toSet()));
      Class<?> superClz = c.getSuperclass();
      if (superClz != null && superClz.isInterface()) {
        c = superClz;
      } else {
        c = null;
      }
    }
    return usedAttributes;
  }
}
