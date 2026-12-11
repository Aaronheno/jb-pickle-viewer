package io.github.aaronheno.pickleviewer;

import com.intellij.openapi.fileEditor.FileEditorProvider;
import com.intellij.openapi.fileEditor.ex.FileEditorProviderManager;
import com.intellij.openapi.fileTypes.FileType;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.testFramework.PlatformTestUtil;
import com.intellij.testFramework.VfsTestUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.intellij.ui.table.JBTable;
import com.intellij.ui.treeStructure.Tree;
import com.intellij.util.ui.UIUtil;
import io.github.aaronheno.pickleviewer.core.Bytes;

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
