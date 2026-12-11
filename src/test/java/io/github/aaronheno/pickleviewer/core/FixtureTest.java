package io.github.aaronheno.pickleviewer.core;

import io.github.aaronheno.pickleviewer.core.PNode.Global;
import io.github.aaronheno.pickleviewer.core.PNode.Kind;
import org.junit.Test;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.function.Predicate;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** Files written by the real libraries (tools/make_fixtures.py: numpy 2.5, pandas 3.1, scikit-learn 1.10, joblib 1.6). */
public class FixtureTest {
  static Formats.PickleContent pickle(String name) throws IOException {
    Formats.Content c = Formats.open(Bytes.fixtures().resolve(name));
    assertTrue(name + " should read as a pickle", c instanceof Formats.PickleContent);
    Formats.PickleContent pc = (Formats.PickleContent) c;
    assertNull(name + ": " + pc.result().error, pc.result().error);
    return pc;
  }

  /** The first node, breadth first, that matches. */
  static PNode find(PNode root, Predicate<PNode> test) {
    Deque<PNode> todo = new ArrayDeque<>(List.of(root));
    java.util.Set<PNode> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    while (!todo.isEmpty()) {
      PNode n = todo.poll();
      if (!seen.add(n)) continue;
      if (test.test(n)) return n;
      if (n.children != null) for (PNode.Entry e : n.children) todo.add(e.value());
    }
    fail("no matching node");
    return null;
  }

  static List<String> labels(PNode n) {
    return n.children.stream().map(e -> e.value().label()).toList();
  }

  @Test public void plainDataInEveryProtocol() throws IOException {
    for (int p = 0; p <= 5; p++) {
      PickleParser.Result r = pickle("data_p" + p + ".pkl").result();
      assertEquals(p, r.protocol);
      PNode root = r.root;
      assertEquals("example", root.child("'name'").value);
      assertEquals(3L, root.child("'count'").value);
      assertEquals(0.5, root.child("'ratio'").value);
      assertSame("memo keeps shared lists shared", root.child("'flags'"), root.child("'again'"));
      PNode nested = root.child("'nested'");
      assertEquals("café ☃", nested.child("'u'").value);
      assertEquals(BigInteger.TWO.pow(80), nested.child("'big'").value);
      assertEquals(-5L, nested.child("'neg'").value);
      assertEquals("(1, 2, 3)", nested.child("'t'").label());
      PNode b = nested.child("'b'");
      assertEquals("protocol " + p, Kind.BYTES, b.kind);
      assertArrayEquals(new byte[]{0, 1}, (byte[]) b.value);
      if (p >= 4) {
        assertEquals("{7}", nested.child("'s'").label());
        assertTrue(r.globals.isEmpty());
      }
    }
  }

  @Test public void numpyArraysInPickles() throws IOException {
    for (String name : List.of("numpy_p4.pkl", "numpy_p2.pkl")) {
      PNode root = pickle(name).result().root;
      PNode f8 = root.child("'f8_2d'");
      assertEquals(Kind.ARRAY, f8.kind);
      assertEquals("float64, shape (3, 4)", f8.note);
      assertEquals(List.of("[0.0, 0.25, 0.5, 0.75]", "[1.0, 1.25, 1.5, 1.75]", "[2.0, 2.25, 2.5, 2.75]"), labels(f8));
      assertEquals(List.of("1", "-2", "3"), labels(root.child("'i4_be'")));
      assertEquals(List.of("True", "False"), labels(root.child("'flags'")));
      assertEquals(List.of("'ab'", "'cde'"), labels(root.child("'words'")));
      assertEquals("<U3, shape (2,)", root.child("'words'").note);
      assertEquals(List.of("1", "'x'", "None"), labels(root.child("'objects'")));
      assertEquals("numpy.float32(3.5)", root.child("'scalar'").label());
    }
  }

  @Test public void numpy1ModuleNamesToo() throws IOException {
    // NumPy 1.x pickles name numpy.core.multiarray; protocol 2 writes GLOBAL names as text lines, so swapping them is exact.
    String text = new String(Files.readAllBytes(Bytes.fixtures().resolve("numpy_p2.pkl")), java.nio.charset.StandardCharsets.ISO_8859_1);
    assertTrue(text.contains("numpy._core.multiarray\n"));
    byte[] old = text.replace("numpy._core.multiarray\n", "numpy.core.multiarray\n").getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
    PickleParser.Result r = Bytes.parse(old);
    assertNull(r.error);
    assertTrue(r.globals.contains(new Global("numpy.core.multiarray", "_reconstruct")));
    assertEquals("[2.0, 2.25, 2.5, 2.75]", r.root.child("'f8_2d'").children.get(2).value().label());
    assertEquals("numpy.float32(3.5)", r.root.child("'scalar'").label());
  }

  @Test public void protocol5ArraysInBandAndOutOfBand() throws IOException {
    PNode inBand = pickle("numpy_p5.pkl").result().root;
    assertEquals(Kind.ARRAY, inBand.kind);
    assertEquals("[2.0, 2.25, 2.5, 2.75]", inBand.children.get(2).value().label());
    PickleParser.Result oob = pickle("numpy_oob.pkl").result();
    assertEquals(1, oob.outOfBandBuffers);
    assertTrue(oob.root.child("values").label().contains("not available"));
  }

  @Test public void pandasDataFrameIsNamedNotRebuilt() throws IOException {
    PNode df = pickle("dataframe.pkl").result().root;
    assertEquals("pandas.DataFrame", df.cls);
    assertTrue(df.note, df.note.startsWith("3 columns: 'a', 'b', 'c'"));
    assertTrue(df.note.contains("does not rebuild the table"));
  }

  @Test public void joblibModelsPlainAndCompressed() throws IOException {
    for (String name : List.of("model.joblib", "model_zlib.joblib", "model_gzip.joblib", "model.pkl")) {
      Formats.PickleContent pc = pickle(name);
      PickleParser.Result r = pc.result();
      if (name.equals("model.joblib")) assertEquals(Files.size(Bytes.fixtures().resolve(name)), r.bytesRead);
      if (name.contains("_")) assertEquals(name.substring(6, name.indexOf('.')), pc.compression());
      assertTrue(r.root.label(), r.root.label().startsWith("Pipeline(steps=[('scale', StandardScaler("));
      PNode clf = find(r.root, n -> "sklearn.linear_model._logistic.LogisticRegression".equals(n.cls));
      assertTrue(clf.label(), clf.label().startsWith("LogisticRegression(") && clf.label().contains("C=0.5") && clf.label().contains("max_iter=200"));
      assertTrue(clf.note, clf.note.startsWith("scikit-learn, fitted, saved with version '1.10.0'"));
      PNode state = clf.child("state");
      assertEquals(List.of("0", "1"), labels(state.child("'classes_'")));
      PNode coef = state.child("'coef_'");
      assertEquals("float64, shape (1, 2)", coef.note);
      assertTrue(coef.children.get(0).value().label().matches("\\[-?\\d.*, -?\\d.*]"));
      assertTrue(r.globals.contains(new Global("sklearn.pipeline", "Pipeline")));
      assertTrue(r.globals.stream().allMatch(g -> Safety.reason(g) == null));
    }
  }

  @Test public void realJoblibFilesReadAsPickleLoadReadsThemReachNothingNew() throws IOException {
    // pickle.load stops at the byte after the first array's wrapper: joblib's padding length, which is no opcode.
    for (String name : List.of("model.joblib", "model_zlib.joblib", "model_gzip.joblib", "bundle.joblib")) {
      Formats.PickleContent pc = pickle(name);
      assertNotNull(name, pc.plain());
      assertTrue(name, pc.result().globals.containsAll(pc.plain().globals));
      assertTrue(name + ": " + pc.plain().error, pc.plain().error.contains("unknown opcode"));
      assertFalse(name, pc.plain().viewerLimit);
    }
    for (String name : List.of("model.pkl", "numpy_p4.pkl", "data_p2.pkl")) assertNull(name, pickle(name).plain());
  }

  @Test public void joblibFortranAndObjectArrays() throws IOException {
    PNode root = pickle("bundle.joblib").result().root;
    PNode fortran = root.child("'fortran'");
    assertEquals("int16, shape (2, 3), Fortran order", fortran.note);
    assertEquals(List.of("[0, 1, 2]", "[3, 4, 5]"), labels(fortran));
    assertEquals(List.of("1", "'x'"), labels(root.child("'objects'")));
  }

  @Test public void unsupportedCompressionSaysSo() {
    for (String name : List.of("model_bz2.joblib", "model_xz.joblib", "model_lzma.joblib")) {
      try {
        Formats.open(Bytes.fixtures().resolve(name));
        fail(name);
      } catch (IOException e) {
        assertTrue(e.getMessage(), e.getMessage().contains("not supported") && e.getMessage().contains("zlib and gzip"));
      }
    }
  }

  @Test public void systemCallIsFlagged() throws IOException {
    PickleParser.Result r = pickle("references_system.pkl").result();
    // Written on Windows, where os.system pickles as nt.system.
    Global g = r.globals.iterator().next();
    assertTrue(g.toString(), g.module().equals("nt") || g.module().equals("posix"));
    assertEquals("can run system commands", Safety.reason(g));
    assertSame(Kind.OBJECT, r.root.child("'payload'").kind);
  }

  @Test public void textPklIsNotAPickle() throws IOException {
    assertEquals(Formats.Kind.UNKNOWN, Formats.sniff(Bytes.fixtures().resolve("config.pkl")));
    for (String name : List.of("data_p0.pkl", "data_p1.pkl", "model.joblib", "model_zlib.joblib")) {
      assertTrue(name, Formats.isPickle(Formats.sniff(Bytes.fixtures().resolve(name))));
    }
    assertNotNull(Formats.sniff(Bytes.fixtures().resolve("f8_2d.npy")));
  }
}
