package io.github.aaronheno.pickleviewer.core;

import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/** Decides what a file is from its first bytes and opens it. */
public final class Formats {
  private Formats() {}

  public static final int HEAD = 4096;

  public enum Kind {
    PICKLE(null), NPY(null), ZIP(null), ZLIB("zlib"), GZIP("gzip"), BZ2("bz2"), XZ("xz"), LZMA("lzma"), LZ4("lz4"), UNKNOWN(null);

    public final String compression;

    Kind(String compression) { this.compression = compression; }
  }

  /** What the file is, from its first bytes ({@link #HEAD} or fewer) and its length. */
  public static Kind sniff(byte[] h, long length) {
    if (h.length >= 6 && (h[0] & 0xff) == 0x93 && new String(h, 1, 5, java.nio.charset.StandardCharsets.ISO_8859_1).equals("NUMPY")) return Kind.NPY;
    if (h.length >= 4 && h[0] == 'P' && h[1] == 'K' && ((h[2] == 3 && h[3] == 4) || (h[2] == 5 && h[3] == 6))) return Kind.ZIP;
    if (h.length >= 2 && (h[0] & 0xff) == 0x80 && h[1] >= 0 && h[1] <= 5) return Kind.PICKLE;
    // zlib headers without a preset dictionary: the four compression levels zlib writes. Text such as "x = 1" also passes the checksum alone.
    if (h.length >= 2 && (h[0] & 0xff) == 0x78 && (h[1] == 0x01 || h[1] == 0x5e || (h[1] & 0xff) == 0x9c || (h[1] & 0xff) == 0xda)) return Kind.ZLIB;
    if (h.length >= 3 && (h[0] & 0xff) == 0x1f && (h[1] & 0xff) == 0x8b && h[2] == 8) return Kind.GZIP;
    if (h.length >= 4 && h[0] == 'B' && h[1] == 'Z' && h[2] == 'h' && h[3] >= '1' && h[3] <= '9') return Kind.BZ2;
    if (h.length >= 6 && Arrays.equals(Arrays.copyOf(h, 6), new byte[]{(byte) 0xfd, '7', 'z', 'X', 'Z', 0})) return Kind.XZ;
    if (h.length >= 3 && h[0] == 0x5d && h[1] == 0 && h[2] == 0) return Kind.LZMA;
    if (h.length >= 4 && h[0] == 0x04 && h[1] == 0x22 && h[2] == 0x4d && h[3] == 0x18) return Kind.LZ4;
    // shortcut: joblib 0.9's own "ZF" zlib container and its arrays kept in side files are not recognised, add them if old dumps turn up.
    return textPickle(h, length) ? Kind.PICKLE : Kind.UNKNOWN;
  }

  /**
   * Protocol 0 and 1 pickles have no header: their start must read as valid opcodes, up to STOP or to the end of the head.
   * Whatever follows STOP does not matter, as pickle.load never reads it, except that text such as "N.B." starts with a
   * pickle of None: plain data followed by what is no pickle is text, unless only line breaks follow, or a pickle the head cuts.
   */
  private static boolean textPickle(byte[] head, long length) {
    if (head.length == 0) return false;
    PickleParser.Limits lim = new PickleParser.Limits();
    lim.maxNodes = 50_000;
    PickleParser.Result r = PickleParser.parse(new ByteArrayInputStream(head), length, lim);
    if (r.error != null) return r.truncated && head.length < length && r.bytesRead == head.length;
    if (r.trailing == null || !r.globals.isEmpty() || r.extensionCodes > 0) return true;
    lim.maxPickles = r.pickles;
    int end = (int) PickleParser.parse(new ByteArrayInputStream(head), length, lim).bytesRead, i = end;
    while (i < head.length && (head[i] == '\n' || head[i] == '\r')) i++;
    if (i == length) return true;
    PickleParser.Result rest = PickleParser.parse(new ByteArrayInputStream(head, end, head.length - end), length - end, new PickleParser.Limits());
    return rest.error == null || rest.truncated && head.length < length && rest.bytesRead == head.length - end;
  }

  /** True when the file is a pickle or a compressed pickle (joblib), as opposed to, say, a text .pkl file. */
  public static boolean isPickle(Kind k) {
    return k == Kind.PICKLE || k.compression != null;
  }

  public static Kind sniff(Path p) throws IOException {
    try (InputStream in = Files.newInputStream(p)) {
      return sniff(in.readNBytes(HEAD), Files.size(p));
    }
  }

  // ----- opening

  /** What {@link #open} found. Close it to release the file. */
  public sealed interface Content extends Closeable {
    @Override default void close() throws IOException {}
  }

  /**
   * @param compression "zlib", "gzip" or null; @param origin a note such as "object array stored as a pickle", or null;
   * @param plain when the file holds joblib arrays, the same file read the way pickle.load reads it (only its globals are used), or null
   */
  public record PickleContent(PickleParser.Result result, long fileSize, String compression, String origin, PickleParser.Result plain)
      implements Content {}

  public record ArrayContent(Npy.Data data) implements Content {
    @Override public void close() throws IOException { data.close(); }
  }

  public record ArchiveContent(Npz npz) implements Content {
    @Override public void close() throws IOException { npz.close(); }
  }

  public static Content open(Path p) throws IOException {
    long size = Files.size(p);
    Kind k = sniff(p);
    switch (k) {
      case NPY -> {
        Npy.Header h;
        try (InputStream in = Files.newInputStream(p)) {
          h = Npy.readHeader(in);
        }
        return openArray(h, () -> Files.newInputStream(p), size);
      }
      case ZIP -> {
        return new ArchiveContent(new Npz(p));
      }
      case PICKLE, ZLIB, GZIP -> {
        PickleParser.Result r = readPickle(p, k, size, new PickleParser.Limits()), plain = null;
        if (r.joblibArrays > 0) {
          // joblib.load reads the bytes after each array as data, pickle.load as opcodes, and nothing in the file says which
          // will open it. Compressed files too: pickle.load(gzip.open(path)) reads the same stream.
          PickleParser.Limits lim = new PickleParser.Limits();
          lim.joblibArrays = false;
          lim.maxNodes = 0; // only its globals are used, so it builds no tree
          plain = readPickle(p, k, size, lim);
        }
        return new PickleContent(r, size, k.compression, null, plain);
      }
      case BZ2, XZ, LZMA, LZ4 -> throw new IOException("This file is " + k.compression + "-compressed (joblib can write it that way). "
          + "This viewer only decompresses zlib and gzip, the formats Java supports; bz2, xz, lzma and lz4 are not supported. "
          + "Re-save it with joblib.dump(obj, path, compress=('zlib', 3)) or without compression to view it here.");
      default -> {
        byte[] head;
        try (InputStream in = Files.newInputStream(p)) {
          head = in.readNBytes(8);
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : head) hex.append(String.format("%02x ", b & 0xff));
        throw new IOException("This is not a pickle, joblib or NumPy file. It starts with the bytes " + hex.toString().trim() + ".");
      }
    }
  }

  private static PickleParser.Result readPickle(Path p, Kind k, long size, PickleParser.Limits lim) throws IOException {
    try (InputStream raw = Files.newInputStream(p);
         InputStream in = switch (k) {
           case ZLIB -> new InflaterInputStream(raw, new java.util.zip.Inflater(), 1 << 16);
           case GZIP -> new GZIPInputStream(raw, 1 << 16);
           default -> raw;
         }) {
      return PickleParser.parse(in, k == Kind.PICKLE ? size : -1, lim);
    }
  }

  /** Opens .npy data; arrays that hold objects (a structured field of objects too) are a pickle, so they are read as one. */
  public static Content openArray(Npy.Header h, Npy.Opener opener, long size) throws IOException {
    if (!h.dtype().hasObject()) return new ArrayContent(new Npy.Data(h, opener, size));
    try (InputStream in = opener.open()) {
      in.skipNBytes(h.dataOffset());
      PickleParser.Limits lim = new PickleParser.Limits();
      lim.joblibArrays = false; // np.load reads this with plain pickle.load
      PickleParser.Result r = PickleParser.parse(in, size < 0 ? -1 : size - h.dataOffset(), lim);
      return new PickleContent(r, size, null, "NumPy object array, shape " + h.shapeText() + ": NumPy stores it as a pickle", null);
    }
  }
}
