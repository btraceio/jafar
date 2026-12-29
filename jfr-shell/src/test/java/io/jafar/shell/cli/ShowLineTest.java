package io.jafar.shell.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * {@code show} options are read outside literals, brackets and parentheses. They used to be cut out
 * of the whole line with regular expressions, literals included.
 */
class ShowLineTest {
  private static final Set<String> VALUES =
      Set.of("--limit", "--format", "--depth", "--list-match");
  private static final Set<String> FLAGS = Set.of("--tree");

  private static ShowLine parse(String s) {
    return ShowLine.parse(s, VALUES, FLAGS);
  }

  @Test
  void optionTextInsideALiteralIsPartOfTheExpression() {
    ShowLine l = parse("events/jdk.FileRead[path ~ \"--tree\"] | count()");
    assertEquals("events/jdk.FileRead[path ~ \"--tree\"] | count()", l.expression());
    assertFalse(l.has("--tree"));

    l = parse("events/x[contains(path, \"x --limit 5\")] --limit 2");
    assertEquals("events/x[contains(path, \"x --limit 5\")]", l.expression());
    assertEquals("2", l.option("--limit"));
  }

  @Test
  void optionsAnywhereAtTheTopLevel() {
    ShowLine l = parse("--format json events/x | select(a, 'b --tree') --limit 3 --tree");
    assertEquals("events/x | select(a, 'b --tree')", l.expression());
    assertEquals("json", l.option("--format"));
    assertEquals("3", l.option("--limit"));
    assertTrue(l.has("--tree"));
    assertNull(l.option("--depth"));
  }

  @Test
  void spacesInsideBracketsAndBackticksStayInTheExpression() {
    ShowLine l = parse("events/x[`a b` > 1 and c < 2] --limit ${n}");
    assertEquals("events/x[`a b` > 1 and c < 2]", l.expression());
    assertEquals("${n}", l.option("--limit"));
  }

  @Test
  void spacesInsideLiteralsStayAsTyped() {
    // every run of spaces in the line became one, so ~ "a  b" tested another pattern
    ShowLine l = parse("events/x[path ~ \"a  b\"]  --limit 2   | select('c   d' as e)");
    assertEquals("events/x[path ~ \"a  b\"] | select('c   d' as e)", l.expression());
    assertEquals("2", l.option("--limit"));
  }

  @Test
  void optionsAfterAnArrayClassName() {
    // the [ of the JVM name counted as an open bracket: --limit stayed in the expression
    for (String expr :
        new String[] {
          "objects/[I",
          "objects/[[Ljava.lang.String;",
          "objects/[Ljava.lang.Object;[retained > 1]",
          "objects/[I | top(3, by=retained)"
        }) {
      ShowLine l = parse(expr + " --limit 3");
      assertEquals(expr, l.expression());
      assertEquals("3", l.option("--limit"), expr);
    }
  }

  @Test
  void unknownOptionAndMissingValueAreErrors() {
    var e = assertThrows(IllegalArgumentException.class, () -> parse("events/x --limitt 2"));
    assertTrue(e.getMessage().contains("--limitt"), e.getMessage());
    assertThrows(IllegalArgumentException.class, () -> parse("events/x --limit"));
  }

  @Test
  void countAcceptsWholeNumbersOnly() {
    assertEquals(2, ShowLine.count("--limit", "2"));
    assertEquals(2, ShowLine.count("--limit", "2.0"));
    assertEquals(0, ShowLine.count("--limit", "0"));
    for (String bad : new String[] {"-1", "abc", "1.5", "3000000000"}) {
      var e = assertThrows(IllegalArgumentException.class, () -> ShowLine.count("--limit", bad));
      assertTrue(e.getMessage().startsWith("Invalid --limit value: " + bad), e.getMessage());
    }
  }
}
