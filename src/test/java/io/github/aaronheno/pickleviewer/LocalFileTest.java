package io.github.aaronheno.pickleviewer;

import com.intellij.openapi.fileEditor.FileEditorProvider;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.testFramework.PlatformTestUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.intellij.testFramework.fixtures.TempDirTestFixture;
import com.intellij.testFramework.fixtures.impl.TempDirTestFixtureImpl;
import com.intellij.ui.table.JBTable;
import com.intellij.ui.treeStructure.Tree;
import com.intellij.util.ui.UIUtil;
import io.github.aaronheno.pickleviewer.core.Bytes;

import javax.swing.JComponent;
import java.util.concurrent.TimeUnit;

/** The same checks on real files on disk, where the viewer reads the file directly and the .pkl overrider reads real bytes. */
public class LocalFileTest extends BasePlatformTestCase {
  @Override protected TempDirTestFixture createTempDirTestFixture() { return new TempDirTestFixtureImpl(); }

  @Override protected String getTestDataPath() { return Bytes.fixtures().toString(); }

  public void testRealFilesOnDisk() throws Exception {
    ViewerEditorProvider provider = FileEditorProvider.EP_FILE_EDITOR_PROVIDER.findExtensionOrFail(ViewerEditorProvider.class);
    VirtualFile pickle = myFixture.copyFileToProject("numpy_p4.pkl");
    VirtualFile text = myFixture.copyFileToProject("config.pkl");
    VirtualFile npy = myFixture.copyFileToProject("fortran.npy");
    assertTrue(pickle.isInLocalFileSystem());
    assertEquals(ViewerFileType.PICKLE, pickle.getFileType());
    assertNotSame(ViewerFileType.PICKLE, text.getFileType());
    assertFalse(provider.accept(getProject(), text));
    assertLoads(provider, pickle, Tree.class);
    JComponent table = assertLoads(provider, npy, JBTable.class);
    assertEquals("5", UIUtil.findComponentOfType(table, JBTable.class).getValueAt(1, 3));
  }

  private JComponent assertLoads(ViewerEditorProvider provider, VirtualFile f, Class<? extends JComponent> expected) throws Exception {
    assertTrue(provider.accept(getProject(), f));
    ViewerEditor editor = (ViewerEditor) provider.createEditor(getProject(), f);
    try {
      editor.loading.get(30, TimeUnit.SECONDS);
      long end = System.currentTimeMillis() + 30_000;
      while (UIUtil.findComponentOfType(editor.getComponent(), expected) == null) {
        assertTrue("timed out loading " + f.getName(), System.currentTimeMillis() < end);
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();
        Thread.sleep(20);
      }
      return editor.getComponent();
    } finally {
      Disposer.dispose(editor);
    }
  }
}
