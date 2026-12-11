package io.github.aaronheno.pickleviewer;

import com.intellij.openapi.fileTypes.FileType;
import com.intellij.openapi.util.IconLoader;
import org.jetbrains.annotations.NotNull;

import javax.swing.Icon;

/** The binary file types this plugin opens. Registered in plugin.xml through {@code fieldName}. */
public final class ViewerFileType implements FileType {
  private static final Icon ICON = IconLoader.getIcon("/icons/dataFile.svg", ViewerFileType.class);

  public static final ViewerFileType PICKLE = new ViewerFileType("Python Pickle", "Python pickle data (read-only viewer)", "pkl");
  public static final ViewerFileType JOBLIB = new ViewerFileType("Joblib", "joblib dump of Python objects (read-only viewer)", "joblib");
  public static final ViewerFileType NPY = new ViewerFileType("NumPy Array", "NumPy .npy array (read-only viewer)", "npy");
  public static final ViewerFileType NPZ = new ViewerFileType("NumPy Archive", "NumPy .npz archive of arrays (read-only viewer)", "npz");

  private final String name;
  private final String description;
  private final String extension;

  private ViewerFileType(String name, String description, String extension) {
    this.name = name;
    this.description = description;
    this.extension = extension;
  }

  @Override public @NotNull String getName() { return name; }

  @Override public @NotNull String getDescription() { return description; }

  @Override public @NotNull String getDefaultExtension() { return extension; }

  @Override public Icon getIcon() { return ICON; }

  @Override public boolean isBinary() { return true; }

  @Override public boolean isReadOnly() { return true; }
}
