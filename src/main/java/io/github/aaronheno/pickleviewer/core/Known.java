package io.github.aaronheno.pickleviewer.core;

import io.github.aaronheno.pickleviewer.core.PNode.Entry;
import io.github.aaronheno.pickleviewer.core.PNode.Kind;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Recognises common shapes (NumPy arrays and dtypes, pandas and scikit-learn objects) and labels them helpfully. */
final class Known {
  private Known() {}

  private static final Pattern NUMPY = Pattern.compile("numpy\\.(_core|core)\\.(multiarray|numeric)\\.(_reconstruct|_frombuffer|scalar)");
  // shortcut: arrays inside pickles preview 100 values, or 50 rows of 20 columns, open a table for them if users want more.
  static final int PREVIEW_VALUES = 100, PREVIEW_ROWS = 50, PREVIEW_COLS = 20;

  private static String numpyMember(String name) {
    var m = name == null ? null : NUMPY.matcher(name);
    return m != null && m.matches() ? m.group(3) : null;
  }

  static boolean isJoblibWrapper(PNode obj) {
    return obj.kind == Kind.OBJECT && isJoblibWrapper(obj.cls);
  }

  static boolean isJoblibWrapper(String cls) {
    return cls != null && cls.endsWith("numpy_pickle.NumpyArrayWrapper");
  }

  /** Called after REDUCE/NEWOBJ/INST/OBJ built {@code obj} from {@code callable(*args)}. */
  static void afterCall(PNode obj, String callable, PNode args) {
    if (callable == null) return;
    List<PNode> a = args.items();
    String member = numpyMember(callable);
    if (callable.equals("numpy.dtype") && !a.isEmpty() && a.get(0).str() != null) {
      obj.label = "dtype('" + a.get(0).str() + "')";
      try {
        obj.value = DType.parse(a.get(0).str());
      } catch (RuntimeException ignored) {
        obj.note = "dtype not supported by this viewer";
      }
    } else if ("_reconstruct".equals(member)) {
      obj.label = "numpy.ndarray";
    } else if ("_frombuffer".equals(member) && a.size() >= 4) {
      makeArray(obj, dtypeOf(a.get(1)), ints(a.get(2)), "F".equals(a.get(3).str()), a.get(0));
    } else if ("scalar".equals(member) && a.size() >= 2) {
      DType dt = dtypeOf(a.get(0));
      if (dt != null && dt.kind != 'O' && a.get(1).value instanceof byte[] b) obj.label = "numpy." + dt.name() + "(" + dt.format(b, 0) + ")";
    } else if ((callable.equals("_codecs.encode") || callable.equals("codecs.encode")) && a.size() == 2 && a.get(0).str() != null
        && "latin1".equals(a.get(1).str())) {
      // Protocols 0 to 2 store bytes as _codecs.encode(text, 'latin1'): show them as the bytes they are.
      PNode text = a.get(0);
      obj.kind = Kind.BYTES;
      obj.value = text.str().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
      obj.size = text.cut ? text.size : ((byte[]) obj.value).length;
      obj.cut = text.cut;
      obj.children = null;
    }
  }

  private static final java.util.Set<String> PANDAS_TABLES = java.util.Set.of(
      "pandas.DataFrame", "pandas.core.frame.DataFrame", "pandas.Series", "pandas.core.series.Series");

  /** Column names of a pickled DataFrame: state['_mgr'] = BlockManager(blocks, [columns, index]), columns = _new_Index(cls, {'data': array}). */
  private static String pandasColumns(PNode state) {
    PNode mgr = state.child("'_mgr'");
    PNode args = mgr == null ? null : mgr.child("args");
    if (args == null || args.items().size() < 2) return null;
    List<PNode> axes = args.items().get(1).items();
    PNode indexArgs = axes.isEmpty() ? null : axes.get(0).child("args");
    if (indexArgs == null || indexArgs.items().size() < 2) return null;
    PNode data = indexArgs.items().get(1).child("'data'");
    if (data != null && data.kind == Kind.OBJECT && data.child("state") != null) {
      // pandas 3 keeps string column names in a StringArray: NDArrayBacked(cls, ...) with state (dtype, ndarray).
      for (PNode s : data.child("state").items()) if (s.kind == Kind.ARRAY) data = s;
    }
    if (data == null || data.kind != Kind.ARRAY) return null;
    StringBuilder sb = new StringBuilder();
    for (Entry e : data.children()) {
      if (sb.length() > 150) { sb.append(", …"); break; }
      sb.append(sb.isEmpty() ? "" : ", ").append(e.value().inline(40));
    }
    return data.childCount() + (data.childCount() == 1 ? " column: " : " columns: ") + sb;
  }

  /** Called after BUILD gave {@code obj} its {@code state}. */
  static void afterBuild(PNode obj, PNode state) {
    if (obj.kind != Kind.OBJECT || obj.cls == null) return;
    List<PNode> s = state.items();
    if (obj.cls.equals("numpy.dtype") && obj.value instanceof DType dt) {
      if (s.size() > 1 && s.get(1).str() != null && !s.get(1).str().isEmpty()) dt = dt.withByteOrder(s.get(1).str().charAt(0));
      if ((dt.kind == 'M' || dt.kind == 'm') && s.size() > 8) {
        List<PNode> meta = s.get(8).items();
        if (meta.size() > 1 && !meta.get(1).items().isEmpty() && meta.get(1).items().get(0).value instanceof byte[] unit) {
          dt = dt.withUnit(new String(unit, java.nio.charset.StandardCharsets.US_ASCII));
        }
      }
      // NumPy takes the item size of S, U and V dtypes from the state ('S1' can become |S5), and whether items are objects
      // from the flags, which joblib.load then reads as a nested pickle. A state this viewer cannot match is not used.
      boolean flexible = "SUV".indexOf(dt.kind) >= 0;
      if (flexible && s.size() > 5 && s.get(5).value instanceof Long n && n >= 0 && n <= Integer.MAX_VALUE) dt = dt.withSize(n.intValue());
      else if (flexible) dt = null;
      if (dt != null && dt.kind == 'V' && s.size() > 5) dt = structured(dt, s.get(3), s.get(4));
      if (dt == null || s.size() < 8 || !(s.get(7).value instanceof Long flags) || ((flags & 1) != 0) != dt.hasObject()) {
        obj.value = null;
        obj.note = "this viewer cannot read the dtype's pickled state";
        return;
      }
      obj.value = dt;
      obj.label = "dtype('" + (dt.big ? dt.descr() : dt.name()) + "')";
    } else if ("_reconstruct".equals(numpyMember(obj.cls)) && (s.size() == 5 || s.size() == 4)) {
      if (s.size() == 5) s = s.subList(1, 5);
      makeArray(obj, dtypeOf(s.get(1)), ints(s.get(0)), s.get(2).kind == Kind.BOOL && (Boolean) s.get(2).value, s.get(3));
    } else if (obj.cls.startsWith("sklearn.") && state.kind == Kind.DICT && state.child("'_sklearn_version'") != null) {
      describeEstimator(obj, state);
    } else if (PANDAS_TABLES.contains(obj.cls)) {
      String columns = obj.cls.endsWith("DataFrame") ? pandasColumns(state) : null;
      obj.note = (columns != null ? columns + " · " : "")
          + "the pickled structure is listed below; this version does not rebuild the table itself";
    }
  }

  private static DType structured(DType dt, PNode names, PNode fields) {
    if (names.kind != Kind.TUPLE || fields.kind != Kind.DICT) return dt;
    List<DType.Field> out = new ArrayList<>();
    for (PNode n : names.items()) {
      if (n.str() == null) return dt;
      PNode f = fields.child(n.inline(Integer.MAX_VALUE));
      if (f == null || f.childCount() < 2) return dt;
      DType ft = dtypeOf(f.items().get(0));
      Object off = f.items().get(1).value;
      if (ft == null || !(off instanceof Number o)) return dt;
      // shortcut: sub-array fields of pickled structured dtypes show as raw bytes, unpack their (base, shape) if needed.
      out.add(new DType.Field(n.str(), ft, o.intValue(), 1));
    }
    return DType.structured(out, dt.size);
  }

  private static void describeEstimator(PNode obj, PNode state) {
    StringBuilder params = new StringBuilder();
    boolean fitted = false;
    for (Entry e : state.children()) {
      String k = e.key();
      if (k == null || !k.startsWith("'")) continue;
      String name = k.substring(1, k.length() - 1);
      if (name.endsWith("_") && !name.startsWith("_")) fitted = true;
      else if (!name.startsWith("_") && params.length() < 200) {
        if (!params.isEmpty()) params.append(", ");
        params.append(name).append('=').append(e.value().inline(50));
      }
    }
    if (params.length() > 200) params.setLength(200);
    obj.label = PNode.shortName(obj.cls) + "(" + params + (params.length() >= 200 ? "…" : "") + ")";
    obj.note = "scikit-learn" + (fitted ? ", fitted" : "") + ", saved with version " + state.child("'_sklearn_version'").inline(20)
        + " · " + obj.cls;
  }

  static DType dtypeOf(PNode n) {
    return n != null && n.value instanceof DType dt ? dt : null;
  }

  static long[] ints(PNode n) {
    if (n == null) return null;
    if (n.kind == Kind.INT && n.value instanceof Number num) return new long[]{num.longValue()};
    if (n.kind != Kind.TUPLE && n.kind != Kind.LIST || n.childCount() != n.size) return null; // not all items kept
    List<PNode> items = n.items();
    long[] out = new long[items.size()];
    for (int i = 0; i < out.length; i++) {
      if (!(items.get(i).value instanceof Number num) || items.get(i).kind != Kind.INT || num.longValue() < 0) return null;
      out[i] = num.longValue();
    }
    return out;
  }

  static String shapeText(long[] shape) {
    StringBuilder sb = new StringBuilder("(");
    for (int i = 0; i < shape.length; i++) sb.append(i > 0 ? ", " : "").append(shape[i]);
    return sb.append(shape.length == 1 ? ",)" : ")").toString();
  }

  /** Turns {@code obj} into an ARRAY node whose children preview the values. {@code data} holds bytes, a list, or a TEXT note. */
  static void makeArray(PNode obj, DType dt, long[] shape, boolean fortran, PNode data) {
    obj.kind = Kind.ARRAY;
    obj.label = "numpy.ndarray";
    obj.note = (dt == null ? "unrecognised dtype" : dt.name()) + (shape == null ? "" : ", shape " + shapeText(shape))
        + (fortran ? ", Fortran order" : "");
    if (data.kind == Kind.LIST) {
      obj.children = data.children(); // shared, not copied: a crafted file builds thousands of arrays from one long list
      return;
    }
    List<Entry> kids = new ArrayList<>();
    if (data.kind == Kind.TEXT) {
      kids.add(new Entry("values", data));
    } else if (data.value instanceof byte[] b && dt != null && shape != null && dt.size > 0) {
      preview(kids, dt, shape, fortran, b, data.size);
    }
    obj.children = kids;
  }

  private static String cell(DType dt, byte[] b, long index) {
    if (index >= b.length / dt.size) return "?";
    String v = dt.format(b, (int) index * dt.size);
    return dt.kind == 'U' ? PNode.repr(v, 60) : dt.kind == 'S' ? "b'" + (v.length() > 60 ? v.substring(0, 60) + "…" : v) + "'" : v;
  }

  private static void preview(List<Entry> kids, DType dt, long[] shape, boolean fortran, byte[] b, long totalBytes) {
    long count = 1;
    for (long d : shape) count = Math.multiplyExact(count, d);
    if (shape.length <= 1) {
      long n = Math.min(count, PREVIEW_VALUES);
      for (long i = 0; i < n; i++) kids.add(new Entry("[" + i + "]", PNode.text(cell(dt, b, i))));
      if (count > n) kids.add(new Entry("…", PNode.text(String.format("%,d more values", count - n))));
    } else {
      long rows = shape[0], cols = rows == 0 ? 0 : count / rows;
      long n = Math.min(rows, PREVIEW_ROWS);
      for (long r = 0; r < n; r++) {
        StringBuilder sb = new StringBuilder("[");
        for (long c = 0; c < Math.min(cols, PREVIEW_COLS); c++) {
          if (c > 0) sb.append(", ");
          sb.append(cell(dt, b, fortran ? c * rows + r : r * cols + c));
        }
        kids.add(new Entry("[" + r + "]", PNode.text(sb.append(cols > PREVIEW_COLS ? ", …]" : "]").toString())));
      }
      if (rows > n) kids.add(new Entry("…", PNode.text(String.format("%,d more rows", rows - n))));
    }
    if (b.length < totalBytes) {
      // shortcut: the preview only uses the first kept bytes of the array (64 KB), read more on demand if users want deeper previews.
      kids.add(new Entry("note", PNode.text("values marked ? are past the first " + b.length + " bytes this viewer keeps")));
    }
  }
}
