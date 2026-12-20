package io.jafar.shell.core.scripting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jafar.shell.core.VariableStore;
import io.jafar.shell.core.VariableStore.ScalarValue;
import org.junit.jupiter.api.Test;

/**
 * A query's string templates ({@code select("File: ${path}" as d)}) share their syntax with shell
 * variables. Every {@code ${name}} in a query used to be read as a variable, so the documented
 * templates failed with "Undefined variable: path".
 */
class QuerySubstitutionTest {

  private static VariableSubstitutor withVariables() {
    VariableStore global = new VariableStore();
    global.set("n", new ScalarValue(5L));
    global.set("thread", new ScalarValue("main"));
    return new VariableSubstitutor(null, global);
  }

  @Test
  void templateNamingAFieldIsLeftForTheQuery() throws Exception {
    String q = "events/jdk.FileRead | select(\"File: ${path}\" as d)";
    assertEquals(q, withVariables().substituteQuery(q));
    String single = "events/jdk.FileRead | select('${path} (${bytesRead / 1024} KB)' as d)";
    assertEquals(single, withVariables().substituteQuery(single));
  }

  @Test
  void variablesOutsideLiteralsAreSubstituted() throws Exception {
    assertEquals(
        "events/jdk.FileRead[bytesRead >= 5] | top(5)",
        withVariables().substituteQuery("events/jdk.FileRead[bytesRead >= ${n}] | top(${n})"));
  }

  @Test
  void undefinedVariableOutsideALiteralIsStillAnError() {
    var e =
        assertThrows(
            IllegalArgumentException.class,
            () -> withVariables().substituteQuery("events/x[bytesRead >= ${nosuch}]"));
    assertTrue(e.getMessage().contains("nosuch"), e.getMessage());
  }

  @Test
  void definedVariableInsideALiteralIsSubstituted() throws Exception {
    // scripts filter on a variable's value this way
    assertEquals(
        "events/x[sampledThread/javaName = \"main\"]",
        withVariables().substituteQuery("events/x[sampledThread/javaName = \"${thread}\"]"));
  }

  @Test
  void doubledDollarIsAlwaysATemplate() throws Exception {
    assertEquals(
        "events/x | select(\"${thread}\" as t)",
        withVariables().substituteQuery("events/x | select(\"$${thread}\" as t)"));
  }

  @Test
  void escapedQuoteDoesNotEndTheLiteral() throws Exception {
    String q = "events/x | select(\"a \\\" ${path}\" as d)";
    assertEquals(q, withVariables().substituteQuery(q));
  }

  @Test
  void plainSubstitutionIsUnchanged() {
    // echo, if and set "..." keep the strict rule
    assertThrows(IllegalArgumentException.class, () -> withVariables().substitute("\"${path}\""));
  }
}
