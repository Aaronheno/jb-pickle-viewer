package io.github.aaronheno.pickleviewer.core;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** An .npz archive: a zip of .npy members, listed from the central directory and read on demand. */
public final class Npz implements Closeable {
  /** One member; {@code header} is null and {@code problem} says why when it is not a readable .npy. */
  public record Member(String name, ZipEntry entry, Npy.Header header, String problem) {
    @Override public String toString() { return name; }
  }

  // shortcut: lists at most 10,000 members, page the list if archives with more arrays turn up.
  static final int MAX_MEMBERS = 10_000;
  // Headers past 4 MB in total are read only when their member is selected: a parsed header takes ~14x its size.
  static final long HEADER_BUDGET = 4 << 20;
  /** The {@link Member#problem} of members whose header waits for {@link #header}. */
  public static final String NOT_READ = "not read yet: the arrays before it already have 4 MB of headers";

  private final ZipFile zip;
  public final List<Member> members;
  public final boolean membersCut;

  public Npz(Path path) throws IOException {
    try {
      zip = new ZipFile(path.toFile());
    } catch (IOException e) {
      throw new IOException("Not a readable .npz (zip) archive: " + e.getMessage(), e);
    }
    List<Member> list = new ArrayList<>();
    boolean cut = false;
    long budget = HEADER_BUDGET;
    for (Enumeration<? extends ZipEntry> en = zip.entries(); en.hasMoreElements(); ) {
      ZipEntry e = en.nextElement();
      if (e.isDirectory()) continue;
      if (list.size() >= MAX_MEMBERS || Thread.currentThread().isInterrupted()) { cut = true; break; }
      String name = e.getName().endsWith(".npy") ? e.getName().substring(0, e.getName().length() - 4) : e.getName();
      if (budget <= 0) {
        list.add(new Member(name, e, null, NOT_READ));
        continue;
      }
      try (InputStream in = zip.getInputStream(e)) {
        Npy.Header h = Npy.readHeader(in);
        budget -= h.dataOffset();
        list.add(new Member(name, e, h, null));
      } catch (IOException | RuntimeException ex) {
        list.add(new Member(name, e, null, ex.getMessage()));
      }
    }
    members = Collections.unmodifiableList(list);
    membersCut = cut;
  }

  public Npy.Opener opener(Member m) { return () -> zip.getInputStream(m.entry()); }

  /** The member's header, read now when the listing skipped it. */
  public Npy.Header header(Member m) throws IOException {
    if (m.header() != null) return m.header();
    try (InputStream in = zip.getInputStream(m.entry())) {
      return Npy.readHeader(in);
    }
  }

  @Override public void close() throws IOException { zip.close(); }
}
