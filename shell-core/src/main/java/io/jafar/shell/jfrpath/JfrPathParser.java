package io.jafar.shell.jfrpath;

import static io.jafar.shell.jfrpath.JfrPath.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Minimal JfrPath parser v0. Supports: root segment (events|metadata|chunks|cp), path segments,
 * filters in brackets like: events/jdk.ExecutionSample[thread/name~"main"][duration>10]
 *
 * <p>String literals support two forms:
 *
 * <ul>
 *   <li>Double quotes ("...") - process escape sequences (\n, \", \\, etc.)
 *   <li>Single quotes ('...') - raw strings, only \' is processed (backslashes are literal)
 * </ul>
 */
public final class JfrPathParser {
  /** The aggregates {@code groupBy(agg=...)} computes ({@code Aggregations.GroupAccumulator}). */
  static final List<String> GROUP_AGGREGATES = List.of("count", "sum", "avg", "min", "max");

  private final String input;
  private int pos = 0;

  private JfrPathParser(String input) {
    this.input = input;
  }

  public static Query parse(String input) {
    return new JfrPathParser(input).parseQuery();
  }

  private Query parseQuery() {
    skipWs();
    // '|' ends the root too: 'chunks|count()' read 'chunks|count()' as the root's name
    String rootTok = readUntil('/', '[', ' ', '|');
    Root root =
        switch (rootTok.toLowerCase(Locale.ROOT)) {
          case "events" -> Root.EVENTS;
          case "metadata" -> Root.METADATA;
          case "chunks" -> Root.CHUNKS;
          case "constants", "cp" -> Root.CONSTANTS;
          default -> throw error("Unknown root: " + rootTok);
        };
    if (peek() == '/') pos++;

    // Check for multi-event type syntax: events/(type1|type2|...)
    List<String> eventTypes = new ArrayList<>();
    boolean isMultiType = false;

    if (root == Root.EVENTS || root == Root.METADATA || root == Root.CONSTANTS) {
      if (peek() == '(') {
        eventTypes = parseMultiEventType();
        isMultiType = eventTypes.size() > 1;
      } else {
        String type = readUntil('/', '[', ' ', '|');
        if (!type.isEmpty()) eventTypes.add(type);
      }
    }

    List<String> segments = new ArrayList<>();
    if (!eventTypes.isEmpty()) {
      segments.add(eventTypes.get(0)); // backward compat
    }

    List<Predicate> preds = new ArrayList<>();
    // Interleave segments and filters: a/b[c>0]/d[e=1]
    // True when the position sits directly after a segment name or an index/slice bracket, so a
    // following [ attaches to it (a[0], a[0][1]) instead of opening a filter.
    boolean afterSegment = false;
    while (!eof()) {
      if (peek() == '|' || Character.isWhitespace((char) peek())) break;
      if (indexBracketClose() >= 0) {
        // <segment> ::= <identifier> | <index> | <slice>: a bracket whose content is an index or
        // a start:end slice is array traversal on the current segment; anything else is a filter.
        // A bare index/slice bracket with no preceding named segment is a syntax error, never a
        // standalone segment (no evaluator path can consume a bracket-only segment).
        String bracket = input.substring(pos, indexBracketClose() + 1);
        pos = indexBracketClose() + 1;
        if (!afterSegment || segments.isEmpty()) {
          throw error(
              "Array index or slice must directly follow a segment name, e.g. frames[0] (got '"
                  + bracket
                  + "'); use chunks/<n> to select a chunk");
        }
        segments.set(segments.size() - 1, segments.get(segments.size() - 1) + bracket);
        afterSegment = true;
        if (peek() == '/') {
          pos++;
          afterSegment = false;
        }
        continue;
      }
      if (peek() != '[') {
        // For multi-type queries, we already consumed the type list
        if (!isMultiType || segments.size() > 0) {
          // `_dd.trace.operation`: a quoted field name, as in filters and function arguments
          String seg =
              peek() == '`' && !segments.isEmpty()
                  ? readBacktickName()
                  : readUntil('/', '[', ' ', '|');
          if (!seg.isEmpty()) segments.add(seg);
          afterSegment = true;
        }
      }
      // consume zero or more filters after the current segment, prefixing their paths;
      // a bracket holding an index/slice ends the filter run and is handled above
      while (!eof() && peek() == '[' && indexBracketClose() < 0) {
        pos++; // [
        Predicate p = parsePredicate();
        if (p instanceof FieldPredicate fp) {
          List<String> prefix =
              segments.size() <= 1
                  ? java.util.List.of()
                  : new java.util.ArrayList<>(segments.subList(1, segments.size()));
          List<String> combined = new java.util.ArrayList<>(prefix.size() + fp.fieldPath.size());
          combined.addAll(prefix);
          combined.addAll(fp.fieldPath);
          p = new FieldPredicate(combined, fp.op, fp.literal, fp.matchMode);
        }
        preds.add(p);
        expect(']');
        afterSegment = false;
      }
      if (peek() == '/') {
        pos++;
        afterSegment = false;
        continue;
      }
      if (peek() == '|' || Character.isWhitespace((char) peek())) break;
      if (peek() != '[') break;
    }
    // Optional pipeline: | fn(args)? (| fn(args)?)*
    List<JfrPath.PipelineOp> pipeline = new ArrayList<>();
    skipWs();
    while (!eof() && peek() == '|') {
      pos++; // |
      skipWs();
      pipeline.add(parsePipelineOp());
      skipWs();
    }
    skipWs();
    if (!eof()) throw error("Trailing characters at position " + pos);

    // Return multi-type query if detected, otherwise use legacy constructor
    if (isMultiType) {
      return new Query(root, eventTypes, preds, pipeline, true);
    }
    return new Query(root, segments, preds, pipeline);
  }

  private List<String> parseMultiEventType() {
    expect('(');
    List<String> types = new ArrayList<>();

    while (!eof() && peek() != ')') {
      skipWs();
      String type = parseEventTypeName();
      if (type.isEmpty()) {
        if (peek() == '|') throw error("Empty event type before pipe separator");
        if (peek() == ')') throw error("Empty event type before closing parenthesis");
        throw error("Expected event type name");
      }
      types.add(type);
      skipWs();

      if (peek() == '|') {
        pos++; // consume pipe
        skipWs();
        if (peek() == '|') throw error("Consecutive pipe separators not allowed");
        if (peek() == ')') throw error("Empty event type after pipe separator");
      } else if (peek() == ')') {
        break;
      } else if (!eof()) {
        throw error("Expected '|' or ')' after event type, got '" + (char) peek() + "'");
      }
    }

    expect(')');
    if (types.isEmpty()) throw error("Empty event type list");
    return types;
  }

  private Predicate parsePredicate() {
    skipWs();
    int start = pos;
    try {
      io.jafar.shell.jfrpath.JfrPath.BoolExpr expr = parseBoolExpr();
      return new io.jafar.shell.jfrpath.JfrPath.ExprPredicate(expr);
    } catch (NotAValueFunction ex) {
      // The legacy form cannot read name(...) either: its error would hide this one
      throw ex;
    } catch (IllegalArgumentException ex) {
      pos = start;
      return parseLegacyPredicate();
    }
  }

  private Predicate parseLegacyPredicate() {
    List<String> fieldPath = new ArrayList<>();
    MatchMode mode = null;
    int save = pos;
    String maybeMode = readIdent();
    if (!maybeMode.isEmpty() && (peek() == ':')) {
      pos++; // ':'
      String mm = maybeMode.toLowerCase(Locale.ROOT);
      switch (mm) {
        case "any" -> mode = MatchMode.ANY;
        case "all" -> mode = MatchMode.ALL;
        case "none" -> mode = MatchMode.NONE;
        default -> {
          mode = null;
          pos = save;
        }
      }
    } else {
      pos = save;
    }
    fieldPath.addAll(parsePathSegments());
    skipWs();
    Op op;
    if (match("=~") || match("~")) op = Op.REGEX;
    else if (match(">=")) op = Op.GE;
    else if (match("<=")) op = Op.LE;
    else if (match("==") || match("=")) op = Op.EQ;
    else if (match("!=")) op = Op.NE;
    else if (match(">")) op = Op.GT;
    else if (match("<")) op = Op.LT;
    else throw error("Expected operator after field path");
    skipWs();
    Object lit = parseLiteral();
    if (mode != null) return new FieldPredicate(fieldPath, op, lit, mode);
    return new FieldPredicate(fieldPath, op, lit);
  }

  // booleanExpr := andExpr ( 'or' andExpr )*
  private io.jafar.shell.jfrpath.JfrPath.BoolExpr parseBoolExpr() {
    var left = parseAndExpr();
    skipWs();
    while (startsWithIgnoreCase("or")) {
      pos += 2;
      skipWs();
      var right = parseAndExpr();
      left =
          new io.jafar.shell.jfrpath.JfrPath.LogicalExpr(
              left, right, io.jafar.shell.jfrpath.JfrPath.LogicalExpr.Lop.OR);
      skipWs();
    }
    return left;
  }

  // andExpr := notExpr ( 'and' notExpr )*
  private io.jafar.shell.jfrpath.JfrPath.BoolExpr parseAndExpr() {
    var left = parseNotExpr();
    skipWs();
    while (startsWithIgnoreCase("and")) {
      pos += 3;
      skipWs();
      var right = parseNotExpr();
      left =
          new io.jafar.shell.jfrpath.JfrPath.LogicalExpr(
              left, right, io.jafar.shell.jfrpath.JfrPath.LogicalExpr.Lop.AND);
      skipWs();
    }
    return left;
  }

  private io.jafar.shell.jfrpath.JfrPath.BoolExpr parseNotExpr() {
    skipWs();
    if (startsWithIgnoreCase("not")) {
      pos += 3;
      skipWs();
      return new io.jafar.shell.jfrpath.JfrPath.NotExpr(parsePrimaryBool());
    }
    return parsePrimaryBool();
  }

  private io.jafar.shell.jfrpath.JfrPath.BoolExpr parsePrimaryBool() {
    skipWs();
    if (peek() == '(') {
      pos++;
      var e = parseBoolExpr();
      expect(')');
      return e;
    }
    int save = pos;
    String name = readIdent();
    io.jafar.shell.jfrpath.JfrPath.ValueExpr ve;
    if (!name.isEmpty() && peek() == '(') {
      pos++;
      var args = parseFuncArgs();
      expect(')');
      skipWs();
      if (!startsComparison()) {
        return new io.jafar.shell.jfrpath.JfrPath.FuncBoolExpr(name, args);
      }
      // A value function compared, as documented: [len(path)>50]. Read as a boolean function,
      // the comparison after it failed to parse (#303)
      if (!VALUE_FUNCTIONS.contains(name.toLowerCase(java.util.Locale.ROOT))) {
        throw new NotAValueFunction(
            error(name + "() is not a value function and cannot be compared").getMessage());
      }
      ve = new io.jafar.shell.jfrpath.JfrPath.FuncValueExpr(name, args);
    } else {
      pos = save;
      ve = parseValueExpr();
    }
    skipWs();
    Op op;
    if (match("=~") || match("~")) op = Op.REGEX;
    else if (match(">=")) op = Op.GE;
    else if (match("<=")) op = Op.LE;
    else if (match("==") || match("=")) op = Op.EQ;
    else if (match("!=")) op = Op.NE;
    else if (match(">")) op = Op.GT;
    else if (match("<")) op = Op.LT;
    else throw error("Expected operator in comparison");
    skipWs();
    Object lit = parseLiteral();
    return new io.jafar.shell.jfrpath.JfrPath.CompExpr(ve, op, lit);
  }

  /** A boolean function compared ({@code contains(...) = true}): reported as is, no fallback. */
  private static final class NotAValueFunction extends IllegalArgumentException {
    NotAValueFunction(String message) {
      super(message);
    }
  }

  /** The functions with a value to compare (MatchEngine.evalValueExpr). */
  private static final java.util.Set<String> VALUE_FUNCTIONS = java.util.Set.of("len");

  /** Whether a comparison operator ({@code = == != < <= > >= ~ =~}) starts here. */
  private boolean startsComparison() {
    int c = peek();
    return c == '=' || c == '!' || c == '<' || c == '>' || c == '~';
  }

  private io.jafar.shell.jfrpath.JfrPath.ValueExpr parseValueExpr() {
    skipWs();
    int save = pos;
    String name = readIdent();
    if (!name.isEmpty() && peek() == '(') {
      pos++;
      var args = parseFuncArgs();
      expect(')');
      return new io.jafar.shell.jfrpath.JfrPath.FuncValueExpr(name, args);
    }
    pos = save;
    var segs = parsePathSegments();
    return new io.jafar.shell.jfrpath.JfrPath.PathRef(segs);
  }

  private java.util.List<io.jafar.shell.jfrpath.JfrPath.Arg> parseFuncArgs() {
    java.util.List<io.jafar.shell.jfrpath.JfrPath.Arg> args = new java.util.ArrayList<>();
    skipWs();
    if (peek() == ')') return args;
    while (!eof() && peek() != ')') {
      skipWs();
      if (peek() == '"' || peek() == '\'') {
        args.add(new io.jafar.shell.jfrpath.JfrPath.LiteralArg(parseLiteral()));
      } else if (Character.isDigit((char) peek()) || startsNegativeNumber()) {
        // A negative bound was read as a field named "-1" (#304: between(f, -1, 5) failed with
        // 'For input string: "null"')
        args.add(new io.jafar.shell.jfrpath.JfrPath.LiteralArg(parseLiteral()));
      } else {
        args.add(new io.jafar.shell.jfrpath.JfrPath.PathArg(parsePathSegments()));
      }
      skipWs();
      if (peek() == ',') {
        pos++;
        skipWs();
      }
    }
    return args;
  }

  private java.util.List<String> parsePathSegments() {
    java.util.List<String> segs = new java.util.ArrayList<>();
    while (!eof()) {
      String ident = readIdent();
      if (ident.isEmpty()) break;
      StringBuilder seg = new StringBuilder(ident);
      while (peek() == '[') {
        int b = pos;
        pos++;
        while (!eof() && peek() != ']') pos++;
        expect(']');
        seg.append(input, b, pos);
      }
      segs.add(seg.toString());
      // Accept both / and . as path separators for nested field access
      if (peek() == '/' || peek() == '.') {
        pos++;
        continue;
      }
      break;
    }
    if (segs.isEmpty()) throw error("Expected path");
    return segs;
  }

  private Object parseLiteral() {
    if (peek() == '"' || peek() == '\'') {
      char quote = (char) peek();
      boolean isRawString = (quote == '\''); // Single quotes = raw string literal

      if (System.getProperty("jfr.shell.parser.debug") != null) {
        System.err.println("[PARSER] parseLiteral() starting");
        System.err.println("[PARSER]   quote char: '" + quote + "'");
        System.err.println("[PARSER]   isRawString: " + isRawString);
        System.err.println("[PARSER]   remaining input: " + input.substring(pos));
      }

      pos++;
      StringBuilder sb = new StringBuilder();
      while (!eof() && peek() != quote) {
        char c = (char) peek();

        if (System.getProperty("jfr.shell.parser.debug") != null) {
          System.err.println(
              "[PARSER]   char at pos " + pos + ": '" + c + "' (code: " + (int) c + ")");
        }

        if (c == '\\') {
          pos++; // Consume backslash
          if (eof()) break;
          char next = (char) peek();

          if (System.getProperty("jfr.shell.parser.debug") != null) {
            System.err.println("[PARSER]   BACKSLASH detected, next char: '" + next + "'");
          }

          if (isRawString) {
            // Raw strings: only process \' to allow embedded single quotes
            if (next == '\'') {
              sb.append('\'');
              pos++;
            } else {
              // Not an escaped quote - keep both backslash and next char literal
              sb.append('\\');
              sb.append(next);
              pos++;

              if (System.getProperty("jfr.shell.parser.debug") != null) {
                System.err.println("[PARSER]   RAW STRING: appended backslash + '" + next + "'");
                System.err.println("[PARSER]   sb now: " + sb.toString());
              }
            }
          } else {
            // Double-quoted strings: process all escape sequences
            sb.append(next);
            pos++;
          }
        } else {
          sb.append(c);
          pos++;
        }
      }
      expect(quote);

      String result = sb.toString();
      if (System.getProperty("jfr.shell.parser.debug") != null) {
        System.err.println("[PARSER] parseLiteral() result: '" + result + "'");
        System.err.println("[PARSER]   result length: " + result.length());
        StringBuilder codes = new StringBuilder();
        for (int i = 0; i < result.length(); i++) {
          if (i > 0) codes.append(", ");
          codes.append((int) result.charAt(i));
        }
        System.err.println("[PARSER]   char codes: " + codes);
      }

      return result;
    }
    // null literal (presence checks: 'field == null' / 'field != null'); must come before the
    // identifier fallback so a bare 'null' is not read as a field name
    if (startsWithIgnoreCase("null") && isWordBoundaryAt(pos + 4)) {
      pos += 4;
      return null;
    }
    // boolean literals
    if (startsWithIgnoreCase("true")) {
      pos += 4;
      return Boolean.TRUE;
    }
    if (startsWithIgnoreCase("false")) {
      pos += 5;
      return Boolean.FALSE;
    }

    // number (int or decimal), optionally negative (#304: [gcId > -1] was "Expected literal")
    int start = pos;
    if (startsNegativeNumber()) {
      pos++;
    }
    boolean dot = false;
    while (!eof()) {
      char c = (char) peek();
      if (Character.isDigit(c)) {
        pos++;
        continue;
      }
      if (c == '.' && !dot) {
        dot = true;
        pos++;
        continue;
      }
      break;
    }
    if (pos == start) throw error("Expected literal");
    String num = input.substring(start, pos);

    // Duration suffixes: ns, us, ms, s (case-insensitive) -> nanoseconds, matching how JFR
    // stores durations. Checked before the size suffixes so that "10ms" is not read as "10M"
    // followed by a stray "s". There is deliberately no minute suffix: "m" already means
    // mebibytes here, and a silently wrong unit is worse than a parse error.
    long multiplier = 1;
    if (startsWithIgnoreCase("ns") && isWordBoundaryAt(pos + 2)) {
      pos += 2;
      // nanoseconds: multiplier stays 1
    } else if (startsWithIgnoreCase("us") && isWordBoundaryAt(pos + 2)) {
      pos += 2;
      multiplier = 1_000L;
    } else if (startsWithIgnoreCase("ms") && isWordBoundaryAt(pos + 2)) {
      pos += 2;
      multiplier = 1_000_000L;
    } else if (startsWithIgnoreCase("s") && isWordBoundaryAt(pos + 1)) {
      pos += 1;
      multiplier = 1_000_000_000L;
    }
    // Size suffixes: KB/K, MB/M, GB/G (case-insensitive)
    else if (startsWithIgnoreCase("KB") && isWordBoundaryAt(pos + 2)) {
      pos += 2;
      multiplier = 1024;
    } else if (startsWithIgnoreCase("MB") && isWordBoundaryAt(pos + 2)) {
      pos += 2;
      multiplier = 1024 * 1024;
    } else if (startsWithIgnoreCase("GB") && isWordBoundaryAt(pos + 2)) {
      pos += 2;
      multiplier = 1024L * 1024 * 1024;
    } else if (startsWithIgnoreCase("K") && isWordBoundaryAt(pos + 1)) {
      pos += 1;
      multiplier = 1024;
    } else if (startsWithIgnoreCase("M") && isWordBoundaryAt(pos + 1)) {
      pos += 1;
      multiplier = 1024 * 1024;
    } else if (startsWithIgnoreCase("G") && isWordBoundaryAt(pos + 1)) {
      pos += 1;
      multiplier = 1024L * 1024 * 1024;
    }

    try {
      if (dot) return Double.parseDouble(num) * multiplier;
      // Exact: 9223372036854775807K wrapped around silently (#312)
      return Math.multiplyExact(Long.parseLong(num), multiplier);
    } catch (NumberFormatException e) {
      throw error("Invalid number literal: " + num);
    } catch (ArithmeticException e) {
      throw error("Number literal out of range: " + num);
    }
  }

  /**
   * A name: letters, digits, {@code _ $ -}; or any text between backticks, so a field whose name
   * holds a separator reads as one segment: {@code `_dd.trace.operation`} is the field named {@code
   * _dd.trace.operation}, where unquoted the dots split it into three nested segments.
   */
  private String readIdent() {
    if (peek() == '`') {
      return readBacktickName();
    }
    int start = pos;
    while (!eof()) {
      char c = (char) peek();
      if (Character.isLetterOrDigit(c) || c == '_' || c == '$' || c == '-') {
        pos++;
      } else break;
    }
    return input.substring(start, pos);
  }

  private String readBacktickName() {
    int close = input.indexOf('`', pos + 1);
    if (close < 0) throw error("Unclosed '`' in field name");
    String name = input.substring(pos + 1, close);
    if (name.isEmpty()) throw error("Empty field name in '``'");
    pos = close + 1;
    return name;
  }

  private String readUntil(char... terms) {
    int start = pos;
    outer:
    while (!eof()) {
      char c = (char) peek();
      for (char t : terms) {
        if (c == t) break outer;
      }
      pos++;
    }
    return input.substring(start, pos).trim();
  }

  private void skipWs() {
    while (!eof() && Character.isWhitespace(input.charAt(pos))) pos++;
  }

  private boolean match(String s) {
    if (input.startsWith(s, pos)) {
      pos += s.length();
      return true;
    }
    return false;
  }

  private boolean startsWithIgnoreCase(String s) {
    int n = s.length();
    if (pos + n > input.length()) return false;
    for (int i = 0; i < n; i++) {
      char a = Character.toLowerCase(input.charAt(pos + i));
      char b = Character.toLowerCase(s.charAt(i));
      if (a != b) return false;
    }
    return true;
  }

  /** Returns true if position {@code idx} is at end-of-input or a non-identifier character. */
  private boolean isWordBoundaryAt(int idx) {
    return idx >= input.length()
        || (!Character.isLetterOrDigit(input.charAt(idx)) && input.charAt(idx) != '_');
  }

  /** The value of {@code asc=}: {@code true} or {@code false}, in any case. */
  private boolean readAscValue() {
    String value = readIdent().toLowerCase(Locale.ROOT);
    return switch (value) {
      case "true" -> true;
      case "false" -> false;
      default -> throw error("asc= expects 'true' or 'false', got '" + value + "'");
    };
  }

  /** The value of {@code direction=}: {@code top-down} or {@code bottom-up}, in any case. */
  private String readDirectionValue() {
    String value = readIdent().toLowerCase(Locale.ROOT);
    if (!"top-down".equals(value) && !"bottom-up".equals(value)) {
      throw error("direction= expects 'top-down' or 'bottom-up', got '" + value + "'");
    }
    return value;
  }

  /**
   * Parse an optional bare asc/desc keyword at the current position. Returns the descending flag.
   */
  private boolean parseSortDirection(boolean defaultDescending) {
    if (startsWithIgnoreCase("asc") && isWordBoundaryAt(pos + 3)) {
      pos += 3;
      return false;
    } else if (startsWithIgnoreCase("desc") && isWordBoundaryAt(pos + 4)) {
      pos += 4;
      return true;
    }
    return defaultDescending;
  }

  private JfrPath.PipelineOp parsePipelineOp() {
    String name = readIdent().toLowerCase(Locale.ROOT);
    skipWs();
    List<String> valuePath = List.of();
    if ("count".equals(name)) {
      if (peek() == '(') {
        pos++;
        skipWs();
        expect(')');
      }
      return new JfrPath.CountOp();
    } else if ("stats".equals(name)) {
      if (peek() == '(') {
        pos++;
        skipWs();
        if (peek() != ')') {
          valuePath = parsePathArg();
        }
        expect(')');
      }
      return new JfrPath.StatsOp(valuePath);
    } else if ("quantiles".equals(name) || "quantile".equals(name)) {
      List<Double> qs = new ArrayList<>();
      if (peek() == '(') {
        pos++;
        skipWs();
        boolean first = true;
        while (!eof() && peek() != ')') {
          if (!first) {
            if (peek() == ',') {
              pos++;
              skipWs();
            }
          }
          first = false;
          // accept either number or path spec prefixed by 'path='
          if (startsWithIgnoreCase("path=")) {
            pos += 5; // path=
            valuePath = parsePathArg();
          } else {
            Object lit = parseLiteral();
            if (!(lit instanceof Number)) throw error("quantiles() expects numeric quantiles 0..1");
            double q = ((Number) lit).doubleValue();
            if (q < 0 || q > 1) throw error("quantiles() expects numeric quantiles 0..1");
            qs.add(q);
          }
          skipWs();
        }
        expect(')');
      }
      return new JfrPath.QuantilesOp(qs, valuePath);
    } else if ("sketch".equals(name)) {
      if (peek() == '(') {
        pos++;
        skipWs();
        if (peek() != ')') {
          valuePath = parsePathArg();
        }
        expect(')');
      }
      return new JfrPath.SketchOp(valuePath);
    } else if ("sum".equals(name)) {
      if (peek() == '(') {
        pos++;
        skipWs();
        if (peek() != ')') {
          valuePath = parsePathArg();
        }
        expect(')');
      }
      return new JfrPath.SumOp(valuePath);
    } else if ("groupby".equals(name)) {
      List<String> keyPath = List.of();
      JfrPath.Expr keyExpr = null;
      String aggFunc = "count";
      List<String> aggValuePath = List.of();
      JfrPath.Expr valueExpr = null;
      String sortBy = null;
      boolean ascending = false;
      if (peek() == '(') {
        pos++;
        skipWs();
        // First arg is the key: a plain path (possibly array-indexed), or a computed
        // expression/string template. A FieldRef keeps the plain-path fan-out behaviour.
        if (peek() == '"' || peek() == '\'' || detectExpression()) {
          keyExpr = parseExpression();
          skipWs();
          if (keyExpr instanceof JfrPath.FieldRef fr) {
            keyPath = fr.fieldPath;
          } else if (keyExpr instanceof JfrPath.Literal lit) {
            throw error(
                "groupBy key '"
                    + lit.value
                    + "' is a constant: every event would land in one group. Use an unquoted field"
                    + " path (groupBy(thread/name)) or a ${...} template (groupBy(\"${a}/${b}\"))");
          }
        } else {
          keyPath = parsePathArg();
        }
        skipWs();
        // Parse optional agg=, value=, sortBy=, asc= parameters
        while (peek() == ',') {
          pos++;
          skipWs();
          if (startsWithIgnoreCase("agg=")) {
            pos += 4;
            skipWs();
            aggFunc = readIdent().toLowerCase(Locale.ROOT);
            // GroupAccumulator knows these; any other name used to count under its own name
            if (!GROUP_AGGREGATES.contains(aggFunc)) {
              throw error(
                  "groupBy() agg= expects one of "
                      + String.join(", ", GROUP_AGGREGATES)
                      + ", got '"
                      + aggFunc
                      + "'");
            }
          } else if (startsWithIgnoreCase("value=")) {
            pos += 6;
            skipWs();
            // Parse as expression (supports arithmetic)
            valueExpr = parseExpression();
            // If it's a simple field reference, also populate valuePath for compatibility
            if (valueExpr instanceof JfrPath.FieldRef fr) {
              aggValuePath = fr.fieldPath;
            }
          } else if (startsWithIgnoreCase("sortBy=") || startsWithIgnoreCase("sort=")) {
            pos += startsWithIgnoreCase("sortBy=") ? 7 : 5;
            skipWs();
            String sortVal = readIdent().toLowerCase(Locale.ROOT);
            if (!"key".equals(sortVal) && !"value".equals(sortVal)) {
              throw error("sortBy=/sort= expects 'key' or 'value'");
            }
            sortBy = sortVal;
          } else if (startsWithIgnoreCase("asc=")) {
            pos += 4;
            skipWs();
            ascending = readAscValue();
          } else {
            throw error("groupBy() expects agg=, value=, sortBy=/sort=, or asc= parameters");
          }
          skipWs();
        }
        expect(')');
      }
      return new JfrPath.GroupByOp(
          keyPath, keyExpr, aggFunc, aggValuePath, valueExpr, sortBy, ascending);
    } else if ("sortby".equals(name)
        || "sort".equals(name)
        || "orderby".equals(name)
        || "order".equals(name)) {
      List<JfrPath.SortField> sortFields = new ArrayList<>();
      if (peek() == '(') {
        pos++;
        skipWs();
        String field = readIdent();
        boolean descending = true; // default descending
        skipWs();
        // Check for immediate asc/desc after field
        descending = parseSortDirection(descending);
        sortFields.add(new JfrPath.SortField(field, descending));
        skipWs();
        while (peek() == ',') {
          pos++;
          skipWs();
          // After comma: could be asc=/asc/desc modifier for previous field, or a new field
          if (startsWithIgnoreCase("asc=")) {
            // Named param: modify the last field's direction
            pos += 4;
            skipWs();
            boolean asc = readAscValue();
            JfrPath.SortField last = sortFields.remove(sortFields.size() - 1);
            sortFields.add(new JfrPath.SortField(last.field(), !asc));
          } else {
            // New sort field
            field = readIdent();
            descending = true;
            skipWs();
            descending = parseSortDirection(descending);
            sortFields.add(new JfrPath.SortField(field, descending));
          }
          skipWs();
        }
        expect(')');
      }
      if (sortFields.isEmpty()) {
        throw error("sortBy() requires at least one field name");
      }
      return new JfrPath.SortByOp(sortFields);
    } else if ("top".equals(name)) {
      int n = 10; // default
      List<String> byPath = List.of("value");
      boolean ascending = false;
      if (peek() == '(') {
        pos++;
        skipWs();
        // First arg is the count
        Object lit = parseLiteral();
        if (!(lit instanceof Number)) throw error("top() expects numeric count");
        n = count(lit, "top()");
        skipWs();
        // Parse optional by=/asc= named params or positional field + asc/desc keywords
        while (peek() == ',') {
          pos++;
          skipWs();
          if (startsWithIgnoreCase("by=")) {
            pos += 3;
            skipWs();
            byPath = parsePathArg();
          } else if (startsWithIgnoreCase("asc=")) {
            pos += 4;
            skipWs();
            ascending = readAscValue();
          } else if (startsWithIgnoreCase("asc") && isWordBoundaryAt(pos + 3)) {
            pos += 3;
            ascending = true;
          } else if (startsWithIgnoreCase("desc") && isWordBoundaryAt(pos + 4)) {
            pos += 4;
            ascending = false;
          } else {
            // Positional field name (HdumpPath-compatible syntax)
            byPath = parsePathArg();
          }
          skipWs();
        }
        expect(')');
      }
      return new JfrPath.TopOp(n, byPath, ascending);
    } else if ("head".equals(name)) {
      int n = 10;
      if (peek() == '(') {
        pos++;
        skipWs();
        Object lit = parseLiteral();
        if (!(lit instanceof Number)) throw error("head() expects numeric count");
        n = count(lit, "head()");
        skipWs();
        expect(')');
      }
      return new JfrPath.HeadOp(n);
    } else if ("tail".equals(name)) {
      int n = 10;
      if (peek() == '(') {
        pos++;
        skipWs();
        Object lit = parseLiteral();
        if (!(lit instanceof Number)) throw error("tail() expects numeric count");
        n = count(lit, "tail()");
        skipWs();
        expect(')');
      }
      return new JfrPath.TailOp(n);
    } else if ("filter".equals(name) || "where".equals(name)) {
      expect('(');
      skipWs();
      Predicate pred = parsePredicate();
      skipWs();
      expect(')');
      return new JfrPath.FilterOp(pred);
    } else if ("distinct".equals(name) || "unique".equals(name)) {
      expect('(');
      skipWs();
      // distinct() compares whole rows; distinct(a/b) the value at the path, as JFRPath.md shows
      List<String> path = peek() == ')' ? List.of() : parsePathArg();
      skipWs();
      expect(')');
      return new JfrPath.DistinctOp(path);
    } else if ("len".equals(name)) {
      if (peek() == '(') {
        pos++;
        skipWs();
        if (peek() != ')') {
          valuePath = parsePathArg();
        }
        expect(')');
      }
      return new JfrPath.LenOp(valuePath);
    } else if ("uppercase".equals(name)) {
      if (peek() == '(') {
        pos++;
        skipWs();
        if (peek() != ')') {
          valuePath = parsePathArg();
        }
        expect(')');
      }
      return new JfrPath.UppercaseOp(valuePath);
    } else if ("lowercase".equals(name)) {
      if (peek() == '(') {
        pos++;
        skipWs();
        if (peek() != ')') {
          valuePath = parsePathArg();
        }
        expect(')');
      }
      return new JfrPath.LowercaseOp(valuePath);
    } else if ("trim".equals(name)) {
      if (peek() == '(') {
        pos++;
        skipWs();
        if (peek() != ')') {
          valuePath = parsePathArg();
        }
        expect(')');
      }
      return new JfrPath.TrimOp(valuePath);
    } else if ("abs".equals(name)) {
      if (peek() == '(') {
        pos++;
        skipWs();
        if (peek() != ')') {
          valuePath = parsePathArg();
        }
        expect(')');
      }
      return new JfrPath.AbsOp(valuePath);
    } else if ("round".equals(name)) {
      if (peek() == '(') {
        pos++;
        skipWs();
        if (peek() != ')') {
          valuePath = parsePathArg();
        }
        expect(')');
      }
      return new JfrPath.RoundOp(valuePath);
    } else if ("floor".equals(name)) {
      if (peek() == '(') {
        pos++;
        skipWs();
        if (peek() != ')') {
          valuePath = parsePathArg();
        }
        expect(')');
      }
      return new JfrPath.FloorOp(valuePath);
    } else if ("ceil".equals(name)) {
      if (peek() == '(') {
        pos++;
        skipWs();
        if (peek() != ')') {
          valuePath = parsePathArg();
        }
        expect(')');
      }
      return new JfrPath.CeilOp(valuePath);
    } else if ("formatduration".equals(name)) {
      if (peek() == '(') {
        pos++;
        skipWs();
        if (peek() != ')') {
          valuePath = parsePathArg();
        }
        expect(')');
      }
      return new JfrPath.FormatDurationOp(valuePath);
    } else if ("contains".equals(name)) {
      String substr = null;
      if (peek() == '(') {
        pos++;
        skipWs();
        // optional path first
        if (peek() != ')' && peek() != '"' && peek() != '\'') {
          valuePath = parsePathArg();
          skipWs();
          if (peek() == ',') {
            pos++;
            skipWs();
          }
        }
        Object lit = null;
        if (peek() == '"' || peek() == '\'') {
          lit = parseLiteral();
        }
        substr = lit == null ? null : String.valueOf(lit);
        expect(')');
      }
      return new JfrPath.ContainsOp(valuePath, substr);
    } else if ("replace".equals(name)) {
      String target = null, repl = null;
      if (peek() == '(') {
        pos++;
        skipWs();
        // optional path first
        if (peek() != ')' && peek() != '"' && peek() != '\'') {
          valuePath = parsePathArg();
          skipWs();
          if (peek() == ',') {
            pos++;
            skipWs();
          }
        }
        Object l1 = (peek() == '"' || peek() == '\'') ? parseLiteral() : null;
        skipWs();
        if (peek() == ',') {
          pos++;
          skipWs();
        }
        Object l2 = (peek() == '"' || peek() == '\'') ? parseLiteral() : null;
        target = l1 == null ? null : String.valueOf(l1);
        repl = l2 == null ? null : String.valueOf(l2);
        expect(')');
      }
      return new JfrPath.ReplaceOp(valuePath, target, repl);
    } else if ("decoratebytime".equals(name)) {
      return parseDecorateByTime();
    } else if ("decoratebykey".equals(name)) {
      return parseDecorateByKey();
    } else if ("select".equals(name)) {
      return parseSelect();
    } else if ("tomap".equals(name)) {
      return parseToMap();
    } else if ("timerange".equals(name)) {
      return parseTimeRange();
    } else if ("stackprofile".equals(name)) {
      return parseStackProfile();
    } else if ("flamegraph".equals(name)) {
      return parseFlameGraph();
    } else if ("asdatetime".equals(name)) {
      return parseAsDateTime(valuePath);
    } else if ("crossref".equals(name)) {
      if (peek() == '(') {
        pos++;
        skipWs();
        expect(')');
      }
      return new JfrPath.CrossrefOp();
    } else {
      throw error("Unknown pipeline function: " + name);
    }
  }

  private JfrPath.DecorateByTimeOp parseDecorateByTime() {
    expect('(');
    skipWs();

    // First arg: decorator event type (identifier like jdk.ExecutionSample)
    String decoratorType = parseEventTypeName();
    skipWs();

    List<String> decoratorFields = List.of();
    List<String> threadPathPrimary = null;
    List<String> threadPathDecorator = null;

    // Parse named parameters: fields=..., threadPath=..., decoratorThreadPath=...
    while (peek() == ',') {
      pos++; // ,
      skipWs();

      if (startsWithIgnoreCase("fields=")) {
        pos += 7; // fields=
        skipWs();
        decoratorFields = parseFieldList();
      } else if (startsWithIgnoreCase("threadPath=")) {
        pos += 11; // threadPath=
        skipWs();
        threadPathPrimary = parsePathArg();
      } else if (startsWithIgnoreCase("decoratorThreadPath=")) {
        pos += 20; // decoratorThreadPath=
        skipWs();
        threadPathDecorator = parsePathArg();
      } else {
        throw error("decorateByTime expects fields=, threadPath=, or decoratorThreadPath=");
      }
      skipWs();
    }

    expect(')');
    return new JfrPath.DecorateByTimeOp(
        decoratorType, decoratorFields, threadPathPrimary, threadPathDecorator);
  }

  private JfrPath.DecorateByKeyOp parseDecorateByKey() {
    expect('(');
    skipWs();

    // First arg: decorator event type (identifier like jdk.ExecutionSample)
    String decoratorType = parseEventTypeName();
    skipWs();

    JfrPath.KeyExpr primaryKey = null;
    JfrPath.KeyExpr decoratorKey = null;
    List<String> decoratorFields = List.of();

    // Parse key=..., decoratorKey=..., fields=...
    while (peek() == ',') {
      pos++;
      skipWs();

      if (startsWithIgnoreCase("key=")) {
        pos += 4;
        skipWs();
        primaryKey = parseKeyExpr();
      } else if (startsWithIgnoreCase("decoratorKey=")) {
        pos += 13;
        skipWs();
        decoratorKey = parseKeyExpr();
      } else if (startsWithIgnoreCase("fields=")) {
        pos += 7;
        skipWs();
        decoratorFields = parseFieldList();
      } else {
        throw error("decorateByKey expects key=, decoratorKey=, or fields=");
      }
      skipWs();
    }

    expect(')');

    if (primaryKey == null || decoratorKey == null) {
      throw error("decorateByKey requires both key= and decoratorKey=");
    }

    return new JfrPath.DecorateByKeyOp(decoratorType, primaryKey, decoratorKey, decoratorFields);
  }

  private String parseEventTypeName() {
    // Parse event type name like "jdk.ExecutionSample" or "datadog.Endpoint"
    // This allows dots in the identifier, similar to how event types are parsed in the main path
    int start = pos;
    while (!eof()) {
      char c = (char) peek();
      if (Character.isLetterOrDigit(c) || c == '.' || c == '_' || c == '$' || c == '-') {
        pos++;
      } else {
        break;
      }
    }
    if (pos == start) {
      throw error("Expected event type name");
    }
    return input.substring(start, pos);
  }

  private List<String> parseFieldList() {
    List<String> fields = new ArrayList<>();
    while (!eof() && peek() != ',' && peek() != ')') {
      String field = readIdent();
      if (field.isEmpty()) break;
      fields.add(field);
      skipWs();
      if (peek() == ',') {
        int comma = pos;
        pos++; // ,
        skipWs();
        if (peek() == ')' || peek() == ',') break; // trailing comma or end of params
        // 'fields=a, threadPath=...': the next named parameter, not a field. Leave the comma for
        // the caller's parameter loop; read as a field, it failed with "Expected ')'".
        if (atNamedParameter()) {
          pos = comma;
          break;
        }
      } else break;
    }
    return fields;
  }

  /** Whether the input at {@code pos} is {@code name=}, a named parameter. */
  private boolean atNamedParameter() {
    int p = pos;
    while (p < input.length()
        && (Character.isLetterOrDigit(input.charAt(p)) || input.charAt(p) == '_')) {
      p++;
    }
    return p > pos && p < input.length() && input.charAt(p) == '=';
  }

  private JfrPath.KeyExpr parseKeyExpr() {
    // For v1: simple path only
    List<String> path = parsePathArg();
    return new JfrPath.PathKeyExpr(path);
  }

  private List<String> parsePathArg() {
    List<String> fp = new ArrayList<>();
    while (!eof()) {
      String seg = readIdent();
      if (seg.isEmpty()) break;
      // Array element traversal: name[index] or name[start:end], possibly stacked (a[0][1])
      while (peek() == '[') {
        int close = input.indexOf(']', pos);
        if (close < 0) throw error("Unclosed '[' in path");
        String inside = input.substring(pos + 1, close).trim();
        if (!isValidIndexOrSlice(inside)) {
          throw error("Expected array index or start:end slice, got '" + inside + "'");
        }
        seg += input.substring(pos, close + 1);
        pos = close + 1;
      }
      fp.add(seg);
      // Accept both / and . as path separators for nested field access
      if (peek() == '/' || peek() == '.') {
        pos++;
        continue;
      }
      break;
    }
    if (fp.isEmpty()) throw error("Expected path");
    return fp;
  }

  private static boolean isValidIndexOrSlice(String s) {
    int c = s.indexOf(':');
    if (c < 0) return isInt(s);
    String from = s.substring(0, c).trim();
    String to = s.substring(c + 1).trim();
    return (from.isEmpty() || isInt(from)) && (to.isEmpty() || isInt(to));
  }

  /**
   * If the bracket at pos holds an index or slice (not a filter predicate), the position of its
   * closing ']'.
   */
  private int indexBracketClose() {
    if (peek() != '[') return -1;
    int close = input.indexOf(']', pos);
    if (close <= pos) return -1;
    String inside = input.substring(pos + 1, close).trim();
    return isValidIndexOrSlice(inside) ? close : -1;
  }

  private static boolean isInt(String s) {
    try {
      Integer.parseInt(s);
      return true;
    } catch (NumberFormatException e) {
      return false;
    }
  }

  private JfrPath.SelectOp parseSelect() {
    expect('(');
    skipWs();

    List<JfrPath.SelectItem> items = new ArrayList<>();
    while (!eof() && peek() != ')') {
      JfrPath.SelectItem item = parseSelectItem();
      items.add(item);
      skipWs();
      if (peek() == ',') {
        pos++;
        skipWs();
      }
    }
    expect(')');

    if (items.isEmpty()) {
      throw error("select() requires at least one field");
    }

    return new JfrPath.SelectOp(items);
  }

  private JfrPath.ToMapOp parseToMap() {
    expect('(');
    skipWs();

    // First argument: key field path
    List<String> keyField = parsePathArg();
    skipWs();

    // Require comma separator
    if (peek() != ',') {
      throw error("toMap() requires two arguments: toMap(keyField, valueField)");
    }
    pos++; // consume comma
    skipWs();

    // Second argument: value field path
    List<String> valueField = parsePathArg();
    skipWs();

    expect(')');

    return new JfrPath.ToMapOp(keyField, valueField);
  }

  private JfrPath.TimeRangeOp parseTimeRange() {
    List<String> valuePath = List.of();
    List<String> durationPath = List.of();
    String format = null;

    if (peek() == '(') {
      pos++;
      skipWs();

      // Parse optional arguments: path, duration=, and/or format=
      while (peek() != ')' && !eof()) {
        skipWs();
        if (startsWithIgnoreCase("format=")) {
          pos += 7;
          skipWs();
          Object lit = parseLiteral();
          format = lit == null ? null : String.valueOf(lit);
        } else if (startsWithIgnoreCase("duration=")) {
          pos += 9;
          skipWs();
          durationPath = parsePathArg();
        } else if (peek() != ')' && peek() != ',') {
          // Assume it's a path argument (startTime field)
          valuePath = parsePathArg();
        }
        skipWs();
        if (peek() == ',') {
          pos++;
          skipWs();
        }
      }
      expect(')');
    }

    return new JfrPath.TimeRangeOp(valuePath, durationPath, format);
  }

  private JfrPath.AsDateTimeOp parseAsDateTime(List<String> valuePath) {
    String format = null;
    if (peek() == '(') {
      pos++;
      skipWs();
      while (peek() != ')' && !eof()) {
        skipWs();
        if (startsWithIgnoreCase("format=")) {
          pos += 7;
          skipWs();
          Object lit = parseLiteral();
          format = lit == null ? null : String.valueOf(lit);
        } else if (peek() != ')' && peek() != ',') {
          valuePath = parsePathArg();
        }
        skipWs();
        if (peek() == ',') {
          pos++;
          skipWs();
        }
      }
      expect(')');
    }
    return new JfrPath.AsDateTimeOp(valuePath, format);
  }

  private JfrPath.StackProfileOp parseStackProfile() {
    String direction = null;
    int buckets = 0;
    double minPct = -1;

    expect('(');
    skipWs();

    while (peek() != ')' && !eof()) {
      skipWs();
      if (startsWithIgnoreCase("direction=")) {
        pos += 10;
        skipWs();
        direction = readDirectionValue();
      } else if (startsWithIgnoreCase("buckets=")) {
        pos += 8;
        skipWs();
        Object lit = parseLiteral();
        if (!(lit instanceof Number)) throw error("buckets= expects a number");
        buckets = count(lit, "buckets=");
      } else if (startsWithIgnoreCase("minPct=")) {
        pos += 7;
        skipWs();
        Object lit = parseLiteral();
        if (!(lit instanceof Number)) throw error("minPct= expects a number");
        minPct = ((Number) lit).doubleValue();
        if (minPct < 0) throw error("minPct= expects a percentage of 0 or more");
      } else if (peek() != ')' && peek() != ',') {
        throw error("stackprofile() expects direction=, buckets=, or minPct= parameters");
      }
      skipWs();
      if (peek() == ',') {
        pos++;
        skipWs();
      }
    }
    expect(')');

    return new JfrPath.StackProfileOp(direction, buckets, minPct);
  }

  private JfrPath.FlameGraphOp parseFlameGraph() {
    String direction = null;

    expect('(');
    skipWs();

    while (peek() != ')' && !eof()) {
      skipWs();
      if (startsWithIgnoreCase("direction=")) {
        pos += 10;
        skipWs();
        direction = readDirectionValue();
      } else if (peek() != ')' && peek() != ',') {
        throw error("flamegraph() expects direction= parameter");
      }
      skipWs();
      if (peek() == ',') {
        pos++;
        skipWs();
      }
    }
    expect(')');

    return new JfrPath.FlameGraphOp(direction);
  }

  private JfrPath.SelectItem parseSelectItem() {
    // Try to detect if this is an expression or simple field path
    boolean isExpression = detectExpression();

    if (isExpression) {
      // Parse full expression
      JfrPath.Expr expr = parseExpression();
      skipWs();

      // 'as' is required for expressions
      if (!matchKeyword("as")) {
        throw error("Expression selections require 'as alias' clause");
      }
      skipWs();

      String alias = readIdentifier();
      if (alias.isEmpty()) {
        throw error("Expected alias after 'as'");
      }

      return new JfrPath.ExpressionSelection(expr, alias);
    } else {
      // Parse as simple field path
      List<String> fieldPath = parsePathArg();
      skipWs();

      // 'as' is optional for simple fields
      String alias = null;
      if (matchKeyword("as")) {
        skipWs();
        alias = readIdentifier();
        if (alias.isEmpty()) {
          throw error("Expected alias after 'as'");
        }
      }

      return new JfrPath.FieldSelection(fieldPath, alias);
    }
  }

  private boolean detectExpression() {
    // Look ahead to detect expression patterns
    // Simpler approach: scan for expression indicators
    int saved = pos;
    try {
      skipWs();

      // Check for opening parenthesis (grouped expression)
      if (peek() == '(') {
        return true;
      }

      // Check for literal (number or string)
      char first = (char) peek();
      if (Character.isDigit(first)
          || first == '"'
          || first == '\''
          || (first == '.' && Character.isDigit((char) peekAhead(1)))) {
        return true;
      }

      // Scan forward looking for expression indicators
      // Stop at comma or closing paren (end of select item)
      int depth = 0;
      while (!eof()) {
        char c = (char) peek();

        // A backtick-quoted name is one field, whatever it holds (`a-b` is no subtraction)
        if (c == '`') {
          int close = input.indexOf('`', pos + 1);
          if (close < 0) break;
          pos = close + 1;
          continue;
        }

        if (c == '(' && depth == 0) {
          // Check if this is a function call or grouped expression
          // Back up to see if preceded by identifier
          int checkPos = pos - 1;
          while (checkPos >= saved && Character.isWhitespace(input.charAt(checkPos))) {
            checkPos--;
          }
          if (checkPos >= saved
              && (Character.isLetterOrDigit(input.charAt(checkPos))
                  || input.charAt(checkPos) == '_')) {
            // Preceded by identifier - it's a function call
            return true;
          }
          // Parenthesis not preceded by identifier - grouped expression
          return true;
        }

        if (c == '(') depth++;
        if (c == ')') {
          depth--;
          if (depth < 0) break; // End of select item
        }
        if (c == ',' && depth == 0) break; // End of select item

        // Look for arithmetic operators (except division which might be path separator)
        if (depth == 0 && (c == '+' || c == '-' || c == '*')) {
          return true;
        }

        // Look for division: `/` followed by whitespace or digit indicates arithmetic
        if (depth == 0 && c == '/') {
          int nextPos = pos + 1;
          if (nextPos < input.length()) {
            char next = input.charAt(nextPos);
            if (Character.isWhitespace(next)
                || Character.isDigit(next)
                || next == '('
                || next == '"'
                || next == '\'') {
              return true; // Arithmetic division
            }
          }
        }

        pos++;
      }

      return false;
    } finally {
      pos = saved; // Reset position
    }
  }

  private JfrPath.Expr parseExpression() {
    return parseAdditiveExpr();
  }

  private JfrPath.Expr parseAdditiveExpr() {
    JfrPath.Expr left = parseMultiplicativeExpr();

    while (!eof()) {
      skipWs();
      JfrPath.Op op = null;
      if (peek() == '+') {
        op = JfrPath.Op.PLUS;
        pos++;
      } else if (peek() == '-') {
        op = JfrPath.Op.MINUS;
        pos++;
      } else {
        break;
      }

      skipWs();
      JfrPath.Expr right = parseMultiplicativeExpr();
      left = new JfrPath.BinExpr(op, left, right);
    }

    return left;
  }

  private JfrPath.Expr parseMultiplicativeExpr() {
    JfrPath.Expr left = parsePrimaryExpr();

    while (!eof()) {
      skipWs();
      JfrPath.Op op = null;
      if (peek() == '*') {
        op = JfrPath.Op.MULT;
        pos++;
      } else if (peek() == '/') {
        int saved = pos;
        pos++;
        skipWs();
        // Check it's not a path separator by looking if followed by letter (field name)
        // Path separators are followed by field names (letters), not numbers
        if (!Character.isLetter((char) peek())) {
          op = JfrPath.Op.DIV;
        } else {
          pos = saved; // It's a path separator, not division
          break;
        }
      } else {
        break;
      }

      if (op != null) {
        skipWs();
        JfrPath.Expr right = parsePrimaryExpr();
        left = new JfrPath.BinExpr(op, left, right);
      }
    }

    return left;
  }

  private JfrPath.Expr parsePrimaryExpr() {
    skipWs();

    // Parenthesized expression
    if (peek() == '(') {
      pos++;
      JfrPath.Expr expr = parseExpression();
      skipWs();
      expect(')');
      return expr;
    }

    // String literal or template
    if (peek() == '"' || peek() == '\'') {
      return parseStringLiteralOrTemplate();
    }

    // Number literal: 5, -5, .5 and -.5 (#312: -.5 was read as the field path ["-", "5"])
    if (Character.isDigit((char) peek())
        || startsNegativeNumber()
        || (peek() == '.' && Character.isDigit((char) peekAhead(1)))) {
      return new JfrPath.Literal(parseNumberLiteral());
    }

    // A backtick-quoted field name (`_dd.trace.operation`): always a field reference
    if (peek() == '`') {
      return new JfrPath.FieldRef(parsePathArg());
    }

    // Function call or field reference
    int identifierStart = pos; // Save position before reading identifier
    String identifier = readIdentifier();
    if (identifier.isEmpty()) {
      throw error("Expected expression");
    }
    skipWs();

    if (peek() == '(') {
      // Function call
      return parseFunctionCall(identifier);
    } else {
      // Field reference - need to parse full path
      pos = identifierStart; // Reset to start of identifier
      List<String> fieldPath = parsePathArg();
      return new JfrPath.FieldRef(fieldPath);
    }
  }

  private JfrPath.FuncExpr parseFunctionCall(String funcName) {
    expect('(');
    List<JfrPath.Expr> args = new ArrayList<>();

    skipWs();
    while (!eof() && peek() != ')') {
      args.add(parseExpression());
      skipWs();
      if (peek() == ',') {
        pos++;
        skipWs();
      }
    }

    expect(')');
    return new JfrPath.FuncExpr(funcName, args);
  }

  private JfrPath.Expr parseStringLiteralOrTemplate() {
    // First pass: parse the string and check if it contains ${...}
    String rawString = parseStringLiteral();

    // Check if the string contains ${...} patterns
    boolean hasTemplates = rawString.contains("${");
    if (!hasTemplates) {
      // Simple string literal
      return new JfrPath.Literal(rawString);
    }

    // Parse as string template
    List<String> parts = new ArrayList<>();
    List<JfrPath.Expr> expressions = new ArrayList<>();

    StringBuilder currentPart = new StringBuilder();
    int i = 0;
    while (i < rawString.length()) {
      if (i < rawString.length() - 1
          && rawString.charAt(i) == '$'
          && rawString.charAt(i + 1) == '{') {
        // Found ${, save current part and parse expression
        parts.add(currentPart.toString());
        currentPart = new StringBuilder();

        // Find matching }
        i += 2; // Skip ${
        int exprStart = i;
        int braceCount = 1;
        while (i < rawString.length() && braceCount > 0) {
          if (rawString.charAt(i) == '{') {
            braceCount++;
          } else if (rawString.charAt(i) == '}') {
            braceCount--;
          }
          i++;
        }

        if (braceCount != 0) {
          throw error("Unclosed ${ in string template");
        }

        // Parse the expression inside ${...}
        String exprText = rawString.substring(exprStart, i - 1);
        JfrPath.Expr expr = parseEmbeddedExpression(exprText);
        expressions.add(expr);
      } else {
        currentPart.append(rawString.charAt(i));
        i++;
      }
    }

    // Add final part
    parts.add(currentPart.toString());

    if (expressions.isEmpty()) {
      // No expressions found, return as literal
      return new JfrPath.Literal(rawString);
    }

    return new JfrPath.StringTemplate(parts, expressions);
  }

  private JfrPath.Expr parseEmbeddedExpression(String exprText) {
    // Create a temporary parser for the embedded expression
    JfrPathParser exprParser = new JfrPathParser(exprText);
    return exprParser.parseExpression();
  }

  private String parseStringLiteral() {
    char quote = (char) peek();
    expect(quote);

    StringBuilder sb = new StringBuilder();
    while (!eof() && peek() != quote) {
      char c = (char) peek();
      pos++;
      if (c == '\\' && !eof()) {
        char next = (char) peek();
        pos++;
        switch (next) {
          case 'n' -> sb.append('\n');
          case 't' -> sb.append('\t');
          case '\\' -> sb.append('\\');
          case '"' -> sb.append('"');
          case '\'' -> sb.append('\'');
          default -> sb.append(next);
        }
      } else {
        sb.append(c);
      }
    }

    expect(quote);
    return sb.toString();
  }

  private Object parseNumberLiteral() {
    int start = pos;

    if (peek() == '-') {
      pos++;
    }

    boolean hasDecimal = false;
    while (!eof() && (Character.isDigit((char) peek()) || peek() == '.')) {
      if (peek() == '.') {
        if (hasDecimal) break; // Second decimal point, stop
        hasDecimal = true;
      }
      pos++;
    }

    String numStr = input.substring(start, pos);
    try {
      if (hasDecimal) {
        return Double.parseDouble(numStr);
      } else {
        return Long.parseLong(numStr);
      }
    } catch (NumberFormatException e) {
      throw error("Invalid number: " + numStr);
    }
  }

  private int peekAhead(int offset) {
    int idx = pos + offset;
    return (idx >= 0 && idx < input.length()) ? input.charAt(idx) : -1;
  }

  private boolean matchKeyword(String keyword) {
    int saved = pos;
    skipWs();
    String token = readIdentifier();
    if (keyword.equalsIgnoreCase(token)) {
      return true;
    }
    pos = saved;
    return false;
  }

  private String readIdentifier() {
    int start = pos;
    while (!eof() && (Character.isLetterOrDigit((char) peek()) || peek() == '_' || peek() == '-')) {
      pos++;
    }
    return input.substring(start, pos);
  }

  private void expect(char c) {
    if (eof() || input.charAt(pos) != c) throw error("Expected '" + c + "'");
    pos++;
  }

  private int peek() {
    return eof() ? -1 : input.charAt(pos);
  }

  /**
   * A count argument: a literal may be negative since #304, a count may not ("fromIndex(0) >
   * toIndex(-1)" otherwise).
   */
  private int count(Object lit, String what) {
    Number num = (Number) lit;
    double d = num.doubleValue();
    // Whole, 0 or more, and an int: (int) 3000000000 wrapped to a negative count
    if (d < 0 || d != Math.rint(d) || d > Integer.MAX_VALUE) {
      throw error(what + " expects a whole count of 0 or more, at most " + Integer.MAX_VALUE);
    }
    return num.intValue();
  }

  /** Whether a minus sign followed by a digit or a decimal point and digit starts here. */
  private boolean startsNegativeNumber() {
    if (peek() != '-' || pos + 1 >= input.length()) {
      return false;
    }
    char next = input.charAt(pos + 1);
    return Character.isDigit(next)
        || (next == '.' && pos + 2 < input.length() && Character.isDigit(input.charAt(pos + 2)));
  }

  private boolean eof() {
    return pos >= input.length();
  }

  private IllegalArgumentException error(String msg) {
    return new IllegalArgumentException(msg + " [at " + pos + "]");
  }
}
