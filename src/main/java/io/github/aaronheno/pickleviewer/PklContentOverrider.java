package io.github.aaronheno.pickleviewer;

import com.intellij.openapi.fileTypes.FileType;
import com.intellij.openapi.fileTypes.FileTypeManager;
import com.intellij.openapi.fileTypes.PlainTextFileType;
import com.intellij.openapi.fileTypes.impl.FileTypeOverrider;
import com.intellij.openapi.vfs.VirtualFile;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * {@code .pkl} is also Apple's Pkl configuration language, which is text. The content decides: pickles get the pickle
 * type whoever owns the extension, and text files go to the Pkl plugin's type (or plain text) when this plugin owns it.
 */
final class PklContentOverrider implements FileTypeOverrider {
  @Override
  public @Nullable FileType getOverriddenFileType(@NotNull VirtualFile file) {
    if (file.isDirectory() || !"pkl".equalsIgnoreCase(file.getExtension())) return null;
    FileTypeManager manager = FileTypeManager.getInstance();
    FileType byName = manager.getFileTypeByFileName(file.getNameSequence());
    if (ViewerEditorProvider.isPickle(file)) return byName == ViewerFileType.PICKLE ? null : ViewerFileType.PICKLE;
    if (byName != ViewerFileType.PICKLE) return null;
    // shortcut: finds Apple's plugin by the file type name "Pkl"; if that plugin names it differently, text .pkl files open as plain text.
    FileType pkl = manager.findFileTypeByName("Pkl");
    return pkl != null && pkl != ViewerFileType.PICKLE ? pkl : PlainTextFileType.INSTANCE;
  }
}
