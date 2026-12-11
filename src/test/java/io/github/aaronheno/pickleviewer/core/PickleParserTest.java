package io.github.aaronheno.pickleviewer.core;

import io.github.aaronheno.pickleviewer.core.PNode.Global;
import io.github.aaronheno.pickleviewer.core.PNode.Kind;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.nio.file.Files;
import java.util.List;
import java.util.Random;

import static io.github.aaronheno.pickleviewer.core.Bytes.b;
import static io.github.aaronheno.pickleviewer.core.Bytes.le;
import static io.github.aaronheno.pickleviewer.core.Bytes.parse;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/** Hand-crafted opcode streams, following the pickle protocol (pickletools documents every opcode). */
public class PickleParserTest {
  private static PNode ok(byte[] data) {
    PickleParser.Result r = parse(data);
    assertNull(r.error, r.error);
    return r.root;
  }

  private static String error(byte[] data) {
    PickleParser.Result r = parse(data);
    assertNotNull("expected an error", r.error);
    return r.error;
  }

  private static List<String> labels(PNode n) {
    return n.items().stream().map(PNode::label).toList();
  }

  @Test public void protocol0DictListAndScalars() {
    PickleParser.Result r = parse(b("(dp0\nS'a'\np1\nI1\nsS'b'\np2\n(lp3\nF1.5\naI01\naNasV\\u00e9t\\u00e9\np4\nL12345678901234567890L\ns."));
    assertNull(r.error);
    assertEquals(0, r.protocol);
    PNode root = r.root;
    assertEquals(Kind.DICT, root.kind);
    assertEquals(3, root.size);
    assertEquals(1L, root.child("'a'").value);
    assertEquals(List.of("1.5", "True", "None"), labels(root.child("'b'")));
    assertEquals(new BigInteger("12345678901234567890"), root.child("'été'").value);
    assertEquals("{'a': 1, 'b': [1.5, True, None], 'été': 12345678901234567890}", root.inline(200));
  }

  @Test public void protocol0StringEscapesAndNumbers() {
    assertEquals("a\nbA'cé", ok(b("S'a\\nb\\x41\\'c\\351'\n.")).value);
    assertEquals("x\\y", ok(b("V\\u005cx\\u005cy\n.")).value.toString().substring(1));
    assertEquals(Double.POSITIVE_INFINITY, ok(b("Finf\n.")).value);
    assertTrue(Double.isNaN((Double) ok(b("Fnan\n.")).value));
    assertEquals(16L, ok(b("I0x10\n.")).value);
    assertEquals(-7L, ok(b("L-7L\n.")).value);
    assertEquals(Boolean.FALSE, ok(b("I00\n.")).value);
    assertTrue(error(b("S'unterminated\n.")).contains("quoted"));
    assertTrue(error(b("Iabc\n.")).contains("bad integer"));
    assertTrue(error(b("Fnope\n.")).contains("bad float"));
  }

  @Test public void protocol2MemoSharesNodesAndDecodesLongs() {
    // [{}, <same dict>, 32767, -1, 2**64]
    PNode list = ok(b(0x80, 2, ']', 'q', 0, '(', '}', 'q', 1, 'h', 1, 0x8a, 2, 0xff, 0x7f, 0x8a, 1, 0xff,
        0x8a, 9, le(0, 8), 1, 'e', '.'));
    List<PNode> items = list.items();
    assertSame(items.get(0), items.get(1));
    assertEquals(32767L, items.get(2).value);
    assertEquals(-1L, items.get(3).value);
    assertEquals(BigInteger.TWO.pow(64), items.get(4).value);
  }

  @Test public void protocol4FramesStackGlobalNewobjAndBuild() {
    byte[] body = b(0x8c, 11, "collections", 0x94, 0x8c, 11, "OrderedDict", 0x94, 0x93, 0x94, ')', 0x81, 0x94,
        '(', 0x8c, 1, "k", 'K', 5, 'u', '}', '(', 0x8c, 1, "x", 'N', 'u', 'b', '.');
    PickleParser.Result r = parse(b(0x80, 4, 0x95, le(body.length, 8), body));
    assertNull(r.error);
    assertEquals(4, r.protocol);
    assertEquals(List.of(new Global("collections", "OrderedDict")), List.copyOf(r.globals));
    PNode obj = r.root;
    assertEquals(Kind.OBJECT, obj.kind);
    assertEquals("collections.OrderedDict(...)", obj.label());
    assertEquals(5L, obj.child("'k'").value);
    assertEquals(Kind.NONE, obj.child("state").child("'x'").kind);
    assertNull(Safety.reason(r.globals.iterator().next()));
  }

  @Test public void protocol5BuffersAndBytearray() {
    PickleParser.Result r = parse(b(0x80, 5, '(', 0x97, 0x98, 0x96, le(3, 8), "abc", 0x8e, le(2, 8), 0, 1, 't', '.'));
    assertNull(r.error);
    assertEquals(1, r.outOfBandBuffers);
    List<PNode> items = r.root.items();
    assertTrue(items.get(0).label().contains("not available"));
    assertEquals("bytearray(b'abc')", items.get(1).label());
    assertEquals("b'\\x00\\x01'", items.get(2).label());
  }

  @Test public void instObjAndPersistentIds() {
    PNode inst = ok(b("(S'x'\nimyapp.models\nThing\n."));
    assertEquals("myapp.models.Thing", inst.cls);
    assertEquals(List.of("'x'"), labels(inst.child("args")));
    PNode obj = ok(b("(cmyapp\nK\nK\001o."));
    assertEquals("myapp.K", obj.cls);
    assertEquals(List.of("1"), labels(obj.child("args")));
    assertTrue(ok(b("Pabc\n.")).label().contains("persistent id 'abc'"));
    assertTrue(ok(b(0x80, 2, 'K', 1, 'Q', '.')).label().contains("persistent reference"));
    assertEquals("frozenset({1, 2})", ok(b(0x80, 4, '(', 'K', 1, 'K', 2, 0x91, '.')).label());
    assertEquals("{3}", ok(b(0x80, 4, 0x8f, '(', 'K', 3, 0x90, '.')).label());
    assertEquals("(1, 2, 3)", ok(b(0x80, 2, 'K', 1, 'K', 2, 'K', 3, 0x87, '.')).label());
    assertEquals("None", ok(b(0x80, 2, 'K', 1, '0', 'N', '.')).label());
    assertEquals("[1, 1]", ok(b(0x80, 2, '(', 'K', 1, '2', 'l', '.')).label());
  }

  @Test public void copyregReconstructorShowsTheRealClass() {
    PNode o = ok(b("ccopy_reg\n_reconstructor\n(cmymod\nPoint\nc__builtin__\nobject\nNtR(dS'x'\nI1\nsb."));
    assertEquals("mymod.Point", o.cls);
    assertEquals(1L, o.child("state").child("'x'").value);
  }

  @Test public void flagsGlobalsThatCanRunCode() {
    PickleParser.Result r = parse(b("cos\nsystem\n(S'echo hi'\ntR."));
    Global g = new Global("os", "system");
    assertTrue(r.globals.contains(g));
    assertNotNull(Safety.reason(g));
    assertSame(g.getClass(), r.root.value.getClass());
    PickleParser.Result eval = parse(b(0x80, 4, 0x8c, 8, "builtins", 0x8c, 4, "eval", 0x93, 0x8c, 3, "1+1", 0x85, 'R', '.'));
    assertNotNull(Safety.reason(eval.globals.iterator().next()));
    for (String risky : List.of("posix.system", "nt.system", "subprocess.Popen", "os.path.join", "__builtin__.getattr",
        "builtins.exec", "socket.socket", "ctypes.CDLL", "importlib.import_module", "pickle.loads", "runpy._run_code",
        "webbrowser.open", "shutil.rmtree", "pty.spawn", "sys.exit", "operator.methodcaller", "types.CodeType")) {
      int dot = risky.lastIndexOf('.');
      assertNotNull(risky, Safety.reason(new Global(risky.substring(0, dot), risky.substring(dot + 1))));
    }
    for (String fine : List.of("numpy.dtype", "collections.OrderedDict", "copyreg._reconstructor", "builtins.set",
        "ossaudiodev.open", "posixpath.join", "pandas.core.frame.DataFrame", "sklearn.pipeline.Pipeline", "builtins.slice")) {
      int dot = fine.lastIndexOf('.');
      assertNull(fine, Safety.reason(new Global(fine.substring(0, dot), fine.substring(dot + 1))));
    }
  }

  @Test public void extensionCodesAreCounted() {
    PickleParser.Result r = parse(b(0x80, 2, 0x82, 5, ')', 'R', '.'));
    assertNull(r.error);
    assertEquals(1, r.extensionCodes);
  }

  @Test public void selfReferenceAndDeepNestingAreSafe() {
    PNode self = ok(b(0x80, 2, ']', 'q', 0, 'h', 0, 'a', '.'));
    assertSame(self, self.items().get(0));
    assertTrue(self.inline(100).startsWith("[[[[…]]]]"));
    int depth = 100_000;
    byte[] nested = new byte[depth * 2 + 2];
    nested[0] = (byte) 0x80;
    nested[1] = 2;
    for (int i = 0; i < depth; i++) nested[2 + i] = ']';
    for (int i = 0; i < depth - 1; i++) nested[2 + depth + i] = 'a';
    nested[nested.length - 1] = '.';
    PNode deep = ok(nested);
    assertEquals("list", deep.label());
    assertTrue(deep.inline(100).startsWith("[[[["));
  }

  @Test public void structuralErrorsAreReported() {
    assertTrue(error(b("a.")).contains("stack underflow"));
    assertTrue(error(b("t.")).contains("MARK missing"));
    assertTrue(error(b(0x80, 2, 'h', 5, '.')).contains("memo entry 5 is missing"));
    assertTrue(error(b(0x80, 2, 0xff)).contains("unknown opcode 0xff"));
    assertTrue(error(b(0x80, 9, 'N', '.')).contains("unsupported pickle protocol 9"));
    assertTrue(error(b(0x80, 4, 'K', 1, 'K', 2, 0x93, '.')).contains("STACK_GLOBAL"));
    assertTrue(error(b(0x80, 2, '(', 'K', 1, 'd', '.')).contains("odd number"));
    assertTrue(error(b(0x80, 2, 'K', 1)).contains("truncated"));
    assertTrue(error(b("")).contains("truncated"));
  }

  @Test public void lengthsPastTheEndAreRefusedWithoutReading() {
    assertTrue(error(b(0x80, 4, 0x8e, le(1L << 62, 8), "x")).contains("runs past the end"));
    assertTrue(error(b(0x80, 4, 'X', le(0xffffffffL, 4), "x")).contains("runs past the end"));
    assertTrue(error(b(0x80, 4, 0x8b, le(-5, 4), '.')).contains("negative length"));
    assertTrue(error(b(0x80, 2, 'T', le(-1, 4), '.')).contains("negative length"));
    // Unknown length (compressed input): the claim is skipped lazily and ends as truncated.
    byte[] data = b(0x80, 4, 0x8e, le(1L << 40, 8), "abc");
    PickleParser.Result r = PickleParser.parse(new ByteArrayInputStream(data), -1);
    assertTrue(r.truncated);
  }

  @Test public void largePayloadsKeepOnlyAPrefix() {
    byte[] big = new byte[200_000];
    PNode n = ok(b(0x80, 4, 0x8e, le(big.length, 8), big, '.'));
    assertEquals(200_000, n.size);
    assertTrue(n.cut);
    assertEquals(64 * 1024, ((byte[]) n.value).length);
    assertTrue(n.detail().contains(String.format("%,d bytes", 200_000)));
    byte[] text = "é".repeat(5000).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    PNode s = ok(b(0x80, 4, 'X', le(text.length, 4), text, '.'));
    assertEquals(1000, ((String) s.value).length());
    assertTrue(s.cut);
  }

  @Test public void nodeBudgetStillCollectsEveryGlobal() {
    PickleParser.Limits lim = new PickleParser.Limits();
    lim.maxNodes = 50;
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    out.writeBytes(b(0x80, 4, ']', 0x94, '('));
    for (int i = 0; i < 300; i++) out.writeBytes(b('K', i & 0xff));
    out.writeBytes(b('e'));
    // After the budget: a memoized module name reused by STACK_GLOBAL, and a joblib-style dtype lookup still work.
    out.writeBytes(b(0x8c, 2, "os", 0x94, '0', 'h', 1, 0x8c, 6, "system", 0x93, 0x8c, 2, "ls", 0x85, 'R', 'a'));
    out.writeBytes(b('h', 1, 0x8c, 5, "popen", 0x93, 'a', '.'));
    PickleParser.Result r = PickleParser.parse(new ByteArrayInputStream(out.toByteArray()), out.size(), lim);
    assertNull(r.error);
    assertTrue(r.scanOnly);
    assertTrue(r.globals.contains(new Global("os", "system")));
    assertTrue(r.globals.contains(new Global("os", "popen")));
    assertTrue(r.root.childCount() < 300);
  }

  @Test public void picklesBackToBackAndTrailingData() {
    PickleParser.Result two = parse(b("N.", 0x80, 2, 'K', 5, '.'));
    assertNull(two.error);
    assertEquals(2, two.pickles);
    assertEquals("5", two.root.children.get(1).value().label());
    PickleParser.Result trailing = parse(b(0x80, 2, 'N', '.', "garbage"));
    assertNull(trailing.error);
    assertEquals(1, trailing.pickles);
    assertNotNull(trailing.trailing);
  }

  @Test public void everyTruncationOfRealFilesEndsWithAReadableError() throws Exception {
    for (String name : List.of("data_p0.pkl", "data_p2.pkl", "data_p5.pkl", "numpy_p4.pkl", "model.joblib", "dataframe.pkl")) {
      byte[] full = Files.readAllBytes(Bytes.fixtures().resolve(name));
      assertNull(name, parse(full).error);
      for (int n = 0; n < full.length; n++) {
        PickleParser.Result r = parse(java.util.Arrays.copyOf(full, n));
        assertNotNull(name + " cut at " + n, r.error);
        assertNotNull(r.root);
      }
    }
  }

  @Test(timeout = 60_000) public void randomAndMutatedInputNeverThrows() throws Exception {
    Random rnd = new Random(42);
    for (int i = 0; i < 5000; i++) {
      byte[] junk = new byte[1 + rnd.nextInt(300)];
      rnd.nextBytes(junk);
      if (rnd.nextBoolean()) junk[0] = (byte) 0x80;
      assertNotNull(parse(junk).root);
    }
    for (String name : List.of("numpy_p4.pkl", "model.joblib", "data_p0.pkl", "data_p5.pkl")) {
      byte[] full = Files.readAllBytes(Bytes.fixtures().resolve(name));
      for (int i = 0; i < 2000; i++) {
        byte[] m = full.clone();
        for (int k = 0; k < 1 + rnd.nextInt(4); k++) m[rnd.nextInt(m.length)] = (byte) rnd.nextInt(256);
        PickleParser.Result r = parse(m);
        assertNotNull(r.root);
        r.root.label();
        r.root.inline(200);
      }
    }
  }

  @Test public void sniffTellsPicklesFromText() {
    assertEquals(Formats.Kind.UNKNOWN, sniff("amends \"pkl:Project\"\n\npackage {\n  name = \"demo\"\n}\n"));
    assertEquals(Formats.Kind.UNKNOWN, sniff("x = 1\nname = \"a.b\"\nend."));
    assertEquals(Formats.Kind.UNKNOWN, sniff("Xabc is a sentence that ends with a dot."));
    assertEquals(Formats.Kind.UNKNOWN, sniff("import \"foo.pkl\"\nmodule bar."));
    assertEquals(Formats.Kind.UNKNOWN, sniff(""));
    assertEquals(Formats.Kind.PICKLE, sniff("N."));
    assertEquals(Formats.Kind.PICKLE, sniff("(dp0\nS'a'\np1\nI1\ns."));
    assertEquals(Formats.Kind.PICKLE, Formats.sniff(b(0x80, 4, 0x95), 3, 0x95));
    assertEquals(Formats.Kind.ZLIB, Formats.sniff(b(0x78, 0x9c, 1), 3, 1));
    assertEquals(Formats.Kind.GZIP, Formats.sniff(b(0x1f, 0x8b, 8, 0), 4, 0));
    assertTrue(Formats.isPickle(Formats.Kind.ZLIB));
    assertFalse(Formats.isPickle(Formats.Kind.NPY));
  }

  private static Formats.Kind sniff(String text) {
    byte[] data = b(text);
    return Formats.sniff(data, data.length, data.length == 0 ? -1 : data[data.length - 1] & 0xff);
  }
}
