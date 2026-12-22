package io.github.aaronheno.pickleviewer;

import com.intellij.openapi.fileEditor.FileEditorProvider;
import com.intellij.openapi.fileEditor.ex.FileEditorProviderManager;
import com.intellij.openapi.fileTypes.FileType;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.testFramework.PlatformTestUtil;
import com.intellij.testFramework.VfsTestUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.intellij.ui.EditorNotificationPanel;
import com.intellij.ui.table.JBTable;
import com.intellij.ui.treeStructure.Tree;
import com.intellij.util.ui.UIUtil;
import io.github.aaronheno.pickleviewer.core.Bytes;
import io.github.aaronheno.pickleviewer.core.Formats;
import io.github.aaronheno.pickleviewer.core.PNode;
import io.github.aaronheno.pickleviewer.core.PickleParserTest;
import io.github.aaronheno.pickleviewer.core.Safety;

import javax.imageio.ImageIO;
import javax.swing.AbstractButton;
import javax.swing.JComponent;
import javax.swing.JTextArea;
import java.awt.Component;
import java.awt.Container;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

public class ViewerEditorTest extends BasePlatformTestCase {
  @Override protected String getTestDataPath() { return Bytes.fixtures().toString(); }

  private ViewerEditorProvider provider() {
    return FileEditorProvider.EP_FILE_EDITOR_PROVIDER.findExtensionOrFail(ViewerEditorProvider.class);
  }

  public void testFileTypesAndProviderChoice() {
    assertType("numpy_p4.pkl", ViewerFileType.PICKLE);
    assertType("model.joblib", ViewerFileType.JOBLIB);
    assertType("f8_2d.npy", ViewerFileType.NPY);
    assertType("arrays.npz", ViewerFileType.NPZ);
    assertType("data_p0.pkl", ViewerFileType.PICKLE);

    VirtualFile text = myFixture.copyFileToProject("config.pkl");
    assertNotSame("a text .pkl (Apple Pkl) must not become a pickle", ViewerFileType.PICKLE, text.getFileType());
    assertFalse(text.getFileType().isBinary());
    assertFalse(provider().accept(getProject(), text));
    assertFalse(FileEditorProviderManager.getInstance().getProviderList(getProject(), text).stream().anyMatch(p -> p instanceof ViewerEditorProvider));
  }

  private void assertType(String name, FileType expected) {
    VirtualFile f = myFixture.copyFileToProject(name);
    assertEquals(name, expected, f.getFileType());
    assertTrue(name, provider().accept(getProject(), f));
    List<FileEditorProvider> chosen = FileEditorProviderManager.getInstance().getProviderList(getProject(), f);
    assertTrue(name + " -> " + chosen, chosen.stream().anyMatch(p -> p instanceof ViewerEditorProvider));
  }

  public void testEditorsLoadEveryKindOfFile() throws Exception {
    Path renders = rendersDir();
    open("references_system.pkl", Tree.class, renders == null ? null : renders.resolve("pickle-references-system.png"));
    open("model.joblib", Tree.class, renders == null ? null : renders.resolve("joblib-sklearn-pipeline.png"));
    open("f8_2d.npy", JBTable.class, renders == null ? null : renders.resolve("npy-float64-2d.png"));
    open("arrays.npz", JBTable.class, renders == null ? null : renders.resolve("npz-archive.png"));
    open("dataframe.pkl", Tree.class, null);
    open("objects.npy", Tree.class, null);
    JComponent error = open("model_bz2.joblib", JTextArea.class, null);
    assertTrue(UIUtil.findComponentOfType(error, JTextArea.class).getText().contains("not supported"));
  }

  public void testPagingThroughALargeArray() throws Exception {
    int n = 1_200;
    ByteBuffer bb = ByteBuffer.allocate(n * 8).order(ByteOrder.LITTLE_ENDIAN);
    for (int i = 0; i < n; i++) bb.putLong(i * 10L);
    VirtualFile f = VfsTestUtil.createFile(myFixture.getTempDirFixture().getFile(""), "big.npy", Bytes.npy("'<i8'", false, "(" + n + ",)", bb.array()));
    ViewerEditor editor = (ViewerEditor) provider().createEditor(getProject(), f);
    try {
      editor.loading.get(30, TimeUnit.SECONDS);
      JBTable table = waitFor(() -> UIUtil.findComponentOfType(editor.getComponent(), JBTable.class));
      assertEquals("0", table.getValueAt(0, 1));
      assertEquals(500, table.getRowCount());
      button(editor.getComponent(), "Last").doClick();
      waitFor(() -> "10000".equals(table.getValueAt(0, 1)) ? table : null);
      assertEquals(200, table.getRowCount());
      assertEquals("11990", table.getValueAt(199, 1));
      button(editor.getComponent(), "Previous").doClick();
      waitFor(() -> "5000".equals(table.getValueAt(0, 1)) ? table : null);
    } finally {
      Disposer.dispose(editor);
    }
  }

  private static Views.Shown pickleView(byte[] data) {
    return Views.pickle(new Formats.PickleContent(Bytes.parse(data), data.length, null, null, null));
  }

  private static List<String> banners(JComponent c) {
    return UIUtil.findComponentsOfType(c, EditorNotificationPanel.class).stream().map(EditorNotificationPanel::getText).toList();
  }

  /** Opens {@code data} as a file called {@code name}, the way a user opens it, and returns the texts of its banners. */
  private List<String> openedBanners(String name, byte[] data) throws Exception {
    VirtualFile f = VfsTestUtil.createFile(myFixture.getTempDirFixture().getFile(""), name, data);
    ViewerEditor editor = (ViewerEditor) provider().createEditor(getProject(), f);
    try {
      editor.loading.get(30, TimeUnit.SECONDS);
      waitFor(() -> UIUtil.findComponentOfType(editor.getComponent(), Tree.class));
      return banners(editor.getComponent());
    } finally {
      Disposer.dispose(editor);
    }
  }

  private static final String NOTHING_KNOWN =
      "Found no reference the viewer knows to run code. That is not proof the file is safe to load.";

  /** os.system('echo PWNED'), then STOP: the call a crafted file hides from the viewer. It only runs if the file is loaded. */
  private static final byte[] PAYLOAD = Bytes.b("cos\nsystem\n(X", Bytes.le(10, 4), "echo PWNEDtR.");

  /** A warning is shown (each ends by telling the reader to trust the file only as far as its source), and no all-clear. */
  private static void assertWarned(String what, List<String> texts) {
    assertTrue(what + ": " + texts,
        texts.stream().anyMatch(t -> t.endsWith("Load it only if you trust its source.") || t.endsWith("Treat the file as untrusted.")));
    assertFalse(what + ": " + texts,
        texts.stream().anyMatch(t -> t.startsWith("References nothing known") || t.startsWith("Found no reference")));
  }

  private static byte[] u(String s) { return Bytes.b('U', s.length(), s); }

  private static byte[] su(String s) { return Bytes.b(0x8c, s.length(), s); }

  private static byte[] dtype(String d) { return Bytes.b("cnumpy\ndtype\n", u(d), 0x89, 0x88, 0x87, 'R'); }

  /** The items of a NumpyArrayWrapper's state dict, as joblib writes them, with the given dtype and shape opcodes. */
  private static byte[] state(byte[] dtype, byte[] shape) {
    return Bytes.b(u("subclass"), "cnumpy\nndarray\n", u("shape"), shape, u("order"), u("C"), u("dtype"), dtype, u("allow_mmap"), 0x89);
  }

  private static byte[] shape(int n) { return Bytes.b('K', n, 0x85); }

  private static final String WRAPPER = "cjoblib.numpy_pickle\nNumpyArrayWrapper\n)\u0081";

  /** BINBYTES of PAYLOAD: its 5-byte header is what joblib.load reads as array data, so it then runs PAYLOAD. */
  private static byte[] hidden() { return Bytes.b('B', Bytes.le(PAYLOAD.length, 4), PAYLOAD); }

  public void testJoblibArraysAreReadAsJoblibLoadReadsThem() throws Exception {
    // Each file makes joblib.load read array bytes the viewer used to read differently, hiding os.system from it.
    byte[] dtypeS5 = Bytes.b(dtype("S1"), '(', 'K', 3, u("|"), "NNN", 'K', 5, 'K', 1, 'K', 0, 't', 'b'); // dtype('S1') given elsize 5
    byte[] structObject = Bytes.b(dtype("V8"), '(', 'K', 3, u("|"), 'N', u("a"), 0x85, '}', u("a"), dtype("O8"), 'K', 0, 0x86, 's',
        'K', 8, 'K', 1, 'K', 27, 't', 'b'); // [('a', 'O')]: joblib reads its items as a separate pickle with its own memo
    byte[] frame = Bytes.b(WRAPPER, "}(", state(dtype("u1"), shape(5)), "ub", "NNNNN");
    List<Object[]> cases = List.of(
        new Object[]{"a later key wins", Bytes.b(0x80, 2, WRAPPER, "}(", state(dtype("u1"), shape(0)), u("shape"), shape(5), "ub", hidden(), '.'), "os.system"},
        new Object[]{"alignment set to True", Bytes.b(0x80, 2, WRAPPER, "}(", state(dtype("u1"), shape(1)), u("numpy_array_alignment_bytes"), 0x88,
            "ub", 4, hidden(), '.'), "os.system"},
        new Object[]{"array inside a frame", Bytes.b(0x80, 4, 0x95, Bytes.le(frame.length, 8), frame, hidden(), '.'), "not checked"},
        new Object[]{"made by __newobj_ex__", Bytes.b(0x80, 2, "ccopyreg\n__newobj_ex__\n(cjoblib.numpy_pickle\nNumpyArrayWrapper\n)}tR", "}(",
            state(dtype("u1"), shape(5)), "ub", hidden(), '.'), "os.system"},
        new Object[]{"wrapper built twice", Bytes.b(0x80, 2, WRAPPER, 'q', 0, "}(", state(dtype("u1"), shape(1)), "ub", "N0", 'h', 0, "}(", u("shape"),
            shape(5), "ub", hidden(), '.'), "not checked"},
        new Object[]{"object field", Bytes.b(0x80, 2, su("numpy"), 'q', 0, '0', su("ndarray"), 'q', 1, '0', WRAPPER, "}(", state(structObject, shape(3)),
            "ub", 0x80, 4, su("os"), 0x94, '0', su("system"), 0x94, '0', "N0N0N0", 'h', 0, 'h', 1, 0x93, su("echo PWNED"), 0x85, 'R', '.', '.'), "os.system"},
        // The flags of a dtype's state can make it hold objects: joblib reads this as a pickle with its own memo, where
        // memo 0 and 1 are os and system. Read as 8 bytes of dtype('S8'), what follows took them from this memo: numpy.ndarray.
        new Object[]{"objects by the flags", Bytes.b(0x80, 2, su("numpy"), 'q', 0, '0', su("ndarray"), 'q', 1, '0', WRAPPER, "}(",
            state(Bytes.b(dtype("S8"), '(', 'K', 3, u("|"), "NNN", 'K', 8, 'K', 1, 'K', 1, "tb"), shape(1)), "ub",
            0x80, 4, su("os"), 0x94, '0', su("system"), 0x94, '0', 'h', 0, 'h', 1, 0x93, su("echo PWNED"), 0x85, 'R', '.', '.'), "does not follow"},
        // joblib.load reads 5 bytes of array data; reading 1 byte, the viewer took PAYLOAD for the data of a SHORT_BINBYTES.
        new Object[]{"item size from the dtype state", Bytes.b(0x80, 2, WRAPPER, "}(", state(dtypeS5, shape(1)), "ub", 'N', 'C', 2 + PAYLOAD.length,
            "NN", PAYLOAD, '.'), "os.system"},
        // A wrapper reached some other way, which the viewer cannot follow: it must say so.
        new Object[]{"copy.copy of a wrapper from the memo", Bytes.b(0x80, 2, WRAPPER, 'q', 0, '0', "ccopy\ncopy\n(", 'h', 0, "tR}(",
            state(dtype("u1"), shape(5)), "ub", hidden(), '.'), "not checked"},
        new Object[]{"copy.copy of a wrapper", Bytes.b(0x80, 2, "ccopy\ncopy\n(", WRAPPER, "tR}(", state(dtype("u1"), shape(5)), "ub", hidden(), '.'),
            "not checked"},
        new Object[]{"object.__new__", Bytes.b(0x80, 2, "cbuiltins\nobject.__new__\n(cjoblib.numpy_pickle\nNumpyArrayWrapper\ntR}(",
            state(dtype("u1"), shape(5)), "ub", hidden(), '.'), "not checked"},
        new Object[]{"attributes from __init__", Bytes.b(0x80, 2, "cjoblib.numpy_pickle\nNumpyArrayWrapper\n(cnumpy\nndarray\n", shape(1), u("C"),
            dtype("u1"), 0x89, 'K', 4, "tR}(", u("dtype"), dtype("u1"), u("shape"), shape(1), u("order"), u("C"), "ub", 4, hidden(), '.'), "not checked"},
        new Object[]{"DUP of a wrapper", Bytes.b(0x80, 2, WRAPPER, '2', "}(", state(dtype("u1"), shape(1)), "ub", "N0}(", u("shape"), shape(5), "ub",
            hidden(), '.'), "not checked"});
    for (Object[] c : cases) {
      List<String> texts = openedBanners("case.joblib", (byte[]) c[1]);
      assertWarned((String) c[0], texts);
      assertTrue(c[0] + ": " + texts, texts.stream().anyMatch(t -> t.contains((String) c[2])));
    }
  }

  public void testNamesReachedIndirectlyAreFlagged() throws Exception {
    List<byte[]> files = List.of(
        Bytes.b("clogging.config\n_resolve\n(S'os.system'\ntR(S'echo PWNED'\ntR."),
        Bytes.b(0x80, 2, "cinspect\ngetattr_static\n(cposixpath\nos\n", u("system"), "tR(", u("echo PWNED"), "tR."),
        Bytes.b(0x80, 4, su("posixpath"), su("os.system"), 0x93, su("echo PWNED"), 0x85, 'R', '.'),
        Bytes.b(0x80, 2, "cnumpy.testing\nrunstring\n(", u("import os; os.system('echo PWNED')"), "}tR."),
        Bytes.b("cjoblib.numpy_pickle_compat\nNDArrayWrapper\n)", 0x81, "}(", u("filename"), u("C:/Users/Public/other.pkl"), "ub."),
        // Attributes that reach anything by name, and loaders under other names.
        Bytes.b("cposixpath\n__dict__\n."), Bytes.b("cbuiltins\nobject.__subclasses__\n."), Bytes.b("cbuiltins\nobject.__getattribute__\n."),
        Bytes.b("cposixpath\njoin.__globals__\n."), Bytes.b("ccollections\n__builtins__\n."), Bytes.b("cnumpy.lib.npyio\nload\n."),
        Bytes.b("cnumpy.lib._npyio_impl\nload\n."), Bytes.b("cnumpy.ctypeslib\nload_library\n."));
    for (int i = 0; i < files.size(); i++) assertWarned("file " + i, openedBanners("indirect" + i + ".pkl", files.get(i)));
  }

  public void testNamesLongerThanTheViewerKeepsAreNotCalledChecked() throws Exception {
    // builtins.abs.__self__ is the builtins module, so this name ends at builtins.eval, past the 1,000 characters kept.
    String name = "abs.__self__" + ".abs.__self__".repeat(80) + ".eval";
    List<byte[]> files = List.of(Bytes.b(0x80, 4, "cbuiltins\n", name, "\n(", su("print('PWNED')"), "tR."),
        Bytes.b(0x80, 4, su("builtins"), 'X', Bytes.le(name.length(), 4), name, 0x93, su("print('PWNED')"), 0x85, 'R', '.'));
    for (int i = 0; i < files.size(); i++) {
      List<String> texts = openedBanners("long" + i + ".pkl", files.get(i));
      assertWarned("file " + i, texts);
      assertTrue(texts.toString(), texts.stream().anyMatch(t -> t.contains("longer than this viewer keeps")));
    }
    // One such name used three times is one name.
    byte[] thrice = Bytes.b(0x80, 4, "cbuiltins\n", name, "\n0cbuiltins\n", name, "\n0cbuiltins\n", name, "\n0N.");
    assertTrue(banners(pickleView(thrice).component()).contains(
        "Names 1 global(s) longer than this viewer keeps, so only their start was checked. Treat the file as untrusted."));
  }

  public void testShapeItemsAndClassesChangedAfterwardsAreNotFollowed() throws Exception {
    // Each makes joblib.load read array bytes that the viewer read differently, so it saw no os.system and called the file
    // safe. The class comes from a lookup that names nothing on the viewer's list.
    byte[] cls = Bytes.b("coperator\ngetitem\n(cbuiltins\ndict\n(cinspect\ngetmembers\n(cjoblib\nnumpy_pickle\ntRtR", u("NumpyArrayWrapper"), "tR");
    byte[] attrs = Bytes.b("}(", state(dtype("u1"), shape(5)), 'u');
    byte[] namespace = Bytes.b(0x80, 2, "cargparse\nNamespace\n)", 0x81);
    // joblib.load reads 60 bytes of array data and then runs PAYLOAD; reading 5, the viewer took PAYLOAD for bytes.
    byte[] sixty = Bytes.b("NNNNN", 'C', 53 + PAYLOAD.length, new byte[53], PAYLOAD, "N.");
    byte[] setitem = Bytes.b("coperator\nsetitem\n(", 'h', 1);
    List<Object[]> cases = List.of(
        // SETITEM replaces an item of a list: joblib.load reads shape [60, 1], 60 bytes; the viewer read (0, 1, 60), none.
        new Object[]{"an item of the shape list replaced", Bytes.b(0x80, 2, WRAPPER, "}(", state(dtype("u1"), Bytes.b("](K", 0, 'K', 1, "eK", 0, 'K', 60, 's')),
            "ub", 'C', 58 + PAYLOAD.length, new byte[58], PAYLOAD, "N.")},
        // The same through a call, on the shape list or on the state dict, both kept for reuse.
        new Object[]{"the shape list changed by a call", Bytes.b(0x80, 2, "]q", 1, 'K', 5, "a0", setitem, 'K', 0, 'K', 60, "tR0", WRAPPER, "}(",
            state(dtype("u1"), Bytes.b('h', 1)), "ub", sixty)},
        new Object[]{"the state dict changed by a call", Bytes.b(0x80, 2, WRAPPER, "}q", 1, '(', state(dtype("u1"), shape(5)), 'u', setitem,
            u("shape"), 'K', 60, 0x85, "tR0b", sixty)},
        // joblib.load sets the items of a slot state with setattr, __class__ too: the object becomes a NumpyArrayWrapper.
        new Object[]{"__class__ in a slot state", Bytes.b(namespace, attrs, '}', u("__class__"), cls, 's', 0x86, 'b', hidden(), '.')},
        new Object[]{"__class__ as a key a call makes", Bytes.b(namespace, attrs, "}cbuiltins\nstr\n(", u("__class__"), "tR", cls, 's', 0x86, 'b',
            hidden(), '.')},
        new Object[]{"a slot state a call makes", Bytes.b(namespace, attrs, "cbuiltins\ndict\n(((", u("__class__"), cls, "tltR", 0x86, 'b', hidden(), '.')},
        new Object[]{"the pair made by a call", Bytes.b(namespace, "cbuiltins\ntuple\n((", attrs, '}', u("__class__"), cls, "sltRb", hidden(), '.')});
    for (Object[] c : cases) {
      List<String> texts = openedBanners("changed.joblib", (byte[]) c[1]);
      assertWarned((String) c[0], texts);
      assertTrue(c[0] + ": " + texts, texts.stream().anyMatch(t -> t.contains("does not follow")));
    }
  }

  public void testDtypesChangedThroughAnotherReferenceAreNotFollowed() throws Exception {
    // numpy.dtype(d) and operator.getitem([d], 0) are d itself, a dtype('S100') kept for reuse: a state given to either makes
    // its items 10 bytes. joblib.load then reads 10 bytes of the array below and runs PAYLOAD; reading 100, the viewer did not.
    byte[] d = Bytes.b(dtype("S100"), '(', 'K', 3, u("|"), "NNN", 'K', 100, 'K', 1, 'K', 0, "tbq", 0, '0');
    byte[] ten = Bytes.b('(', 'K', 3, u("|"), "NNN", 'K', 10, 'K', 1, 'K', 0, 't');
    byte[] array = Bytes.b(WRAPPER, "}(", state(Bytes.b('h', 0), shape(1)), "ub", 'C', 98, new byte[8], PAYLOAD, new byte[90 - PAYLOAD.length], '.');
    List<Object[]> cases = List.of(
        new Object[]{"numpy.dtype(d)", Bytes.b(0x80, 2, d, "cnumpy\ndtype\nh", 0, 0x85, 'R', ten, "b0", array)},
        new Object[]{"operator.getitem([d], 0)", Bytes.b(0x80, 2, d, "coperator\ngetitem\n(]h", 0, "aK", 0, "tR", ten, "b0", array)},
        // Any call may return d: a state that a dtype takes counts whatever it is given to.
        new Object[]{"somelib.identity(d)", Bytes.b(0x80, 2, d, "csomelib\nidentity\nh", 0, 0x85, 'R', ten, "b0", array)},
        new Object[]{"numpy.dtype.__setstate__", Bytes.b(0x80, 4, d, "cnumpy\ndtype.__setstate__\n(cnumpy\ndtype\nh", 0, 0x85, 'R', ten, "tR0", array)});
    for (Object[] c : cases) {
      List<String> texts = openedBanners("dtype.joblib", (byte[]) c[1]);
      assertWarned((String) c[0], texts);
      assertTrue(c[0] + ": " + texts, texts.stream().anyMatch(t -> t.contains("does not follow")));
    }
  }

  public void testJoblibObjectArraysReadAsPickleLoadReadsThemSayWhereTheCheckStopped() throws Exception {
    // As joblib saves a scikit-learn ColumnTransformer: the first array is an object array, which joblib writes as a pickle
    // of its own. pickle.load reads it in the same memo as the rest, so its BINGET 3 is the estimator, not 'numpy',
    // and a STACK_GLOBAL takes its module from an object. Whether that object is a str is only known by running the file.
    byte[] data = Bytes.b(0x80, 4, su("mymod"), 0x94, su("Est"), 0x94, 0x93, 0x94, ')', 0x81, 0x94, '}', 0x94, '(', su("names_"),
        WRAPPER, "}(", state(dtype("O8"), shape(1)), "ub",
        0x80, 4, su("numpy"), 0x94, su("a"), 0x94, su("b"), 0x94, su("numpy"), 0x94, 'h', 3, su("dtype"), 0x93, '.', "ub.");
    List<String> texts = openedBanners("estimator.joblib", data);
    assertWarned("object array", texts);
    assertTrue(texts.toString(), texts.contains("Read with pickle.load instead of joblib.load, this file was not fully checked. A STACK_GLOBAL "
        + "takes its name from a value only running the pickle gives, so this viewer stopped reading at byte 198. Load it only if you trust its source."));
  }

  public void testWrappersOfALookedUpClassAreNotFollowed() throws Exception {
    // The class comes from a lookup, not a named global; joblib.load still reads an array after the instance's BUILD.
    byte[] cls = Bytes.b("coperator\ngetitem\n(cjoblib.numpy_pickle\n__dict__\n", u("NumpyArrayWrapper"), "tR");
    byte[] rest = Bytes.b("}(", state(dtype("u1"), shape(5)), "ub", hidden(), '.');
    List<byte[]> files = List.of(Bytes.b(0x80, 2, "ccopyreg\n_reconstructor\n(", cls, "cbuiltins\nobject\nNtR", rest),
        Bytes.b(0x80, 2, "cbuiltins\nobject.__new__\n(", cls, "tR", rest),
        Bytes.b(0x80, 2, cls, ')', 0x81, rest),
        // the same three functions reached under another name
        Bytes.b(0x80, 4, "cre\ncopyreg._reconstructor\n(", cls, "cbuiltins\nobject\nNtR", rest),
        Bytes.b(0x80, 4, "ctyping\ncopyreg.__newobj__\n(", cls, "tR", rest),
        Bytes.b(0x80, 4, "cargparse\nNamespace.__new__\n(", cls, "tR", rest));
    for (int i = 0; i < files.size(); i++) {
      List<String> texts = openedBanners("lookup" + i + ".joblib", files.get(i));
      assertWarned("file " + i, texts);
      assertTrue(texts.toString(), texts.stream().anyMatch(t -> t.contains("does not follow")));
    }
  }

  public void testShapesNotFullyKeptAreNotRead() throws Exception {
    // A list made before the node budget runs out and filled after it, so its items [1, 5] are not kept. joblib.load reads
    // 5 bytes of array data and then runs PAYLOAD; taken as shape (), 1 byte, PAYLOAD hid in a SHORT_BINBYTES.
    byte[] data = Bytes.b(0x80, 2, ']', 'q', 0, '0', "N0".repeat(1_000_001), 'h', 0, 'K', 1, 'a', 'K', 5, 'a', '0',
        WRAPPER, "}(", state(dtype("u1"), Bytes.b('h', 0)), "ub", 'N', 'C', 2 + PAYLOAD.length, "NN", PAYLOAD, '.');
    assertWarned("shape", openedBanners("shape.joblib", data));
  }

  public void testManyLongNamesAreCheckedOncePerName() {
    // 4,000 globals with long dotted names, every other one in a risky module. Counted in bytes allocated, not in time:
    // building the view must not check each name again for every comparison of a sort.
    java.io.ByteArrayOutputStream raw = new java.io.ByteArrayOutputStream();
    raw.writeBytes(Bytes.b(0x80, 4));
    String tail = ".abcdefghi".repeat(99);
    for (int i = 0; i < 4_000; i++) raw.writeBytes(Bytes.b('c', i % 2 == 0 ? "os" : "mod", "\nf" + i + tail + "\n0"));
    raw.writeBytes(Bytes.b("N."));
    byte[] data = raw.toByteArray();
    Formats.PickleContent pc = new Formats.PickleContent(Bytes.parse(data), data.length, null, null, null);
    com.sun.management.ThreadMXBean mx = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
    long before = mx.getCurrentThreadAllocatedBytes();
    Views.pickle(pc);
    long view = mx.getCurrentThreadAllocatedBytes() - before;
    assertTrue(String.format("building the view allocated %,d bytes", view), view < 200L << 20);
    // One check of one name grows with its length, not with its square.
    PNode.Global g = new PNode.Global("mod", "f" + ".a".repeat(499));
    before = mx.getCurrentThreadAllocatedBytes();
    for (int i = 0; i < 1_000; i++) Safety.reason(g);
    long checks = mx.getCurrentThreadAllocatedBytes() - before;
    assertTrue(String.format("1,000 checks allocated %,d bytes", checks), checks < 100L << 20);
  }

  public void testOldJoblibArraysReadAsOpcodesAreNotCalls() throws Exception {
    // joblib 1.1 and older wrote no alignment byte, so pickle.load reads the array data as opcodes. These first bytes make
    // it call a string (in a dict) or the wrapper (in a list); both only raise an error, so the file looks as before.
    byte[] wrapper = Bytes.b(WRAPPER, "}(", state(dtype("u1"), shape(4)), "ub");
    List<byte[]> files = List.of(Bytes.b(0x80, 2, "}(", u("a"), wrapper, "RNNN", "u."), Bytes.b(0x80, 2, ']', wrapper, "NRNN", "a."));
    for (int i = 0; i < files.size(); i++) assertEquals("file " + i, List.of(NOTHING_KNOWN), openedBanners("old" + i + ".joblib", files.get(i)));
  }

  public void testCutGlobalsAndExtensionCodesAreNotCalledSafe() throws Exception {
    // 100,001 different names that pickle.load can resolve (builtins.abs.__self__ is the builtins module), then os.system.
    String[] f = {"abs", "all", "any", "ascii", "bin", "chr", "len", "hex", "oct", "ord"};
    java.io.ByteArrayOutputStream raw = new java.io.ByteArrayOutputStream();
    raw.writeBytes(Bytes.b(0x80, 4));
    for (int i = 0; i <= 100_000; i++) {
      StringBuilder name = new StringBuilder();
      for (char d : String.valueOf(i).toCharArray()) name.append(name.isEmpty() ? "" : ".__self__.").append(f[d - '0']);
      raw.writeBytes(Bytes.b("cbuiltins\n", name.toString(), "\n0"));
    }
    raw.writeBytes(PAYLOAD);
    java.io.ByteArrayOutputStream zlib = new java.io.ByteArrayOutputStream();
    try (java.util.zip.DeflaterOutputStream out = new java.util.zip.DeflaterOutputStream(zlib)) {
      raw.writeTo(out);
    }
    List<String> texts = openedBanners("many.pkl", zlib.toByteArray());
    assertWarned("100,001 globals", texts);
    assertTrue(texts.toString(), texts.stream().anyMatch(t -> t.contains("os.system")));
    // copyreg.add_extension registers os.system under code 1, which EXT1 then calls.
    texts = openedBanners("ext.pkl", Bytes.b(0x80, 2, "ccopyreg\nadd_extension\n(", u("os"), u("system"), 'K', 1, "tR0", 0x82, 1, '(',
        u("echo PWNED"), "tR."));
    assertWarned("extension code", texts);
  }

  public void testCodeHiddenInJoblibArrayBytesIsFlagged() throws Exception {
    // The reviewer's file: joblib.load reads the 30 bytes after the wrapper as array data, pickle.load runs them as os.system.
    byte[] data = PickleParserTest.hiddenAfterWrapper();
    assertEquals(126, data.length);
    List<String> texts = openedBanners("hidden.pkl", data);
    assertTrue(texts.toString(), texts.contains("Read with pickle.load instead of joblib.load, this file would also reference names "
        + "that can run code or reach the system: os.system. Load it only if you trust its source."));
    assertFalse(texts.toString(), texts.contains(NOTHING_KNOWN));
  }

  public void testBytesAfterJoblibArraysThatStopTheViewerAreNotCalledSafe() throws Exception {
    // After the wrapper, pickle.load reads on past an integer longer than this viewer reads, and past a STACK_GLOBAL
    // whose names come from calls; this viewer cannot follow either, so it must say the rest was not checked.
    List<byte[]> afters = List.of(Bytes.b("I0x", "f".repeat(6000), "\n0cos\nsystem\n(S'echo'\ntR0"),
        Bytes.b("cbuiltins\nstr\n(S'os'\ntRcbuiltins\nstr\n(S'system'\ntR", 0x93, "(S'echo'\ntR0"),
        // builtins.__name__ is the string 'builtins', so this STACK_GLOBAL is builtins.eval.
        Bytes.b("cbuiltins\n__name__\n", su("eval"), 0x93, su("__import__('os').system('echo PWNED')"), 0x85, "R0"));
    for (int i = 0; i < afters.size(); i++) {
      byte[] after = afters.get(i);
      List<String> texts = openedBanners("stopped" + i + ".pkl", Bytes.b(0x80, 2, PickleParserTest.wrapper("u1", after.length), after, '.'));
      assertTrue(texts.toString(), texts.stream().anyMatch(t -> t.startsWith("Read with pickle.load instead of joblib.load, this file was "
          + "not fully checked. ") && t.contains("so this viewer stopped reading at byte ") && t.endsWith("Load it only if you trust its source.")));
      assertFalse(texts.toString(), texts.contains(NOTHING_KNOWN));
    }
  }

  public void testRealJoblibFilesShowNoNewBanner() throws Exception {
    // Read as pickle.load reads them, they stop at the first array's padding byte with nothing new: they look as before.
    for (String name : List.of("model.joblib", "model_gzip.joblib", "bundle.joblib")) {
      assertEquals(name, List.of(NOTHING_KNOWN), banners(open(name, Tree.class, null)));
    }
  }

  public void testALimitThatStopsReadingIsNotCalledSafe() {
    byte[] nones = new byte[1_000_004];
    java.util.Arrays.fill(nones, (byte) 'N');
    nones[0] = (byte) 0x80;
    nones[1] = 2;
    nones[nones.length - 1] = '.';
    List<String> texts = banners(pickleView(nones).component());
    assertTrue(texts.toString(), texts.stream().anyMatch(t -> t.contains("names after it are not checked")));
    assertFalse(texts.toString(), texts.contains(NOTHING_KNOWN));
  }

  public void testSharedListsDoNotExpandIntoMillionsOfRows() throws Exception {
    // [inner] * 200 where inner = [0] * 200, through the memo: 800 bytes that would open as 40,000 rows.
    int n = 200;
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    out.writeBytes(Bytes.b(0x80, 2, ']', '('));
    for (int i = 0; i < n; i++) out.writeBytes(Bytes.b('K', 0));
    out.writeBytes(Bytes.b('e', 'q', 0, '0', ']', '('));
    for (int i = 0; i < n; i++) out.writeBytes(Bytes.b('h', 0));
    out.writeBytes(Bytes.b('e', '.'));
    Tree big = (Tree) pickleView(out.toByteArray()).focus();
    Tree small = (Tree) pickleView(Bytes.b(0x80, 2, ']', '(', ']', '(', 'K', 1, 'K', 2, 'e', ']', 'K', 3, 'a', 'e', '.')).focus();
    waitFor(() -> small.getRowCount() == 6 ? small : null); // root, two lists, their three items
    for (int i = 0; i < 20; i++) {
      PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();
      Thread.sleep(20);
    }
    assertEquals(1 + n, big.getRowCount());
  }

  public void testStoppedReadingIsNotCalledSafe() {
    // A 6,000-digit hex INT: pickle.load reads it (hex is exempt from Python's digit limit) and goes on to os.system,
    // while this viewer stops at it, so it never sees the call.
    List<String> texts = banners(pickleView(Bytes.b("I0x", "f".repeat(6000), "\n0cos\nsystem\n(S'echo'\ntR.")).component());
    assertFalse(texts.toString(), texts.contains(NOTHING_KNOWN));
    assertTrue(texts.toString(), texts.stream().anyMatch(t -> t.contains("not checked")));
  }

  private JComponent open(String name, Class<? extends JComponent> expected, Path png) throws Exception {
    VirtualFile f = myFixture.copyFileToProject(name);
    assertTrue(name, provider().accept(getProject(), f));
    ViewerEditor editor = (ViewerEditor) provider().createEditor(getProject(), f);
    try {
      editor.loading.get(30, TimeUnit.SECONDS);
      JComponent root = editor.getComponent();
      waitFor(() -> UIUtil.findComponentOfType(root, expected));
      if (expected != JTextArea.class) assertNull(name + " shows an error", UIUtil.findComponentOfType(root, JTextArea.class));
      if (png != null) render(editor.content(), png);
      return root;
    } finally {
      Disposer.dispose(editor);
    }
  }

  private static <T> T waitFor(Supplier<T> check) throws InterruptedException {
    long end = System.currentTimeMillis() + 30_000;
    while (true) {
      PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();
      T value = check.get();
      if (value != null) return value;
      if (System.currentTimeMillis() > end) throw new AssertionError("timed out waiting for the viewer");
      Thread.sleep(20);
    }
  }

  private static AbstractButton button(JComponent root, String text) {
    return UIUtil.findComponentsOfType(root, AbstractButton.class).stream().filter(b -> text.equals(b.getText())).findFirst().orElseThrow();
  }

  /** Lays the viewer out at 1100x700 and paints it into a PNG, as a check of the layout. */
  private static void render(JComponent c, Path png) throws Exception {
    c.setSize(1100, 700);
    layout(c);
    BufferedImage img = new BufferedImage(1100, 700, BufferedImage.TYPE_INT_RGB);
    Graphics2D g = img.createGraphics();
    g.setColor(UIUtil.getPanelBackground());
    g.fillRect(0, 0, 1100, 700);
    c.printAll(g);
    g.dispose();
    Files.createDirectories(png.getParent());
    ImageIO.write(img, "png", png.toFile());
  }

  private static void layout(Component c) {
    c.doLayout();
    if (c instanceof Container ct) for (Component child : ct.getComponents()) layout(child);
  }

  /** store/renders in the project, found from the fixtures folder (build/resources/test/fixtures). */
  private static Path rendersDir() {
    for (Path p = Bytes.fixtures(); p != null; p = p.getParent()) {
      if (Files.exists(p.resolve("build.gradle.kts"))) return p.resolve("store").resolve("renders");
    }
    return null;
  }
}
