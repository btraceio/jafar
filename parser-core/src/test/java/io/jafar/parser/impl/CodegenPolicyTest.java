package io.jafar.parser.impl;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Unit tests for {@link CodegenPolicy} detection, precedence, and disable-only semantics. */
class CodegenPolicyTest {
  private static final String[] WATCHED_PROPERTIES = {
    CodegenPolicy.CODEGEN_PROPERTY,
    UntypedJafarParserImpl.GENERATED_PROPERTY,
    CodegenPolicy.GRAAL_IMAGE_CODE_PROPERTY,
    CodegenPolicy.GRAAL_IS_AOT_PROPERTY,
    CodegenPolicy.JDK_MODULE_MAIN_PROPERTY
  };

  private final Map<String, String> saved = new HashMap<>();

  @BeforeEach
  void saveAndClearProperties() {
    for (String key : WATCHED_PROPERTIES) {
      saved.put(key, System.getProperty(key));
      System.clearProperty(key);
    }
  }

  @AfterEach
  void restoreProperties() {
    for (String key : WATCHED_PROPERTIES) {
      String value = saved.get(key);
      if (value == null) {
        System.clearProperty(key);
      } else {
        System.setProperty(key, value);
      }
    }
  }

  @Test
  void enabledByDefaultWhenNoDisableSignalIsPresent() {
    assertNull(CodegenPolicy.disabledReason());
    assertNull(CodegenPolicy.untypedDisabledReason());
  }

  @ParameterizedTest
  @ValueSource(strings = {"false", "FALSE", "False"})
  void codegenPropertyFalseDisablesBothPaths(String value) {
    System.setProperty(CodegenPolicy.CODEGEN_PROPERTY, value);

    String reason = CodegenPolicy.disabledReason();
    assertNotNull(reason);
    assertTrue(reason.contains("jafar.codegen=false"), reason);
    assertTrue(CodegenPolicy.untypedDisabledReason().contains("jafar.codegen=false"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"true", "TRUE", "0", "yes", ""})
  void codegenPropertyOtherValuesDoNotDisable(String value) {
    System.setProperty(CodegenPolicy.CODEGEN_PROPERTY, value);

    assertNull(CodegenPolicy.disabledReason());
    assertNull(CodegenPolicy.untypedDisabledReason());
  }

  @ParameterizedTest
  @ValueSource(strings = {"false", "FALSE"})
  void untypedGeneratedPropertyFalseDisablesOnlyUntyped(String value) {
    System.setProperty(UntypedJafarParserImpl.GENERATED_PROPERTY, value);

    assertNull(CodegenPolicy.disabledReason());
    String untypedReason = CodegenPolicy.untypedDisabledReason();
    assertNotNull(untypedReason);
    assertTrue(untypedReason.contains("jafar.untyped.generated=false"), untypedReason);
  }

  @ParameterizedTest
  @ValueSource(strings = {"buildtime", "runtime", ""})
  void graalImageCodePropertyDisablesBothPaths(String value) {
    System.setProperty(CodegenPolicy.GRAAL_IMAGE_CODE_PROPERTY, value);

    String reason = CodegenPolicy.disabledReason();
    assertNotNull(reason);
    assertTrue(reason.contains(CodegenPolicy.GRAAL_IMAGE_CODE_PROPERTY + "=" + value), reason);
    assertTrue(
        CodegenPolicy.untypedDisabledReason()
            .contains(CodegenPolicy.GRAAL_IMAGE_CODE_PROPERTY + "=" + value));
  }

  @ParameterizedTest
  @ValueSource(strings = {"true", "TRUE"})
  void graalIsAotTrueDisablesBothPaths(String value) {
    System.setProperty(CodegenPolicy.GRAAL_IS_AOT_PROPERTY, value);

    String reason = CodegenPolicy.disabledReason();
    assertNotNull(reason);
    assertTrue(reason.contains(CodegenPolicy.GRAAL_IS_AOT_PROPERTY + "=true"), reason);
  }

  @ParameterizedTest
  @ValueSource(strings = {"false", "0", ""})
  void graalIsAotNonTrueDoesNotDisable(String value) {
    System.setProperty(CodegenPolicy.GRAAL_IS_AOT_PROPERTY, value);

    assertNull(CodegenPolicy.disabledReason());
  }

  @Test
  void graalBuilderMainModuleDisablesBothPaths() {
    System.setProperty(CodegenPolicy.JDK_MODULE_MAIN_PROPERTY, CodegenPolicy.GRAAL_BUILDER_MODULE);

    String reason = CodegenPolicy.disabledReason();
    assertNotNull(reason);
    assertTrue(reason.contains(CodegenPolicy.GRAAL_BUILDER_MODULE), reason);
  }

  @Test
  void otherMainModuleDoesNotDisable() {
    System.setProperty(CodegenPolicy.JDK_MODULE_MAIN_PROPERTY, "com.example.app");

    assertNull(CodegenPolicy.disabledReason());
  }

  @Test
  void explicitTruePropertiesDoNotOverrideNativeImageDetection() {
    System.setProperty(CodegenPolicy.CODEGEN_PROPERTY, "true");
    System.setProperty(UntypedJafarParserImpl.GENERATED_PROPERTY, "true");
    System.setProperty(CodegenPolicy.GRAAL_IMAGE_CODE_PROPERTY, "buildtime");

    assertNotNull(CodegenPolicy.disabledReason());
    assertNotNull(CodegenPolicy.untypedDisabledReason());
  }

  @Test
  void explicitCodegenFalseReasonTakesPrecedenceOverNativeImage() {
    System.setProperty(CodegenPolicy.CODEGEN_PROPERTY, "false");
    System.setProperty(CodegenPolicy.GRAAL_IMAGE_CODE_PROPERTY, "buildtime");

    assertTrue(CodegenPolicy.disabledReason().contains("jafar.codegen=false"));
  }
}
