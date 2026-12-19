package io.jafar.shell.exploratory;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * A {@code --format json} answer in a form two answers can be compared in: object keys sorted,
 * decimals to 10 significant digits (a sum over chunks read in parallel adds in another order),
 * whole numbers exactly and apart from decimals, and, unless the query orders its rows, the rows
 * sorted. Text that is not JSON is compared as it is.
 */
final class Canonical {
  private static final MathContext DIGITS = new MathContext(10);

  private Canonical() {}

  static String of(String output, boolean ordered) {
    JsonElement json;
    try {
      json = JsonParser.parseString(output);
    } catch (RuntimeException e) {
      return output.strip();
    }
    if (json.isJsonArray() && !ordered) {
      List<String> rows = new ArrayList<>();
      for (JsonElement row : json.getAsJsonArray()) {
        rows.add(render(row));
      }
      rows.sort(null);
      return String.join("\n", rows);
    }
    return render(json);
  }

  private static String render(JsonElement e) {
    if (e == null || e.isJsonNull()) {
      return "null";
    }
    if (e.isJsonArray()) {
      JsonArray a = e.getAsJsonArray();
      List<String> items = new ArrayList<>();
      for (JsonElement x : a) {
        items.add(render(x));
      }
      return "[" + String.join(",", items) + "]";
    }
    if (e.isJsonObject()) {
      JsonObject o = e.getAsJsonObject();
      Map<String, String> sorted = new TreeMap<>();
      for (Map.Entry<String, JsonElement> m : o.entrySet()) {
        sorted.put(m.getKey(), render(m.getValue()));
      }
      StringBuilder sb = new StringBuilder("{");
      sorted.forEach((k, v) -> sb.append(k).append('=').append(v).append(','));
      return sb.append('}').toString();
    }
    JsonPrimitive p = e.getAsJsonPrimitive();
    if (p.isNumber()) {
      String text = p.getAsString();
      if (text.matches("-?\\d+")) {
        return text; // a whole number is exact, and stays apart from a decimal: 2 is not 2.0
      }
      try {
        return new BigDecimal(text).round(DIGITS).stripTrailingZeros().toPlainString() + "d";
      } catch (NumberFormatException nan) {
        return text;
      }
    }
    return p.toString();
  }
}
