package io.github.aaronheno.pickleviewer.core;

import java.util.ArrayList;
import java.util.List;

/** A description of one value in a pickle. It is never a live Python object. */
public final class PNode {
  public enum Kind { NONE, BOOL, INT, FLOAT, STR, BYTES, BYTEARRAY, LIST, TUPLE, DICT, SET, FROZENSET, GLOBAL, OBJECT, ARRAY, TEXT }

  /** A child as shown in the tree: a dict key, a list index, "args", "state", or null for set members. */
  public record Entry(String key, PNode value) {}

  /** A module-level name the pickle refers to (GLOBAL, STACK_GLOBAL, INST). */
  public record Global(String module, String name) {
    @Override public String toString() { return module + "." + name; }
  }

  public Kind kind;
  /** Boolean, Number, Double, String (STR, TEXT), byte[] prefix (BYTES), Global, or DType for dtype objects. */
  public Object value;
  /** Full payload length in bytes for STR/BYTES; item count for containers and appended items of objects. */
  public long size;
  /** Effective class name of an OBJECT, e.g. "pandas.core.frame.DataFrame". */
  public String cls;
  /** Overrides the default label; set by the recognisers. */
  public String label;
  /** Dimmed extra text after the label. */
  public String note;
  public List<Entry> children;
  /** True when only a prefix of a long string or bytes payload was kept. */
  public boolean cut;
  /** Created after the parser's node budget ran out; see PickleParser. */
  boolean scan;
  /** May be a joblib NumpyArrayWrapper to joblib.load: the class, an instance not yet read, or a value made from one. */
  boolean mayWrap;
  /** A BUILD gave it a state other than a dict, which can set any attribute, __class__ too. */
  boolean slotState;
  /** A dict with a "__class__" key, or a key only running the pickle gives: as a slot state it can set the class. */
  boolean setsClass;
  /** Fetched again by GET or DUP, so a call may have changed it since it was made. */
  boolean reused;
  /** Made by numpy.dtype or by a call that can return its argument itself: it may be a dtype the file built before. */
  boolean mayBeDtype;

  public PNode(Kind kind) { this.kind = kind; }

  public PNode(Kind kind, Object value) { this.kind = kind; this.value = value; }

  public static PNode text(String s) { return new PNode(Kind.TEXT, s); }

  public List<Entry> children() {
    if (children == null) children = new ArrayList<>();
    return children;
  }

  public int childCount() { return children == null ? 0 : children.size(); }

  /** The value of the child with this key, or null. */
  public PNode child(String key) {
    if (children != null) for (Entry e : children) if (key.equals(e.key())) return e.value();
    return null;
  }

  /** Items of a tuple or list, in order. */
  public List<PNode> items() {
    List<PNode> out = new ArrayList<>();
    if (children != null) for (Entry e : children) out.add(e.value());
    return out;
  }

  public String str() { return kind == Kind.STR ? (String) value : null; }

  public boolean isContainer() {
    return switch (kind) { case LIST, TUPLE, DICT, SET, FROZENSET -> true; default -> false; };
  }

  /** The text shown for this node in the tree, without its key. */
  public String label() {
    if (label != null) return label;
    return switch (kind) {
      case LIST, TUPLE, DICT, SET, FROZENSET -> {
        String inline = inlineIfSimple();
        yield inline != null ? inline : kind.name().toLowerCase();
      }
      case OBJECT -> cls + "(...)";
      default -> inline(200);
    };
  }

  /** The dimmed text after the label: sizes, notes from the recognisers. */
  public String detail() {
    String sizeText = switch (kind) {
      case LIST, TUPLE, SET, FROZENSET -> size == 1 ? "1 item" : String.format("%,d items", size);
      case DICT -> size == 1 ? "1 key" : String.format("%,d keys", size);
      case STR, BYTES, BYTEARRAY -> cut || size > 200 ? String.format("%,d bytes", size) : null;
      default -> null;
    };
    if (isContainer() && childCount() < size) sizeText += String.format(", first %,d shown", childCount());
    if (sizeText == null) return note;
    return note == null ? sizeText : sizeText + " · " + note;
  }

  private String inlineIfSimple() {
    if (childCount() > 8 || childCount() < size) return null;
    for (Entry e : children()) if (e.value().isContainer() || e.value().kind == Kind.OBJECT || e.value().kind == Kind.ARRAY) return null;
    String s = inline(60);
    return s.endsWith("…") ? null : s;
  }

  /** A one-line Python-like rendering, cut at about {@code max} characters. Depth-limited, so cycles are safe. */
  public String inline(int max) {
    StringBuilder sb = new StringBuilder();
    inline(sb, max, 3);
    return sb.length() > max ? sb.substring(0, max) + "…" : sb.toString();
  }

  private void inline(StringBuilder sb, int max, int depth) {
    if (sb.length() > max) return;
    switch (kind) {
      case NONE -> sb.append("None");
      case BOOL -> sb.append((Boolean) value ? "True" : "False");
      case INT -> sb.append(value == null ? "<large int>" : value.toString());
      case FLOAT -> sb.append(pyFloat((Double) value));
      case STR -> sb.append(repr((String) value, max - sb.length()));
      case BYTES -> sb.append(bytesRepr((byte[]) value, max - sb.length()));
      case BYTEARRAY -> sb.append("bytearray(").append(bytesRepr((byte[]) value, max - sb.length())).append(')');
      case GLOBAL -> sb.append(value);
      case TEXT -> sb.append(value);
      case OBJECT, ARRAY -> sb.append(label != null ? label : shortName(cls) + "(...)");
      case LIST, TUPLE, SET, FROZENSET, DICT -> {
        String open = switch (kind) { case LIST -> "["; case TUPLE -> "("; case DICT, SET -> "{"; default -> "frozenset({"; };
        String close = switch (kind) { case LIST -> "]"; case TUPLE -> childCount() == 1 ? ",)" : ")"; case DICT, SET -> "}"; default -> "})"; };
        if (kind == Kind.SET && size == 0) { sb.append("set()"); return; }
        sb.append(open);
        if (depth == 0 && childCount() > 0) sb.append("…");
        else {
          boolean first = true;
          for (Entry e : children()) {
            if (sb.length() > max) break;
            if (!first) sb.append(", ");
            first = false;
            if (kind == Kind.DICT) sb.append(e.key()).append(": ");
            e.value().inline(sb, max, depth - 1);
          }
          if (childCount() < size) sb.append(", …");
        }
        sb.append(close);
      }
    }
  }

  static String shortName(String qualified) {
    if (qualified == null) return "?";
    int dot = qualified.lastIndexOf('.');
    return dot < 0 ? qualified : qualified.substring(dot + 1);
  }

  public static String pyFloat(double d) {
    if (Double.isNaN(d)) return "nan";
    if (Double.isInfinite(d)) return d > 0 ? "inf" : "-inf";
    String s = Double.toString(d);
    int e = s.indexOf('E');
    if (e < 0) return s;
    String mant = s.substring(0, e);
    if (mant.endsWith(".0")) mant = mant.substring(0, mant.length() - 2);
    int exp = Integer.parseInt(s.substring(e + 1));
    return mant + "e" + (exp < 0 ? "-" : "+") + (Math.abs(exp) < 10 ? "0" : "") + Math.abs(exp);
  }

  public static String repr(String s, int max) {
    StringBuilder sb = new StringBuilder("'");
    for (int i = 0; i < s.length(); i++) {
      if (sb.length() > Math.max(max, 8)) { sb.append("…"); break; }
      char c = s.charAt(i);
      switch (c) {
        case '\\' -> sb.append("\\\\");
        case '\'' -> sb.append("\\'");
        case '\n' -> sb.append("\\n");
        case '\r' -> sb.append("\\r");
        case '\t' -> sb.append("\\t");
        default -> {
          if (c < 0x20 || c == 0x7f) sb.append(String.format("\\x%02x", (int) c));
          else sb.append(c);
        }
      }
    }
    return sb.append('\'').toString();
  }

  public static String bytesRepr(byte[] b, int max) {
    StringBuilder sb = new StringBuilder("b'");
    for (byte x : b) {
      if (sb.length() > Math.max(max, 8)) { sb.append("…"); break; }
      int c = x & 0xff;
      if (c == '\\' || c == '\'') sb.append('\\').append((char) c);
      else if (c == '\n') sb.append("\\n");
      else if (c >= 0x20 && c < 0x7f) sb.append((char) c);
      else sb.append(String.format("\\x%02x", c));
    }
    return sb.append('\'').toString();
  }
}
