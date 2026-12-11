package io.github.aaronheno.pickleviewer.core;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A NumPy dtype: kind, item size, byte order and, for structured dtypes, the fields. */
public final class DType {
  /** A field of a structured dtype; {@code count} is the element count of a sub-array field. Padding fields have an empty name. */
  public record Field(String name, DType type, int offset, int count) {}

  private static final Pattern DESCR = Pattern.compile("([<>|=]?)([biufcSaUVOMm])(\\d*)(?:\\[(\\w+)\\])?");

  public final char kind;
  public final int size;
  public final boolean big;
  public final String unit;
  public final List<Field> fields;

  private DType(char kind, int size, boolean big, String unit, List<Field> fields) {
    this.kind = kind;
    this.size = size;
    this.big = big;
    this.unit = unit;
    this.fields = fields;
  }

  /** Parses a dtype string such as {@code <f8}, {@code |b1}, {@code <U5}, {@code |S3}, {@code |O}, {@code <M8[ns]}. */
  public static DType parse(String s) {
    Matcher m = DESCR.matcher(s.trim());
    if (!m.matches()) throw new IllegalArgumentException("unsupported dtype '" + s + "'");
    char kind = m.group(2).charAt(0) == 'a' ? 'S' : m.group(2).charAt(0);
    int n;
    try {
      n = m.group(3).isEmpty() ? (kind == 'O' ? 8 : kind == 'b' ? 1 : -1) : Integer.parseInt(m.group(3));
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("dtype size too large in '" + s + "'");
    }
    if (n < 0) throw new IllegalArgumentException("dtype '" + s + "' has no size");
    int size = kind == 'U' ? Math.multiplyExact(n, 4) : n;
    boolean ok = switch (kind) {
      case 'b' -> size == 1;
      case 'i', 'u' -> size == 1 || size == 2 || size == 4 || size == 8;
      case 'f' -> size == 2 || size == 4 || size == 8 || size == 12 || size == 16;
      case 'c' -> size == 8 || size == 16 || size == 24 || size == 32;
      case 'M', 'm' -> size == 8;
      case 'O' -> size == 4 || size == 8;
      default -> true;
    };
    if (!ok) throw new IllegalArgumentException("unsupported dtype '" + s + "'");
    return new DType(kind, size, m.group(1).equals(">"), m.group(4), null);
  }

  public DType withByteOrder(char order) {
    return new DType(kind, size, order == '>', unit, fields);
  }

  public DType withUnit(String unit) {
    return new DType(kind, size, big, unit, fields);
  }

  public DType withSize(int size) {
    return new DType(kind, size, big, unit, fields);
  }

  /** NumPy's {@code hasobject}: the items are, or contain, Python objects. */
  public boolean hasObject() {
    return kind == 'O' || fields != null && fields.stream().anyMatch(f -> f.type().hasObject());
  }

  public static DType structured(List<Field> fields, int size) {
    return new DType('V', size, false, null, List.copyOf(fields));
  }

  /** Builds a dtype from an .npy header descr: a string, or a list of (name, descr[, shape]) tuples. */
  public static DType fromDescr(Object descr) {
    if (descr instanceof String s) return parse(s);
    if (!(descr instanceof List<?> list)) throw new IllegalArgumentException("unsupported dtype description " + descr);
    List<Field> fields = new ArrayList<>();
    int offset = 0;
    for (Object item : list) {
      if (!(item instanceof List<?> t) || t.size() < 2) throw new IllegalArgumentException("bad structured dtype field " + item);
      Object n = t.get(0);
      String name = n instanceof List<?> titled && titled.size() == 2 ? String.valueOf(titled.get(1)) : String.valueOf(n);
      DType type = fromDescr(t.get(1));
      int count = 1;
      if (t.size() > 2) {
        Object shape = t.get(2);
        for (Object d : shape instanceof List<?> dims ? dims : List.of(shape)) {
          if (toLong(d) < 0) throw new IllegalArgumentException("negative dimension in field " + name);
          count = Math.multiplyExact(count, Math.toIntExact(toLong(d)));
        }
      }
      fields.add(new Field(name, type, offset, count));
      offset = Math.addExact(offset, Math.multiplyExact(type.size, count));
    }
    return structured(fields, offset);
  }

  static long toLong(Object o) {
    if (o instanceof Number num) return num.longValue();
    throw new IllegalArgumentException("expected a number, got " + o);
  }

  public boolean isNumeric() { return kind == 'b' || kind == 'i' || kind == 'u' || (kind == 'f' && size <= 8); }

  /** Descriptor in .npy form, such as {@code <f8}. */
  public String descr() {
    if (fields != null) {
      StringBuilder sb = new StringBuilder("[");
      for (Field f : fields) {
        if (sb.length() > 1) sb.append(", ");
        sb.append("('").append(f.name()).append("', ").append(f.type().descr());
        if (f.count() > 1) sb.append(", (").append(f.count()).append(",)");
        sb.append(')');
      }
      return sb.append(']').toString();
    }
    char order = size == 1 || kind == 'S' || kind == 'V' || kind == 'O' || kind == 'b' ? '|' : big ? '>' : '<';
    return order + String.valueOf(kind) + (kind == 'U' ? size / 4 : size) + (unit != null ? "[" + unit + "]" : "");
  }

  /** NumPy's name: float64, int32, bool, <U5, |S3, object, datetime64[ns], or the structured descr. */
  public String name() {
    return switch (kind) {
      case 'b' -> "bool";
      case 'i' -> "int" + size * 8;
      case 'u' -> "uint" + size * 8;
      case 'f' -> "float" + size * 8;
      case 'c' -> "complex" + size * 8;
      case 'O' -> "object";
      case 'M' -> "datetime64" + (unit != null ? "[" + unit + "]" : "");
      case 'm' -> "timedelta64" + (unit != null ? "[" + unit + "]" : "");
      default -> descr();
    };
  }

  private ByteBuffer buf(byte[] b) { return ByteBuffer.wrap(b).order(big ? ByteOrder.BIG_ENDIAN : ByteOrder.LITTLE_ENDIAN); }

  /** The element at {@code off}, for statistics. Only valid when {@link #isNumeric()}. */
  public double number(byte[] b, int off) {
    ByteBuffer bb = buf(b);
    return switch (kind) {
      case 'b' -> b[off] != 0 ? 1 : 0;
      case 'i' -> switch (size) { case 1 -> b[off]; case 2 -> bb.getShort(off); case 4 -> bb.getInt(off); default -> bb.getLong(off); };
      case 'u' -> switch (size) {
        case 1 -> b[off] & 0xff;
        case 2 -> bb.getShort(off) & 0xffff;
        case 4 -> bb.getInt(off) & 0xffffffffL;
        default -> { long v = bb.getLong(off); yield v >= 0 ? v : (double) (v >>> 1) * 2 + (v & 1); }
      };
      case 'f' -> switch (size) { case 2 -> Float.float16ToFloat(bb.getShort(off)); case 4 -> bb.getFloat(off); default -> bb.getDouble(off); };
      default -> Double.NaN;
    };
  }

  /** Formats the element at {@code off} as NumPy would print it, without quotes around strings. */
  public String format(byte[] b, int off) {
    if (off < 0 || off + size > b.length) return "";
    ByteBuffer bb = buf(b);
    return switch (kind) {
      case 'b' -> b[off] != 0 ? "True" : "False";
      case 'i' -> String.valueOf((long) number(b, off));
      case 'u' -> size == 8 ? Long.toUnsignedString(bb.getLong(off)) : String.valueOf((long) number(b, off));
      case 'f' -> switch (size) {
        case 2 -> PNode.pyFloat(Float.float16ToFloat(bb.getShort(off)));
        case 4 -> pyFloat32(bb.getFloat(off));
        case 8 -> PNode.pyFloat(bb.getDouble(off));
        // shortcut: long double (float96/float128) is shown as raw bytes, decode the 80-bit format if users ask.
        default -> hex(b, off, size);
      };
      case 'c' -> switch (size) {
        case 8 -> complex(pyFloat32(bb.getFloat(off)), pyFloat32(bb.getFloat(off + 4)), bb.getFloat(off + 4) < 0);
        case 16 -> complex(PNode.pyFloat(bb.getDouble(off)), PNode.pyFloat(bb.getDouble(off + 8)), bb.getDouble(off + 8) < 0);
        default -> hex(b, off, size);
      };
      case 'U' -> {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < size / 4; i++) {
          int cp = bb.getInt(off + 4 * i);
          if (cp == 0) break;
          if (Character.isValidCodePoint(cp)) sb.appendCodePoint(cp); else sb.append('�');
        }
        yield sb.toString();
      }
      case 'S' -> {
        int end = off + size;
        while (end > off && b[end - 1] == 0) end--;
        String r = PNode.bytesRepr(java.util.Arrays.copyOfRange(b, off, end), Integer.MAX_VALUE);
        yield r.substring(2, r.length() - 1);
      }
      // shortcut: datetime64/timedelta64 show the raw integer and unit, convert to calendar dates when someone needs it.
      case 'M', 'm' -> {
        long v = bb.getLong(off);
        yield v == Long.MIN_VALUE ? "NaT" : v + (unit != null ? " " + unit : "");
      }
      case 'O' -> "<object>";
      default -> fields != null ? formatStruct(b, off) : hex(b, off, size);
    };
  }

  private String formatStruct(byte[] b, int off) {
    StringBuilder sb = new StringBuilder("(");
    boolean first = true;
    for (Field f : fields) {
      if (f.name().isEmpty()) continue;
      if (!first) sb.append(", ");
      first = false;
      sb.append(formatField(f, b, off));
    }
    return sb.append(')').toString();
  }

  /** One field of the structured element that starts at {@code off}. */
  public String formatField(Field f, byte[] b, int off) {
    if (f.count() == 1) return f.type().format(b, off + f.offset());
    StringBuilder sb = new StringBuilder("[");
    for (int i = 0; i < Math.min(f.count(), 16); i++) {
      if (i > 0) sb.append(", ");
      sb.append(f.type().format(b, off + f.offset() + i * f.type().size));
    }
    return sb.append(f.count() > 16 ? ", …]" : "]").toString();
  }

  private static String complex(String re, String im, boolean negative) {
    return "(" + re + (negative ? "" : "+") + im + "j)";
  }

  private static String pyFloat32(float f) {
    if (Float.isNaN(f) || Float.isInfinite(f)) return PNode.pyFloat(f);
    String s = Float.toString(f);
    return s.contains("E") ? PNode.pyFloat(Double.parseDouble(s)) : s;
  }

  private static String hex(byte[] b, int off, int n) {
    StringBuilder sb = new StringBuilder("0x");
    for (int i = 0; i < n; i++) sb.append(String.format("%02x", b[off + i] & 0xff));
    return sb.toString();
  }

  @Override public String toString() { return name(); }
}
