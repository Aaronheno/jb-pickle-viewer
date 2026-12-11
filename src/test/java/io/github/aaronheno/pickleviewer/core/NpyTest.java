package io.github.aaronheno.pickleviewer.core;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.github.aaronheno.pickleviewer.core.Bytes.b;
import static io.github.aaronheno.pickleviewer.core.Bytes.le;
import static io.github.aaronheno.pickleviewer.core.Bytes.npy;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class NpyTest {
  @Rule public TemporaryFolder tmp = new TemporaryFolder();

  static Npy.Data array(Path p) throws IOException {
    Formats.Content c = Formats.open(p);
    assertTrue(p + " should be an array", c instanceof Formats.ArrayContent);
    return ((Formats.ArrayContent) c).data();
  }

  static Npy.Data fixture(String name) throws IOException { return array(Bytes.fixtures().resolve(name)); }

  static List<List<String>> page(Npy.Data d) throws IOException {
    return Arrays.stream(d.page(0, 50, 100)).map(List::of).toList();
  }

  @Test public void realNumpyFiles() throws IOException {
    try (Npy.Data d = fixture("f8_2d.npy")) {
      assertEquals("float64", d.header.dtype().name());
      assertEquals("(3, 4)", d.header.shapeText());
      assertEquals(List.of("0", "1", "2", "3"), d.columns(100));
      assertEquals(List.of("2.0", "2.25", "2.5", "2.75"), page(d).get(2));
      Npy.Stats s = d.stats(1000);
      assertEquals(0.0, s.min(), 0);
      assertEquals(2.75, s.max(), 0);
      assertEquals(1.375, s.mean(), 1e-12);
    }
    try (Npy.Data d = fixture("i4_be.npy")) {
      assertEquals(">i4", d.header.dtype().descr());
      assertEquals(List.of(List.of("1"), List.of("-2"), List.of("300")), page(d));
    }
    try (Npy.Data d = fixture("fortran.npy")) {
      assertTrue(d.header.fortran());
      assertEquals(List.of(List.of("0", "1", "2"), List.of("3", "4", "5")), page(d));
    }
    try (Npy.Data d = fixture("bool.npy")) { assertEquals(List.of(List.of("True"), List.of("False"), List.of("True")), page(d)); }
    try (Npy.Data d = fixture("unicode.npy")) { assertEquals(List.of(List.of("ab"), List.of("café")), page(d)); }
    try (Npy.Data d = fixture("bytes.npy")) { assertEquals(List.of(List.of("ab"), List.of("c")), page(d)); }
    try (Npy.Data d = fixture("struct.npy")) {
      assertEquals(List.of("id", "val", "tag"), d.columns(100));
      assertEquals(List.of(List.of("1", "2.5", "x"), List.of("2", "-1.0", "yz")), page(d));
      assertNull(d.stats(1000));
    }
    try (Npy.Data d = fixture("scalar.npy")) {
      assertEquals("()", d.header.shapeText());
      assertEquals(List.of(List.of("3.5")), page(d));
    }
    try (Npy.Data d = fixture("cube.npy")) {
      assertEquals(12, d.columns(100).size());
      assertEquals("23", page(d).get(1).get(11));
    }
    try (Npy.Data d = fixture("half_complex.npy")) { assertEquals("(1.5+2.0j)", page(d).get(0).get(0)); }
    try (Npy.Data d = fixture("f2.npy")) { assertEquals(List.of(List.of("0.5"), List.of("-2.0")), page(d)); }
    try (Npy.Data d = fixture("v2.npy")) {
      assertEquals(2, d.header.major());
      assertEquals(List.of(List.of("0"), List.of("1"), List.of("2")), page(d));
    }
    try (Npy.Data d = fixture("v3.npy")) {
      assertEquals(3, d.header.major());
      assertEquals(List.of("été"), d.columns(100));
    }
  }

  @Test public void objectArraysAreReadAsPickles() throws IOException {
    Formats.Content c = Formats.open(Bytes.fixtures().resolve("objects.npy"));
    Formats.PickleContent pc = (Formats.PickleContent) c;
    assertTrue(pc.origin().contains("object array"));
    assertEquals(List.of("1", "'x'", "None"), FixtureTest.labels(pc.result().root));
  }

  @Test public void objectArrayPicklesAreReadAsNpLoadReadsThem() throws IOException {
    Path p = tmp.newFile("obj.npy").toPath();
    Files.write(p, npy("'|O'", false, "(1,)", PickleParserTest.hiddenAfterWrapper()));
    try (Formats.Content c = Formats.open(p)) {
      PickleParser.Result r = ((Formats.PickleContent) c).result();
      assertTrue(r.globals.toString(), r.globals.contains(new PNode.Global("os", "system")));
    }
  }

  @Test public void structuredArraysWithObjectFieldsAreReadAsPickles() throws IOException {
    // np.load(allow_pickle=True) unpickles any dtype that holds objects, a structured one with an object field too.
    Path p = tmp.newFile("struct_objects.npy").toPath();
    Files.write(p, npy("[('a', '|O')]", false, "(1,)", b(0x80, 2, "cos\nsystem\n(X", le(10, 4), "echo PWNEDtR.")));
    try (Formats.Content c = Formats.open(p)) {
      assertTrue(String.valueOf(c), c instanceof Formats.PickleContent pc && pc.result().globals.contains(new PNode.Global("os", "system")));
    }
  }

  @Test public void headersLongerThanTheViewerReadsAreNotCalledHarmless() {
    // np.load(allow_pickle=True) reads a header of any length, so a file this viewer refuses may still be a pickle it runs.
    assertHeaderError(b(0x93, "NUMPY", 2, 0, le(2 << 20, 4)), "Load it only if you trust its source.");
  }

  @Test public void wideStructuredArraysShowTheFirstColumns() throws IOException {
    String descr = IntStream.range(0, 150).mapToObj(i -> "('f" + i + "', '|i1')").collect(Collectors.joining(", ", "[", "]"));
    Path p = tmp.newFile("wide_struct.npy").toPath();
    Files.write(p, npy(descr, false, "(2,)", new byte[300]));
    try (Npy.Data d = array(p)) {
      assertEquals(100, d.columns(100).size());
      assertEquals(100, d.page(0, 2, 100)[1].length);
    }
  }

  @Test public void archiveHeadersHaveABudget() throws IOException {
    // Each header is a 200 KB structured dtype: compressed, a small archive would otherwise hold gigabytes of parsed fields.
    String header = IntStream.range(0, 12_000).mapToObj(i -> "('a', '|i1')")
        .collect(Collectors.joining(", ", "{'descr': [", "], 'fortran_order': False, 'shape': (0,), }\n"));
    byte[] member = b(0x93, "NUMPY", 2, 0, le(header.length(), 4), header);
    Path p = tmp.newFile("many.npz").toPath();
    try (java.util.zip.ZipOutputStream z = new java.util.zip.ZipOutputStream(Files.newOutputStream(p))) {
      for (int i = 0; i < 40; i++) {
        z.putNextEntry(new java.util.zip.ZipEntry("m" + i + ".npy"));
        z.write(member);
        z.closeEntry();
      }
    }
    try (Npz npz = new Npz(p)) {
      assertEquals(40, npz.members.size());
      assertTrue(npz.members.get(0).header() != null);
      Npz.Member last = npz.members.get(39);
      assertNull(last.header());
      assertEquals(Npz.NOT_READ, last.problem());
      assertEquals(12_000, npz.header(last).dtype().fields.size()); // still opens when selected
    }
  }

  @Test public void pagingFarIntoACompressedMemberStopsWhenInterrupted() throws IOException {
    int n = 50_000_000;
    Path p = tmp.newFile("zeros.npz").toPath();
    try (java.util.zip.ZipOutputStream z = new java.util.zip.ZipOutputStream(Files.newOutputStream(p))) {
      z.putNextEntry(new java.util.zip.ZipEntry("z.npy"));
      z.write(npy("'|u1'", false, "(" + n + ",)", new byte[0]));
      byte[] zeros = new byte[1 << 20];
      for (int w = 0; w < n; w += zeros.length) z.write(zeros, 0, Math.min(zeros.length, n - w));
      z.closeEntry();
    }
    try (Npz npz = new Npz(p)) {
      Npz.Member m = npz.members.get(0);
      try (Npy.Data d = ((Formats.ArrayContent) Formats.openArray(m.header(), npz.opener(m), m.entry().getSize())).data()) {
        Thread.currentThread().interrupt(); // what closing the editor does to the thread reading a page
        try {
          d.page(n - 1, 1, 100);
          fail("expected the read to stop");
        } catch (java.io.InterruptedIOException expected) {
        } finally {
          Thread.interrupted();
        }
        assertEquals("0", d.page(n - 1, 1, 100)[0][0]);
      }
    }
  }

  @Test public void npzArchives() throws IOException {
    for (String name : List.of("arrays.npz", "arrays_compressed.npz")) {
      try (Formats.Content c = Formats.open(Bytes.fixtures().resolve(name))) {
        Npz npz = ((Formats.ArchiveContent) c).npz();
        assertEquals(List.of("a", "b"), npz.members.stream().map(Npz.Member::name).limit(2).toList());
        Npz.Member b = npz.members.get(1);
        try (Npy.Data d = ((Formats.ArrayContent) Formats.openArray(b.header(), npz.opener(b), b.entry().getSize())).data()) {
          assertEquals(List.of(List.of("1.0", "0.0", "0.0"), List.of("0.0", "1.0", "0.0"), List.of("0.0", "0.0", "1.0")), page(d));
          // Reading backwards reopens the member.
          assertEquals("1.0", d.page(2, 1, 100)[0][2]);
          assertEquals("1.0", d.page(0, 1, 100)[0][0]);
        }
      }
    }
  }

  @Test public void largeArraysArePagedNotLoaded() throws IOException {
    int n = 2_000_000;
    ByteBuffer bb = ByteBuffer.allocate(n * 4).order(ByteOrder.LITTLE_ENDIAN);
    for (int i = 0; i < n; i++) bb.putFloat(i);
    Path p = tmp.newFile("big.npy").toPath();
    Files.write(p, npy("'<f4'", false, "(" + n + ",)", bb.array()));
    try (Npy.Data d = array(p)) {
      String[][] last = d.page(n - 500, 500, 100);
      assertEquals(500, last.length);
      assertEquals("1999999.0", last[499][0]);
      assertEquals("1000.0", d.page(1000, 1, 100)[0][0]);
      Npy.Stats s = d.stats(10_000_000);
      assertEquals(n - 1, s.max(), 0);
      assertEquals((n - 1) / 2.0, s.mean(), 1e-6);
      assertNull("statistics stop at the limit", d.stats(1000));
    }
    // A wide Fortran-order int32 array: only the first 100 columns are read.
    int rows = 1000, cols = 300;
    ByteBuffer f = ByteBuffer.allocate(rows * cols * 4).order(ByteOrder.LITTLE_ENDIAN);
    for (int c = 0; c < cols; c++) for (int r = 0; r < rows; r++) f.putInt(r * 1000 + c);
    Path q = tmp.newFile("wide.npy").toPath();
    Files.write(q, npy("'<i4'", true, "(" + rows + ", " + cols + ")", f.array()));
    try (Npy.Data d = array(q)) {
      assertEquals(100, d.columns(100).size());
      String[][] page = d.page(990, 500, 100);
      assertEquals(10, page.length);
      assertEquals(String.valueOf(999 * 1000 + 99), page[9][99]);
    }
  }

  @Test public void truncatedDataShowsEmptyCells() throws IOException {
    byte[] full = npy("'<i8'", false, "(4,)", b(le(7, 8), le(8, 8)));
    Path p = tmp.newFile("cut.npy").toPath();
    Files.write(p, full);
    try (Npy.Data d = array(p)) {
      assertTrue(d.truncated());
      assertEquals(List.of(List.of("7"), List.of("8"), List.of(""), List.of("")), page(d));
      assertEquals(2, d.stats(100).count());
    }
  }

  @Test public void hostileHeadersAreRejectedReadably() {
    assertHeaderError(b("NOTNUMPY"), "magic");
    assertHeaderError(b(0x93, "NUMPY", 9, 0, 0, 0), "version 9");
    assertHeaderError(b(0x93, "NUMPY", 2, 0, le(0xffffffffL, 4)), "more than this viewer reads");
    assertHeaderError(b(0x93, "NUMPY", 1, 0, le(100, 2), "{'descr'"), "truncated");
    assertHeaderError(npy("'<f8'", false, "(-1,)", new byte[0]), "negative");
    assertHeaderError(npy("'<q9'", false, "(1,)", new byte[0]), "unsupported dtype");
    assertHeaderError(npy("'<f8'", false, "(4294967296, 4294967296, 4294967296)", new byte[0]), "Unreadable");
    assertHeaderError(npy("'<f8'", false, "(" + "(".repeat(100) + ")", new byte[0]), "Unreadable");
    assertHeaderError(b(0x93, "NUMPY", 1, 0, le(6, 2), "[1, 2]"), "not a dict");
    assertHeaderError(npy("'<i1'", false, "(" + "1, ".repeat(65) + ")", new byte[0]), "dimensions");
    assertHeaderError(npy("[('a', '<i4', (-1,))]", false, "(2,)", new byte[0]), "negative dimension");
  }

  private static void assertHeaderError(byte[] data, String expected) {
    try {
      Npy.readHeader(new ByteArrayInputStream(data));
      fail("expected " + expected);
    } catch (IOException e) {
      assertTrue(e.getMessage(), e.getMessage().contains(expected));
    }
  }

  @Test public void headerLiteralsFromOldNumpy() throws IOException {
    Npy.Header h = Npy.readHeader(new ByteArrayInputStream(npy("[('a', '<i4'), (('title', 'b'), '>f8', (2,)), ('', '|V4')]", false, "(3L,)", new byte[0])));
    assertEquals(3, h.shape()[0]);
    assertEquals(4 + 16 + 4, h.dtype().size);
    assertEquals(List.of("a", "b", ""), h.dtype().fields.stream().map(DType.Field::name).toList());
    byte[] el = b(le(5, 4), new byte[]{0x3f, (byte) 0xf0, 0, 0, 0, 0, 0, 0, 0x40, 0, 0, 0, 0, 0, 0, 0}, new byte[4]);
    assertEquals("(5, [1.0, 2.0])", h.dtype().format(el, 0));
    assertArrayEquals(new long[]{3}, h.shape());
  }
}
