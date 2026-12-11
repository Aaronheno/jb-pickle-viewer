package io.github.aaronheno.pickleviewer.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Parses the Python literal in an .npy header: dicts, tuples, lists, strings, integers, True, False and None.
 * Dicts become {@code Map<String, Object>}, tuples and lists become {@code List<Object>}.
 */
final class PyLiteral {
  private final String s;
  private int i;

  private PyLiteral(String s) { this.s = s; }

  static Object parse(String s) {
    PyLiteral p = new PyLiteral(s);
    Object v = p.value(0);
    p.ws();
    if (p.i != s.length()) throw p.error("unexpected text");
    return v;
  }

  private IllegalArgumentException error(String what) {
    return new IllegalArgumentException(what + " at character " + i + " of the header");
  }

  private void ws() {
    while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
  }

  private Object value(int depth) {
    if (depth > 64) throw error("nesting too deep");
    ws();
    if (i >= s.length()) throw error("unexpected end");
    char c = s.charAt(i);
    if (c == '{') {
      Map<String, Object> map = new LinkedHashMap<>();
      i++;
      while (true) {
        ws();
        if (i < s.length() && s.charAt(i) == '}') { i++; return map; }
        Object k = value(depth + 1);
        ws();
        if (i >= s.length() || s.charAt(i) != ':') throw error("':' expected");
        i++;
        map.put(String.valueOf(k), value(depth + 1));
        if (!separator('}')) throw error("',' or '}' expected");
      }
    }
    if (c == '(' || c == '[') {
      char close = c == '(' ? ')' : ']';
      List<Object> list = new ArrayList<>();
      i++;
      while (true) {
        ws();
        if (i < s.length() && s.charAt(i) == close) { i++; return list; }
        list.add(value(depth + 1));
        if (!separator(close)) throw error("',' or '" + close + "' expected");
      }
    }
    if (c == '\'' || c == '"') return string(c);
    if (c == '-' || c == '+' || Character.isDigit(c)) {
      int start = i++;
      while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
      String digits = s.substring(start, i);
      if (i < s.length() && (s.charAt(i) == 'L' || s.charAt(i) == 'l')) i++; // Python 2 longs
      if (digits.length() > 30) throw error("number too long");
      BigInteger v = new BigInteger(digits);
      return v.bitLength() < 64 ? (Object) v.longValue() : v;
    }
    for (String word : new String[]{"True", "False", "None"}) {
      if (s.startsWith(word, i)) {
        i += word.length();
        return word.equals("None") ? null : word.equals("True");
      }
    }
    throw error("unexpected '" + c + "'");
  }

  /** Consumes ',' or peeks the closing bracket; returns false when neither follows. */
  private boolean separator(char close) {
    ws();
    if (i < s.length() && s.charAt(i) == ',') { i++; return true; }
    return i < s.length() && s.charAt(i) == close;
  }

  private String string(char quote) {
    StringBuilder sb = new StringBuilder();
    i++;
    while (true) {
      if (i >= s.length()) throw error("unterminated string");
      char c = s.charAt(i++);
      if (c == quote) return sb.toString();
      if (c != '\\' || i >= s.length()) { sb.append(c); continue; }
      char e = s.charAt(i++);
      switch (e) {
        case 'n' -> sb.append('\n');
        case 't' -> sb.append('\t');
        case 'r' -> sb.append('\r');
        case '0' -> sb.append('\0');
        case 'x', 'u', 'U' -> {
          int n = e == 'x' ? 2 : e == 'u' ? 4 : 8;
          if (i + n > s.length()) throw error("bad escape");
          try {
            sb.appendCodePoint(Integer.parseInt(s.substring(i, i + n), 16));
          } catch (IllegalArgumentException ex) {
            throw error("bad escape");
          }
          i += n;
        }
        default -> sb.append(e);
      }
    }
  }
}
