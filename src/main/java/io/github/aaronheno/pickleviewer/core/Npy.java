package io.github.aaronheno.pickleviewer.core;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** The .npy format: header parsing and paged, random access to the data without loading it all. */
public final class Npy {
  private Npy() {}

  // NumPy's own np.load refuses headers over 10,000 bytes unless told to trust the file; a parsed header takes ~14x its size.
  private static final int MAX_HEADER = 1 << 20;
  /** NumPy's NPY_MAXDIMS. */
  private static final int MAX_DIMS = 64;
  /** A page never reads more than this many bytes at once. */
  public static final int MAX_PAGE_BYTES = 16 << 20;

  /** Opens a fresh stream at the start of the .npy data (a file or an .npz member). */
  public interface Opener {
    InputStream open() throws IOException;
  }

  public record Header(int major, int minor, DType dtype, boolean fortran, long[] shape, long dataOffset) {
    public long count() {
      long n = 1;
      for (long d : shape) n = Math.multiplyExact(n, d);
      return n;
    }

    public long dataBytes() { return Math.multiplyExact(count(), (long) dtype.size); }

    /** The table view: the first axis is rows, the remaining axes are flattened into columns. */
    public long rows() { return shape.length == 0 ? 1 : shape[0]; }

    public long cols() { return rows() == 0 ? 0 : count() / rows(); }

    public String shapeText() { return Known.shapeText(shape); }
  }

  public record Stats(long count, long nan, double min, double max, double mean) {}

  public static Header readHeader(InputStream in) throws IOException {
    byte[] pre = in.readNBytes(8);
    if (pre.length < 8 || (pre[0] & 0xff) != 0x93 || !new String(pre, 1, 5, StandardCharsets.ISO_8859_1).equals("NUMPY")) {
      throw new IOException("Not an .npy file: the NumPy magic bytes are missing.");
    }
    int major = pre[6], minor = pre[7];
    int lenBytes = switch (major) {
      case 1 -> 2;
      case 2, 3 -> 4;
      default -> throw new IOException("Unsupported .npy format version " + major + "." + minor + ".");
    };
    byte[] lb = in.readNBytes(lenBytes);
    if (lb.length < lenBytes) throw new EOFException("The .npy header is truncated.");
    long len = 0;
    for (int i = 0; i < lenBytes; i++) len |= (long) (lb[i] & 0xff) << (8 * i);
    if (len > MAX_HEADER) {
      // np.load(allow_pickle=True) reads a header of any length, and the data after it may be a pickle.
      throw new IOException(String.format("The .npy header is %,d bytes long, more than this viewer reads, so the file was not checked. "
          + "Load it only if you trust its source.", len));
    }
    byte[] hb = in.readNBytes((int) len);
    if (hb.length < len) throw new EOFException("The .npy header is truncated.");
    String text = new String(hb, major == 3 ? StandardCharsets.UTF_8 : StandardCharsets.ISO_8859_1).trim();
    try {
      if (!(PyLiteral.parse(text) instanceof Map<?, ?> map)) throw new IllegalArgumentException("the header is not a dict");
      if (!map.containsKey("descr") || !map.containsKey("shape")) throw new IllegalArgumentException("descr or shape missing");
      DType dt = DType.fromDescr(map.get("descr"));
      if (!(map.get("shape") instanceof List<?> dims)) throw new IllegalArgumentException("shape is not a tuple");
      if (dims.size() > MAX_DIMS) throw new IllegalArgumentException("more than " + MAX_DIMS + " dimensions");
      long[] shape = new long[dims.size()];
      for (int i = 0; i < shape.length; i++) {
        shape[i] = DType.toLong(dims.get(i));
        if (shape[i] < 0) throw new IllegalArgumentException("negative dimension");
      }
      Header h = new Header(major, minor, dt, Boolean.TRUE.equals(map.get("fortran_order")), shape, 8 + lenBytes + len);
      h.dataBytes(); // throws when the shape overflows
      return h;
    } catch (IllegalArgumentException | ArithmeticException e) {
      throw new IOException("Unreadable .npy header: " + e.getMessage() + ".");
    }
  }

  /** The data of one array, read on demand. Reading forward reuses one stream; reading backwards reopens it. */
  public static final class Data implements Closeable {
    public final Header header;
    /** Bytes of data actually present, or -1 when unknown. */
    public final long available;
    private final Opener opener;
    private InputStream cur;
    private long pos;

    public Data(Header header, Opener opener, long totalSize) {
      this.header = header;
      this.opener = opener;
      this.available = totalSize < 0 ? -1 : Math.max(0, totalSize - header.dataOffset());
    }

    public boolean truncated() { return available >= 0 && available < header.dataBytes(); }

    // shortcut: compressed .npz members are re-inflated from the start when paging backwards, cache inflate checkpoints if that gets slow.
    synchronized byte[] read(long at, int len) throws IOException {
      if (cur == null || at < pos) {
        close();
        cur = opener.open();
        pos = 0;
      }
      try {
        // In 1 MB steps: closing the editor interrupts this thread, and close() waits for it on the UI thread.
        while (pos < at) {
          if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("cancelled");
          long step = Math.min(at - pos, 1 << 20);
          cur.skipNBytes(step);
          pos += step;
        }
      } catch (EOFException e) {
        close();
        return new byte[0];
      }
      byte[] b = cur.readNBytes(len);
      pos = at + b.length;
      return b;
    }

    private boolean fieldColumns() { return header.dtype.fields != null && header.shape.length <= 1; }

    /** The named fields, at most {@code maxCols} of them. */
    private List<DType.Field> fields(int maxCols) {
      List<DType.Field> out = new ArrayList<>();
      for (DType.Field f : header.dtype.fields) if (!f.name().isEmpty() && out.size() < maxCols) out.add(f);
      return out;
    }

    /** Column headers of the table view, at most {@code maxCols}. */
    public List<String> columns(int maxCols) {
      List<String> out = new ArrayList<>();
      if (fieldColumns()) for (DType.Field f : fields(maxCols)) out.add(f.name());
      else if (header.shape.length <= 1) out.add("value");
      else for (long c = 0; c < Math.min(header.cols(), maxCols); c++) out.add(String.valueOf(c));
      return out;
    }

    /** How many rows a page may hold without reading more than {@link #MAX_PAGE_BYTES}. */
    public int rowsPerPage(int wanted, int maxCols) {
      long rowBytes = (long) header.dtype.size * (header.shape.length <= 1 ? 1 : Math.min(header.cols(), maxCols));
      return (int) Math.max(1, Math.min(wanted, MAX_PAGE_BYTES / Math.max(1, rowBytes)));
    }

    /** Cells for rows [first, first + n), formatted. Cells past the end of a truncated file are empty. */
    public String[][] page(long first, int n, int maxCols) throws IOException {
      Header h = header;
      DType dt = h.dtype;
      long rows = h.rows();
      n = (int) Math.max(0, Math.min(n, rows - first));
      n = Math.min(n, rowsPerPage(n, maxCols));
      int isz = dt.size;
      if (isz > MAX_PAGE_BYTES / Math.max(1, Math.min(h.cols(), maxCols))) {
        throw new IOException(String.format("Each row is too large to show (%,d bytes per element).", isz));
      }
      String[][] out = new String[n][];
      if (h.shape.length <= 1) {
        byte[] b = read(h.dataOffset() + first * isz, n * isz);
        List<DType.Field> fields = fieldColumns() ? fields(maxCols) : null;
        for (int r = 0; r < n; r++) {
          boolean have = (r + 1) * isz <= b.length;
          if (fields == null) out[r] = new String[]{have ? dt.format(b, r * isz) : ""};
          else {
            out[r] = new String[fields.size()];
            for (int f = 0; f < fields.size(); f++) out[r][f] = have ? dt.formatField(fields.get(f), b, r * isz) : "";
          }
        }
        return out;
      }
      long cols = h.cols();
      int shown = (int) Math.min(cols, maxCols);
      for (int r = 0; r < n; r++) out[r] = new String[shown];
      if (!h.fortran()) {
        for (int r = 0; r < n; r++) {
          byte[] b = read(h.dataOffset() + (first + r) * cols * isz, shown * isz);
          for (int c = 0; c < shown; c++) out[r][c] = (c + 1) * isz <= b.length ? dt.format(b, c * isz) : "";
        }
      } else {
        for (int c = 0; c < shown; c++) {
          byte[] b = read(h.dataOffset() + ((long) c * rows + first) * isz, n * isz);
          for (int r = 0; r < n; r++) out[r][c] = (r + 1) * isz <= b.length ? dt.format(b, r * isz) : "";
        }
      }
      return out;
    }

    /** Minimum, maximum and mean over all values, ignoring NaN; null when the dtype is not numeric or the array is larger than {@code maxValues}. */
    public Stats stats(long maxValues) throws IOException {
      DType dt = header.dtype;
      long count = header.count();
      if (!dt.isNumeric() || count == 0 || count > maxValues) return null;
      int isz = dt.size;
      int chunk = Math.max(1, (1 << 20) / isz);
      double min = Double.POSITIVE_INFINITY, max = Double.NEGATIVE_INFINITY, sum = 0;
      long nan = 0, seen = 0;
      for (long i = 0; i < count; i += chunk) {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("cancelled");
        int k = (int) Math.min(chunk, count - i);
        byte[] b = read(header.dataOffset() + i * isz, k * isz);
        for (int j = 0; j + isz <= b.length; j += isz) {
          double v = dt.number(b, j);
          seen++;
          if (Double.isNaN(v)) { nan++; continue; }
          if (v < min) min = v;
          if (v > max) max = v;
          sum += v;
        }
        if (b.length < k * isz) break;
      }
      return new Stats(seen, nan, min, max, seen > nan ? sum / (seen - nan) : Double.NaN);
    }

    @Override public synchronized void close() throws IOException {
      if (cur != null) {
        InputStream c = cur;
        cur = null;
        c.close();
      }
    }
  }
}
