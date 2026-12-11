package io.github.aaronheno.pickleviewer.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/** Test helpers: build byte strings from the format specifications, and find the fixtures. */
public final class Bytes {
  private Bytes() {}

  /** Integers become single bytes, strings their Latin-1 bytes, byte arrays are copied. */
  public static byte[] b(Object... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (Object p : parts) {
      if (p instanceof Integer i) out.write(i);
      else if (p instanceof Character c) out.write(c);
      else if (p instanceof String s) out.writeBytes(s.getBytes(StandardCharsets.ISO_8859_1));
      else if (p instanceof byte[] a) out.writeBytes(a);
      else throw new IllegalArgumentException(String.valueOf(p));
    }
    return out.toByteArray();
  }

  /** Little-endian bytes of {@code v}, {@code n} wide. */
  public static byte[] le(long v, int n) {
    byte[] out = new byte[n];
    for (int i = 0; i < n; i++) out[i] = (byte) (v >>> (8 * i));
    return out;
  }

  public static PickleParser.Result parse(byte[] data) {
    return PickleParser.parse(new ByteArrayInputStream(data), data.length);
  }

  /** A version 1.0 .npy file with the given header fields, padded like NumPy pads it. */
  public static byte[] npy(String descr, boolean fortran, String shape, byte[] data) {
    String dict = "{'descr': " + descr + ", 'fortran_order': " + (fortran ? "True" : "False") + ", 'shape': " + shape + ", }";
    int total = 10 + dict.length() + 1;
    String header = dict + " ".repeat((64 - total % 64) % 64) + "\n";
    return b(0x93, "NUMPY", 1, 0, le(header.length(), 2), header, data);
  }

  public static Path fixtures() {
    try {
      return Path.of(Bytes.class.getResource("/fixtures/data_p0.pkl").toURI()).getParent();
    } catch (URISyntaxException e) {
      throw new IllegalStateException(e);
    }
  }
}
