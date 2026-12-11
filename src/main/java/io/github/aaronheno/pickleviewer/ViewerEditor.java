package io.github.aaronheno.pickleviewer;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.diagnostic.ControlFlowException;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.fileEditor.FileEditor;
import com.intellij.openapi.fileEditor.FileEditorState;
import com.intellij.openapi.util.UserDataHolderBase;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.ui.components.JBLoadingPanel;
import io.github.aaronheno.pickleviewer.core.Formats;
import org.jetbrains.annotations.NotNull;

import javax.swing.JComponent;
import java.awt.BorderLayout;
import java.beans.PropertyChangeListener;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.function.Consumer;

/** Read-only editor: reads the file on a pooled thread, shows a loading state, then the viewer or a readable error. */
final class ViewerEditor extends UserDataHolderBase implements FileEditor {
  private static final Logger LOG = Logger.getInstance(ViewerEditor.class);

  private final VirtualFile file;
  private final JBLoadingPanel panel;
  private final List<Closeable> resources = new ArrayList<>();
  private final List<Future<?>> tasks = new ArrayList<>();
  private volatile boolean disposed;
  private JComponent focus;
  /** Completes when the file has been read; the view is then put on screen by a UI-thread event. Tests wait on it. */
  final Future<?> loading;

  ViewerEditor(VirtualFile file) {
    this.file = file;
    panel = new JBLoadingPanel(new BorderLayout(), this);
    panel.setLoadingText("Reading " + file.getName() + "…");
    panel.startLoading();
    loading = background(() -> Views.prepare(Formats.open(localPath())), prepared -> {
      register(prepared.content());
      show(Views.build(prepared, this));
    }, error -> show(Views.error(error)));
  }

  /** Runs {@code work} on a pooled thread, then {@code done} or {@code failed} on the UI thread unless the editor is gone. */
  <T> Future<?> background(Callable<T> work, Consumer<T> done, Consumer<String> failed) {
    Future<?> f = ApplicationManager.getApplication().executeOnPooledThread(() -> {
      T result = null;
      String error = null;
      try {
        result = work.call();
      } catch (Throwable t) {
        if (t instanceof ControlFlowException) return;
        if (!(t instanceof IOException)) LOG.warn("Could not read " + file.getPath(), t);
        error = t instanceof IOException && t.getMessage() != null ? t.getMessage() : "Could not read this file: " + t;
      }
      T r = result;
      String e = error;
      if (disposed) {
        closeQuietly(r);
        return;
      }
      ApplicationManager.getApplication().invokeLater(() -> {
        if (disposed) closeQuietly(r);
        else if (e != null) failed.accept(e);
        else done.accept(r);
      }, ModalityState.any());
    });
    synchronized (tasks) {
      tasks.add(f);
    }
    return f;
  }

  /** Closes {@code c} when the editor is disposed. */
  void register(Closeable c) {
    synchronized (resources) {
      resources.add(c);
    }
  }

  private void show(Views.Shown shown) {
    panel.add(shown.component(), BorderLayout.CENTER);
    focus = shown.focus();
    panel.stopLoading();
    panel.revalidate();
    panel.repaint();
  }

  private Path localPath() throws IOException {
    if (file.isInLocalFileSystem()) {
      try {
        return file.toNioPath();
      } catch (UnsupportedOperationException ignored) {
        // In-memory file systems count as local but have no path.
      }
    }
    // Archives, remote and in-memory file systems: copy to a temporary file so .npy/.npz pages can be read at any offset.
    // shortcut: the copy is the whole file, stream from the VirtualFile instead if huge files on remote file systems matter.
    Path tmp = Files.createTempFile("pickle-viewer-", "." + file.getExtension());
    register(() -> Files.deleteIfExists(tmp));
    try (InputStream in = file.getInputStream()) {
      Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
    }
    return tmp;
  }

  private static void closeQuietly(Object o) {
    if (o instanceof Views.Prepared p) o = p.content();
    if (o instanceof Closeable c) {
      try {
        c.close();
      } catch (IOException ignored) {
      }
    }
  }

  @Override public @NotNull JComponent getComponent() { return panel; }

  /** The viewer without the loading layer around it. */
  JComponent content() { return panel.getContentPanel(); }

  @Override public JComponent getPreferredFocusedComponent() { return focus != null ? focus : panel; }

  @Override public @NotNull String getName() { return "Viewer"; }

  @Override public void setState(@NotNull FileEditorState state) {}

  @Override public boolean isModified() { return false; }

  @Override public boolean isValid() { return file.isValid(); }

  @Override public void addPropertyChangeListener(@NotNull PropertyChangeListener listener) {}

  @Override public void removePropertyChangeListener(@NotNull PropertyChangeListener listener) {}

  @Override public VirtualFile getFile() { return file; }

  @Override
  public void dispose() {
    disposed = true;
    synchronized (tasks) {
      for (Future<?> f : tasks) f.cancel(true);
    }
    List<Closeable> toClose;
    synchronized (resources) {
      toClose = new ArrayList<>(resources);
      resources.clear();
    }
    // The temporary copy was registered first, so close in reverse order.
    for (int i = toClose.size() - 1; i >= 0; i--) closeQuietly(toClose.get(i));
  }
}
