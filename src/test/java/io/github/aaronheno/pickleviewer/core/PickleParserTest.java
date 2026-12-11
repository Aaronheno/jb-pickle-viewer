package io.github.aaronheno.pickleviewer.core;

import io.github.aaronheno.pickleviewer.core.PNode.Global;
import io.github.aaronheno.pickleviewer.core.PNode.Kind;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPOutputStream;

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
  @Rule public TemporaryFolder tmp = new TemporaryFolder();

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

  /** A joblib NumpyArrayWrapper of {@code count} items of {@code dtype}, built and given its state (NEWOBJ, BUILD). */
  public static byte[] wrapper(String dtype, int count) {
    return b("cjoblib.numpy_pickle\nNumpyArrayWrapper\n)", 0x81, "}(U", 5, "dtypecnumpy\ndtype\nU", dtype.length(), dtype,
        0x89, 0x88, 0x87, 'R', 'U', 5, "shape", count < 256 ? b('K', count) : b('J', le(count, 4)), 0x85, 'U', 5, "orderU", 1, "Cub");
  }

  /** A plain pickle in which the bytes after a wrapper call os.system: pickle.load runs them, they are not array data. */
  public static byte[] hiddenAfterWrapper() {
    byte[] hidden = b("cos\nsystem\n(S'echo hidden'\ntR0");
    return b(0x80, 2, wrapper("u1", hidden.length), hidden, '.');
  }

  @Test public void joblibArrayBytesFollowOnlyTopLevelWrappers() {
    // joblib.load reads an object array's items with plain pickle.load, which reads no array bytes after a wrapper.
    PickleParser.Result r = parse(b(0x80, 2, wrapper("O8", 1), hiddenAfterWrapper(), '.'));
    assertNull(r.error, r.error);
    assertTrue(r.globals.toString(), r.globals.contains(new Global("os", "system")));
    PickleParser.Limits plain = new PickleParser.Limits();
    plain.joblibArrays = false;
    byte[] data = hiddenAfterWrapper();
    r = PickleParser.parse(new ByteArrayInputStream(data), data.length, plain);
    assertNull(r.error, r.error);
    assertTrue(r.globals.toString(), r.globals.contains(new Global("os", "system")));
  }

  @Test public void joblibFilesAreAlsoReadTheWayPickleLoadReadsThem() throws IOException {
    // Nothing in the file says whether joblib.load or pickle.load will read it, nor whether gzip.open unwraps it first.
    Global system = new Global("os", "system");
    Path plain = tmp.newFile("hidden.pkl").toPath(), gzip = tmp.newFile("hidden.pkl.gz").toPath();
    Files.write(plain, hiddenAfterWrapper());
    try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(gzip))) {
      out.write(hiddenAfterWrapper());
    }
    for (Path p : List.of(plain, gzip)) {
      Formats.PickleContent pc = (Formats.PickleContent) Formats.open(p);
      assertFalse(pc.result().globals.contains(system));
      assertNotNull(p.toString(), pc.plain());
      assertTrue(pc.plain().globals.toString(), pc.plain().globals.contains(system));
    }
  }

  /** {@code head}, then {@code unit} {@code times} times, then {@code tail}, made while it is read: huge inputs cost no memory. */
  static InputStream repeated(byte[] head, byte[] unit, long times, byte[] tail) {
    long body = unit.length * times, total = head.length + body + tail.length;
    return new InputStream() {
      long pos;

      @Override public int read() {
        if (pos >= total) return -1;
        long p = pos++ - head.length;
        return (p < 0 ? head[(int) (p + head.length)] : p < body ? unit[(int) (p % unit.length)] : tail[(int) (p - body)]) & 0xff;
      }
    };
  }

  private static void assertStopped(PickleParser.Result r, String why) {
    assertNotNull("expected reading to stop: " + why, r.error);
    assertTrue(r.error, r.error.contains(why));
  }

  @Test public void stackAndMemoHaveLimits() {
    // Each of these is a few bytes repeated; before the limits each grew until the heap ran out.
    assertStopped(PickleParser.parse(repeated(b(0x80, 2), b('N'), 1_000_001, b('.')), -1), "stacks more than 1,000,000 values");
    assertStopped(PickleParser.parse(repeated(b(0x80, 2), b('('), 1_000_001, b('.')), -1), "stacks more than 1,000,000 values");
    assertStopped(PickleParser.parse(repeated(b(0x80, 4, 'N'), b(0x94), 1_000_001, b('.')), -1), "keeps more than 1,000,000 values");
    // Storing again under a key already used adds nothing.
    PickleParser.Result r = PickleParser.parse(repeated(b(0x80, 2, 'N'), b('q', 0), 2_000_000, b('.')), -1);
    assertNull(r.error, r.error);
    // The values read before the stop are listed, but no more than any other container lists.
    r = PickleParser.parse(repeated(b(0x80, 2), b('N'), 1_000_001, b('.')), -1);
    assertEquals(10_000, r.root.childCount());
  }

  @Test public void aSmallZlibFileOfNonesStopsAtTheStackLimit() throws IOException {
    // The reviewer's 58 KB .joblib: zlib of 60 million None opcodes, which used to exhaust a 2 GB heap.
    Path p = tmp.newFile("nones.joblib").toPath();
    try (OutputStream out = new DeflaterOutputStream(Files.newOutputStream(p))) {
      repeated(b(0x80, 2), b('N'), 60_000_000, b('.')).transferTo(out);
    }
    assertTrue(Files.size(p) < 100_000);
    assertStopped(((Formats.PickleContent) Formats.open(p)).result(), "stacks more than 1,000,000 values");
  }

  @Test public void keptTextHasABudget() {
    // 40,000 memoized strings of 1,000 characters pass the 32M-character budget: later ones keep a short prefix,
    // and module and class names after it still resolve.
    String module = "sklearn.ensemble._hist_gradient_boosting.gradient_boosting", name = "HistGradientBoostingClassifier";
    byte[] unit = b('X', le(1000, 4), "a".repeat(1000), 0x94, '0');
    byte[] tail = b('(', 'j', le(0, 4), 'j', le(39_999, 4), 0x8c, module.length(), module, 0x8c, name.length(), name, 0x93, 't', '.');
    PickleParser.Result r = PickleParser.parse(repeated(b(0x80, 4), unit, 40_000, tail), -1);
    assertNull(r.error, r.error);
    List<PNode> items = r.root.items();
    assertEquals(1000, items.get(0).str().length());
    PNode late = items.get(1);
    assertTrue(late.str().length() <= 100);
    assertTrue(late.cut);
    assertEquals(1000, late.size);
    assertTrue(r.globals.toString(), r.globals.contains(new Global(module, name)));
  }

  @Test public void sharedValuesAndLongCellsStayWithinBudget() {
    // The reviewer's 533-byte zlib file built 60,000 arrays from one 10,000-item list: a copy for each ran out of memory.
    PickleParser.Result r = parse(b(0x80, 2, "cnumpy.core.multiarray\n_frombuffer\n", 'q', 0, ']', 'q', 1, '(', 'K', 0, 'K', 0, 'e',
        '0', '0', '(', 'h', 0, '(', 'h', 1, "NNNtR", 'h', 0, '(', 'h', 1, "NNNtR", 'l', '.'));
    assertNull(r.error, r.error);
    List<PNode> arrays = r.root.items();
    assertEquals(Kind.ARRAY, arrays.get(0).kind);
    assertSame(arrays.get(0).children, arrays.get(1).children);

    // One None appended 10,000 times is one node but 10,000 entries: the reviewer's 240 KB file made 200 million of them.
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    out.writeBytes(b(0x80, 2, ']', '('));
    byte[] dups = new byte[9_999];
    java.util.Arrays.fill(dups, (byte) '2');
    for (int i = 0; i < 20; i++) out.writeBytes(b(']', '(', 'N', dups, 'e'));
    out.writeBytes(b('e', '.'));
    PickleParser.Limits lim = new PickleParser.Limits();
    lim.maxNodes = 1_000;
    PickleParser.Result entries = PickleParser.parse(new ByteArrayInputStream(out.toByteArray()), out.size(), lim);
    assertNull(entries.error, entries.error);
    assertTrue(entries.scanOnly);

    // Byte-string cells keep a short start, as str cells do: thousands of arrays of 64 KB items would fill the heap.
    PNode data = new PNode(Kind.BYTES, "a".repeat(5_000).getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
    data.size = 5_000;
    PNode array = new PNode(Kind.OBJECT);
    Known.makeArray(array, DType.parse("|S5000"), new long[]{1}, false, data);
    String cell = (String) array.children.get(0).value().value;
    assertTrue(cell, cell.length() < 100);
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
    assertEquals(Formats.Kind.PICKLE, Formats.sniff(b(0x80, 4, 0x95), 3));
    assertEquals(Formats.Kind.ZLIB, Formats.sniff(b(0x78, 0x9c, 1), 3));
    assertEquals(Formats.Kind.GZIP, Formats.sniff(b(0x1f, 0x8b, 8, 0), 4));
    assertTrue(Formats.isPickle(Formats.Kind.ZLIB));
    assertFalse(Formats.isPickle(Formats.Kind.NPY));
  }

  @Test public void headerlessPicklesWithBytesAfterStopArePickles() {
    // pickle.load stops at STOP and ignores the rest, so a newline after it must not make the file "not a pickle".
    assertEquals(Formats.Kind.PICKLE, sniff("cos\nsystem\n(S'echo PWNED'\ntR.\n"));
    byte[] big = b("(lp0\n", "I1\na".repeat(2_000), ".\n");
    assertEquals(Formats.Kind.PICKLE, Formats.sniff(java.util.Arrays.copyOf(big, Formats.HEAD), big.length));
  }

  private static Formats.Kind sniff(String text) {
    byte[] data = b(text);
    return Formats.sniff(data, data.length);
  }
}
