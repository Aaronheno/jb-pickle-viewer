package io.github.aaronheno.pickleviewer;

import com.intellij.openapi.fileEditor.FileEditor;
import com.intellij.openapi.fileEditor.FileEditorPolicy;
import com.intellij.openapi.fileEditor.FileEditorProvider;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Key;
import com.intellij.openapi.vfs.VirtualFile;
import io.github.aaronheno.pickleviewer.core.Formats;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;
import java.util.Set;

/** Opens pickle, joblib, .npy and .npz files in the read-only viewer instead of the text editor. */
public final class ViewerEditorProvider implements FileEditorProvider, DumbAware {
  static final Set<String> EXTENSIONS = Set.of("pkl", "pickle", "joblib", "npy", "npz");
  private static final Key<long[]> SNIFFED = Key.create("pickleviewer.sniffed");

  @Override
  public boolean accept(@NotNull Project project, @NotNull VirtualFile file) {
    if (file.isDirectory()) return false;
    String ext = file.getExtension() == null ? "" : file.getExtension().toLowerCase(Locale.ROOT);
    if (!EXTENSIONS.contains(ext)) return file.getFileType() instanceof ViewerFileType;
    // .pkl is shared with Apple's Pkl text format: take it over only when the content is a pickle.
    return !ext.equals("pkl") || isPickle(file);
  }

  @Override public boolean acceptRequiresReadAction() { return false; }

  @Override
  public @NotNull FileEditor createEditor(@NotNull Project project, @NotNull VirtualFile file) {
    return new ViewerEditor(file);
  }

  @Override public @NotNull String getEditorTypeId() { return "pickle-numpy-viewer"; }

  @Override public @NotNull FileEditorPolicy getPolicy() { return FileEditorPolicy.HIDE_DEFAULT_EDITOR; }

  /** Whether the file's bytes are a pickle (or a compressed one). Reads at most the first 4 KB and the last byte; cached per file version. */
  static boolean isPickle(VirtualFile file) {
    long stamp = file.getModificationStamp(), length = file.getLength();
    long[] cached = file.getUserData(SNIFFED);
    if (cached != null && cached[0] == stamp && cached[1] == length) return cached[2] == 1;
    boolean pickle;
    try (InputStream in = file.getInputStream()) {
      byte[] head = in.readNBytes(Formats.HEAD);
      int last = -1;
      if (length <= head.length) {
        if (head.length > 0) last = head[head.length - 1] & 0xff;
      } else {
        in.skipNBytes(length - 1 - head.length);
        last = in.read();
      }
      pickle = Formats.isPickle(Formats.sniff(head, length, last));
    } catch (IOException | RuntimeException e) {
      pickle = false;
    }
    file.putUserData(SNIFFED, new long[]{stamp, length, pickle ? 1 : 0});
    return pickle;
  }
}
