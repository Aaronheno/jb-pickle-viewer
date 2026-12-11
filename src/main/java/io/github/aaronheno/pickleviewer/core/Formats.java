package io.github.aaronheno.pickleviewer.core;

import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.SeekableByteChannel;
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

  /** What the file is, from its first bytes ({@link #HEAD} or fewer), its length and its last byte. */
  public static Kind sniff(byte[] h, long length, int lastByte) {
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
    return textPickle(h, length, lastByte) ? Kind.PICKLE : Kind.UNKNOWN;
  }

  /** Protocol 0 and 1 pickles have no header: they end with STOP and their start must read as valid opcodes. */
  private static boolean textPickle(byte[] head, long length, int lastByte) {
    if (lastByte != '.' || head.length == 0) return false;
    PickleParser.Limits lim = new PickleParser.Limits();
    lim.maxNodes = 50_000;
    PickleParser.Result r = PickleParser.parse(new ByteArrayInputStream(head), length, lim);
    boolean partial = head.length < length;
    if (r.error == null) return r.trailing == null || partial;
    return r.truncated && partial && r.bytesRead == head.length;
  }

  /** True when the file is a pickle or a compressed pickle (joblib), as opposed to, say, a text .pkl file. */
  public static boolean isPickle(Kind k) {
    return k == Kind.PICKLE || k.compression != null;
  }

  public static Kind sniff(Path p) throws IOException {
    long size = Files.size(p);
    byte[] head;
    try (InputStream in = Files.newInputStream(p)) {
      head = in.readNBytes(HEAD);
    }
    return sniff(head, size, lastByte(p, size));
  }

  private static int lastByte(Path p, long size) throws IOException {
    if (size == 0) return -1;
    try (SeekableByteChannel ch = Files.newByteChannel(p)) {
      java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(1);
      ch.position(size - 1).read(b);
      return b.get(0) & 0xff;
    }
  }

  // ----- opening

  /** What {@link #open} found. Close it to release the file. */
  public sealed interface Content extends Closeable {
    @Override default void close() throws IOException {}
  }

  /** @param compression "zlib", "gzip" or null; @param origin a note such as "object array stored as a pickle", or null */
  public record PickleContent(PickleParser.Result result, long fileSize, String compression, String origin) implements Content {}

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
      case PICKLE -> {
        try (InputStream in = Files.newInputStream(p)) {
          return new PickleContent(PickleParser.parse(in, size), size, null, null);
        }
      }
      case ZLIB, GZIP -> {
        try (InputStream raw = Files.newInputStream(p);
             InputStream in = k == Kind.ZLIB ? new InflaterInputStream(raw, new java.util.zip.Inflater(), 1 << 16) : new GZIPInputStream(raw, 1 << 16)) {
          return new PickleContent(PickleParser.parse(in, -1), size, k.compression, null);
        }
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

  /** Opens .npy data; object arrays hold a pickle instead of raw values, so they are read as one. */
  public static Content openArray(Npy.Header h, Npy.Opener opener, long size) throws IOException {
    if (h.dtype().kind != 'O') return new ArrayContent(new Npy.Data(h, opener, size));
    try (InputStream in = opener.open()) {
      in.skipNBytes(h.dataOffset());
      PickleParser.Result r = PickleParser.parse(in, size < 0 ? -1 : size - h.dataOffset());
      return new PickleContent(r, size, null, "NumPy object array, shape " + h.shapeText() + ": NumPy stores it as a pickle");
    }
  }
}
