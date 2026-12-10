package io.jafar.parser.impl;

/**
 * Decides whether runtime bytecode generation ({@code parser-codegen}) is permitted in the current
 * JVM, and explains why when it is not.
 *
 * <p>Runtime code generation is disabled when:
 *
 * <ul>
 *   <li>the system property {@value #CODEGEN_PROPERTY} is {@code false} (case-insensitive); or
 *   <li>the JVM is running as a GraalVM {@code native-image} build or native executable, detected
 *       without depending on the GraalVM SDK via {@value #GRAAL_IMAGE_CODE_PROPERTY}, {@value
 *       #GRAAL_IS_AOT_PROPERTY}, or {@value #JDK_MODULE_MAIN_PROPERTY}.
 * </ul>
 *
 * <p>All property checks are disable-only: setting {@value #CODEGEN_PROPERTY} or {@value
 * UntypedJafarParserImpl#GENERATED_PROPERTY} to {@code true} does not force-enable runtime code
 * generation inside a GraalVM {@code native-image} JVM.
 *
 * <p>Why {@value #GRAAL_IS_AOT_PROPERTY} and {@value #JDK_MODULE_MAIN_PROPERTY} are checked in
 * addition to {@value #GRAAL_IMAGE_CODE_PROPERTY}: when a {@code -J-javaagent} runs inside a
 * GraalVM 21 {@code native-image} builder JVM, {@code org.graalvm.nativeimage.imagecode} is not yet
 * set during {@code premain()} (it is set later when {@code NativeImageGeneratorRunner.main}
 * starts), whereas both {@code com.oracle.graalvm.isaot=true} and {@code
 * jdk.module.main=org.graalvm.nativeimage.builder} are already present before {@code premain()}
 * (verified on GraalVM 21.0.10 and 25.0.2, where both are absent on plain {@code java} runs).
 *
 * <p>Policies are evaluated dynamically per parse rather than frozen in a static initializer, so a
 * class loaded before a property changes still observes the current setting.
 */
final class CodegenPolicy {
  /** System property that, when {@code false}, disables all runtime bytecode generation. */
  static final String CODEGEN_PROPERTY = "jafar.codegen";

  /**
   * Standard GraalVM property set to {@code buildtime} during image build and {@code runtime} in an
   * image.
   */
  static final String GRAAL_IMAGE_CODE_PROPERTY = "org.graalvm.nativeimage.imagecode";

  /** GraalVM native-image launcher property set before {@code premain()} on GraalVM 21/25. */
  static final String GRAAL_IS_AOT_PROPERTY = "com.oracle.graalvm.isaot";

  /**
   * Module launcher property naming the builder module before {@code premain()} on GraalVM 21/25.
   */
  static final String JDK_MODULE_MAIN_PROPERTY = "jdk.module.main";

  /** Main module of the GraalVM native-image builder JVM. */
  static final String GRAAL_BUILDER_MODULE = "org.graalvm.nativeimage.builder";

  private CodegenPolicy() {}

  /**
   * Returns a human-readable reason why runtime bytecode generation is disabled for both typed and
   * untyped parsers, or {@code null} when it is allowed.
   */
  static String disabledReason() {
    if ("false".equalsIgnoreCase(System.getProperty(CODEGEN_PROPERTY))) {
      return "disabled by -D" + CODEGEN_PROPERTY + "=false";
    }
    String imageCode = System.getProperty(GRAAL_IMAGE_CODE_PROPERTY);
    if (imageCode != null) {
      return "disabled in GraalVM native-image ("
          + GRAAL_IMAGE_CODE_PROPERTY
          + "="
          + imageCode
          + ")";
    }
    if ("true".equalsIgnoreCase(System.getProperty(GRAAL_IS_AOT_PROPERTY))) {
      return "disabled in GraalVM native-image builder (" + GRAAL_IS_AOT_PROPERTY + "=true)";
    }
    if (GRAAL_BUILDER_MODULE.equals(System.getProperty(JDK_MODULE_MAIN_PROPERTY))) {
      return "disabled in GraalVM native-image builder ("
          + JDK_MODULE_MAIN_PROPERTY
          + "="
          + GRAAL_BUILDER_MODULE
          + ")";
    }
    return null;
  }

  /**
   * Returns a human-readable reason why the generated untyped reader is disabled, or {@code null}
   * when it is allowed.
   */
  static String untypedDisabledReason() {
    String general = disabledReason();
    if (general != null) {
      return general;
    }
    if ("false".equalsIgnoreCase(System.getProperty(UntypedJafarParserImpl.GENERATED_PROPERTY))) {
      return "disabled by -D" + UntypedJafarParserImpl.GENERATED_PROPERTY + "=false";
    }
    return null;
  }
}
