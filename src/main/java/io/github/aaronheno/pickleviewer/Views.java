package io.github.aaronheno.pickleviewer;

import com.intellij.icons.AllIcons;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.util.text.StringUtil;
import com.intellij.ui.ColoredListCellRenderer;
import com.intellij.ui.ColoredTreeCellRenderer;
import com.intellij.ui.EditorNotificationPanel;
import com.intellij.ui.JBSplitter;
import com.intellij.ui.ScrollPaneFactory;
import com.intellij.ui.SimpleTextAttributes;
import com.intellij.ui.TitledSeparator;
import com.intellij.ui.TreeSpeedSearch;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBList;
import com.intellij.ui.components.JBLoadingPanel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.components.JBTextArea;
import com.intellij.ui.components.JBTextField;
import com.intellij.ui.components.panels.VerticalLayout;
import com.intellij.ui.table.JBTable;
import com.intellij.ui.treeStructure.Tree;
import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.UIUtil;
import com.intellij.util.ui.tree.TreeUtil;
import io.github.aaronheno.pickleviewer.core.Formats;
import io.github.aaronheno.pickleviewer.core.Npy;
import io.github.aaronheno.pickleviewer.core.Npz;
import io.github.aaronheno.pickleviewer.core.PNode;
import io.github.aaronheno.pickleviewer.core.PNode.Global;
import io.github.aaronheno.pickleviewer.core.PickleParser;
import io.github.aaronheno.pickleviewer.core.Safety;
import org.jetbrains.annotations.NotNull;

import javax.swing.Icon;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.JTree;
import javax.swing.SwingConstants;
import javax.swing.event.TreeModelListener;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.tree.TreeModel;
import javax.swing.tree.TreePath;
import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** The Swing side: builds the pickle tree, the array table and the archive list from what the core read. */
final class Views {
  private Views() {}

  static final int PAGE = 500;
  // shortcut: the table shows the first 100 columns of wide arrays, add horizontal paging if users need the rest.
  static final int MAX_COLS = 100;
  // shortcut: min/max/mean only for arrays up to 10 million values (one pass over at most 80 MB), compute larger ones on request if asked for.
  static final long MAX_STATS = 10_000_000;

  /** What the background thread read: the content, plus statistics and the first page for arrays. */
  record Prepared(Formats.Content content, Npy.Stats stats, String[][] firstPage) {}

  record Shown(JComponent component, JComponent focus) {}

  /** Background part: everything that touches the file. */
  static Prepared prepare(Formats.Content c) throws IOException {
    try {
      if (c instanceof Formats.ArrayContent a) {
        Npy.Data d = a.data();
        String[][] page = d.page(0, d.rowsPerPage(PAGE, MAX_COLS), MAX_COLS);
        return new Prepared(c, d.stats(MAX_STATS), page);
      }
      return new Prepared(c, null, null);
    } catch (IOException | RuntimeException e) {
      c.close();
      throw e;
    }
  }

  /** UI part. */
  static Shown build(Prepared p, ViewerEditor host) {
    return switch (p.content()) {
      case Formats.PickleContent pc -> pickle(pc);
      case Formats.ArrayContent ac -> array(ac.data(), p.stats(), p.firstPage(), host);
      case Formats.ArchiveContent ar -> archive(ar.npz(), host);
    };
  }

  static Shown error(String message) {
    JPanel p = new JPanel(new BorderLayout());
    p.add(banner(EditorNotificationPanel.Status.Error, "This file cannot be shown"), BorderLayout.NORTH);
    JBTextArea text = new JBTextArea(message);
    text.setEditable(false);
    text.setLineWrap(true);
    text.setWrapStyleWord(true);
    text.setOpaque(false);
    text.setBorder(JBUI.Borders.empty(12));
    p.add(text, BorderLayout.CENTER);
    return new Shown(p, text);
  }

  private static EditorNotificationPanel banner(EditorNotificationPanel.Status status, String text) {
    EditorNotificationPanel b = new EditorNotificationPanel(status);
    b.setText(text);
    return b;
  }

  private static JBLabel hint(String text) {
    JBLabel l = new JBLabel(text);
    l.setForeground(UIUtil.getContextHelpForeground());
    l.setBorder(JBUI.Borders.empty(2, 10));
    return l;
  }

  // ----- pickles

  /** The first three names, and how many more. */
  private static String names(List<Global> list) {
    return list.stream().limit(3).map(Global::toString).collect(Collectors.joining(", "))
        + (list.size() > 3 ? " and " + (list.size() - 3) + " more" : "");
  }

  static Shown pickle(Formats.PickleContent pc) {
    PickleParser.Result r = pc.result(), plain = pc.plain();
    // Names only pickle.load reaches: it reads the bytes after joblib arrays as opcodes.
    Set<Global> hidden = plain == null ? Set.of()
        : plain.globals.stream().filter(g -> !r.globals.contains(g)).collect(Collectors.toCollection(LinkedHashSet::new));
    List<Global> globals = new ArrayList<>(r.globals);
    globals.addAll(hidden);
    Map<Global, String> reasons = new HashMap<>(r.reasons); // worked out while reading, not here on the UI thread
    if (plain != null) reasons.putAll(plain.reasons);
    globals.sort(Comparator.comparing(g -> !reasons.containsKey(g))); // risky first, otherwise in order of appearance
    List<Global> risky = globals.stream().filter(g -> reasons.containsKey(g) && !hidden.contains(g)).toList();
    List<Global> hiddenRisky = globals.stream().filter(g -> reasons.containsKey(g) && hidden.contains(g)).toList();
    boolean unchecked = plain != null && (plain.viewerLimit || plain.globalsCut);

    JPanel top = new JPanel(new VerticalLayout(0));
    if (pc.origin() != null) top.add(banner(EditorNotificationPanel.Status.Info, pc.origin()));
    if (!risky.isEmpty()) {
      top.add(banner(EditorNotificationPanel.Status.Warning,
          "References names that can run code or reach the system when loaded: " + names(risky) + ". Load it only if you trust its source."));
    }
    if (!hiddenRisky.isEmpty()) {
      top.add(banner(EditorNotificationPanel.Status.Warning, "Read with pickle.load instead of joblib.load, this file would also reference "
          + "names that can run code or reach the system: " + names(hiddenRisky) + ". Load it only if you trust its source."));
    } else if (!hidden.isEmpty()) {
      top.add(banner(EditorNotificationPanel.Status.Info,
          "Read with pickle.load instead of joblib.load, this file would also reference " + names(List.copyOf(hidden)) + "."));
    }
    if (unchecked) {
      // Says where and why: in scikit-learn models with object arrays, pickle.load reads an array's own pickle in the file's
      // memo and takes a module name from an object, which only running the file can tell apart from a string.
      top.add(banner(EditorNotificationPanel.Status.Warning, "Read with pickle.load instead of joblib.load, this file was not fully "
          + "checked. " + (plain.viewerLimit ? plain.error + " " : "") + "Load it only if you trust its source."));
    }
    int extensionCodes = Math.max(r.extensionCodes, plain == null ? 0 : plain.extensionCodes);
    int computedCalls = Math.max(r.computedCalls, plain == null ? 0 : plain.computedCalls);
    Set<Global> cut = new LinkedHashSet<>(r.cutNames);
    if (plain != null) cut.addAll(plain.cutNames);
    int cutNames = cut.size();
    boolean warned = !risky.isEmpty() || !hiddenRisky.isEmpty() || unchecked || extensionCodes > 0 || computedCalls > 0 || r.globalsCut
        || cutNames > 0;
    if (!warned && r.error != null) {
      // pickle.load may read on where this viewer stopped, so nothing can be said about the rest.
      top.add(banner(EditorNotificationPanel.Status.Warning, String.format(
          "Reading stopped at byte %,d, so the names after it are not checked. Load it only if you trust its source.", r.bytesRead)));
    } else if (!warned) {
      top.add(banner(EditorNotificationPanel.Status.Info,
          "Found no reference the viewer knows to run code. That is not proof the file is safe to load."));
    }
    if (extensionCodes > 0) {
      top.add(banner(EditorNotificationPanel.Status.Warning, "Uses " + extensionCodes
          + " copyreg extension code(s), which name globals this viewer cannot see. Treat the file as untrusted."));
    }
    if (computedCalls > 0) {
      top.add(banner(EditorNotificationPanel.Status.Warning, "Calls " + computedCalls + " value(s) that are not named globals, such as "
          + "the result of another call: what they run is only known by loading the file. Treat the file as untrusted."));
    }
    if (cutNames > 0) {
      top.add(banner(EditorNotificationPanel.Status.Warning, "Names " + cutNames + " global(s) longer than this viewer keeps, so only "
          + "their start was checked. Treat the file as untrusted."));
    }
    if (r.globalsCut) {
      top.add(banner(EditorNotificationPanel.Status.Warning, "Names more than 100,000 different globals; not all are listed. Treat the file as untrusted."));
    }
    if (r.error != null) top.add(banner(EditorNotificationPanel.Status.Error, r.error));
    if (r.trailing != null) top.add(banner(EditorNotificationPanel.Status.Info, r.trailing));
    if (r.scanOnly) {
      top.add(banner(EditorNotificationPanel.Status.Info,
          "The file holds more objects than this viewer keeps; the tree shows the first ones. The globals list covers the whole file."));
    }

    StringBuilder facts = new StringBuilder(r.protocol >= 0 ? "Protocol " + r.protocol : "");
    facts.append(" · ").append(StringUtil.formatFileSize(pc.fileSize()));
    if (pc.compression() != null) {
      facts.append(" · ").append(pc.compression()).append("-compressed, ").append(StringUtil.formatFileSize(r.bytesRead)).append(" of pickle data");
    }
    if (r.pickles > 1) facts.append(" · ").append(r.pickles).append(" pickles one after another");
    facts.append(" · read without importing or running anything");
    JBLabel factsLabel = new JBLabel(facts.toString());
    factsLabel.setBorder(JBUI.Borders.empty(8, 10, 2, 10));
    top.add(factsLabel);

    top.add(new TitledSeparator("Globals this pickle references (" + globals.size() + ")"));
    if (globals.isEmpty()) {
      top.add(hint("None: the pickle holds plain Python data only (numbers, strings, bytes and containers)."));
    } else {
      top.add(hint("A reference means pickle.load() would import that name. It does not prove the file is malicious."));
      JBList<Global> list = new JBList<>(globals);
      list.setCellRenderer(new ColoredListCellRenderer<>() {
        @Override
        protected void customizeCellRenderer(@NotNull JList<? extends Global> l, Global g, int index, boolean selected, boolean focus) {
          String reason = reasons.get(g);
          setIcon(reason != null ? AllIcons.General.Warning : AllIcons.Nodes.Class);
          append(g.toString(), reason != null ? SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES : SimpleTextAttributes.REGULAR_ATTRIBUTES);
          if (reason != null) append("   " + reason, SimpleTextAttributes.GRAYED_ATTRIBUTES);
          if (hidden.contains(g)) append("   only when read with pickle.load", SimpleTextAttributes.GRAYED_ATTRIBUTES);
        }
      });
      list.setVisibleRowCount(Math.min(6, globals.size()));
      JBScrollPane pane = new JBScrollPane(list);
      pane.setBorder(JBUI.Borders.empty(2, 10, 6, 10));
      top.add(pane);
    }
    top.add(new TitledSeparator("Contents"));

    Tree tree = new Tree(new PickleTreeModel(r.root));
    tree.setCellRenderer(new NodeRenderer());
    tree.setRootVisible(true);
    // The second level only while it stays small: through the memo, a few bytes can list one big container many times.
    long secondLevel = 0;
    for (int i = 0; i < r.root.childCount(); i++) secondLevel += r.root.children.get(i).value().childCount();
    TreeUtil.expand(tree, secondLevel <= 1000 ? 2 : 1);
    TreeSpeedSearch.installOn(tree, false, path -> path.getLastPathComponent() instanceof Row row ? row.text() : "");

    JPanel root = new JPanel(new BorderLayout());
    root.add(top, BorderLayout.NORTH);
    root.add(ScrollPaneFactory.createScrollPane(tree, true), BorderLayout.CENTER);
    return new Shown(root, tree);
  }

  /** A tree row: the key it is stored under, and the value. Records compare by key and node identity, as JTree needs. */
  record Row(String key, PNode node) {
    String text() { return (key == null ? "" : key + ": ") + node.label(); }
  }

  /** A lazy model straight over the nodes, so shared and self-referencing values cost nothing until expanded. */
  static final class PickleTreeModel implements TreeModel {
    private final Row root;

    PickleTreeModel(PNode root) { this.root = new Row(null, root); }

    @Override public Object getRoot() { return root; }

    @Override public Object getChild(Object parent, int index) {
      PNode.Entry e = ((Row) parent).node().children.get(index);
      return new Row(e.key(), e.value());
    }

    @Override public int getChildCount(Object parent) { return ((Row) parent).node().childCount(); }

    @Override public boolean isLeaf(Object node) { return getChildCount(node) == 0; }

    @Override public void valueForPathChanged(TreePath path, Object newValue) {}

    @Override public int getIndexOfChild(Object parent, Object child) {
      for (int i = 0; i < getChildCount(parent); i++) if (getChild(parent, i).equals(child)) return i;
      return -1;
    }

    @Override public void addTreeModelListener(TreeModelListener l) {}

    @Override public void removeTreeModelListener(TreeModelListener l) {}
  }

  private static final class NodeRenderer extends ColoredTreeCellRenderer {
    @Override
    public void customizeCellRenderer(@NotNull JTree tree, Object value, boolean selected, boolean expanded, boolean leaf, int row, boolean hasFocus) {
      if (!(value instanceof Row r)) return;
      PNode n = r.node();
      String reason = n.value instanceof Global g ? Safety.reason(g) : null;
      setIcon(reason != null ? AllIcons.General.Warning : icon(n));
      if (r.key() != null) append(r.key() + ": ", SimpleTextAttributes.GRAYED_ATTRIBUTES);
      boolean strong = n.kind == PNode.Kind.OBJECT || n.kind == PNode.Kind.ARRAY;
      append(n.label(), strong ? SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES : SimpleTextAttributes.REGULAR_ATTRIBUTES);
      String detail = n.detail();
      if (reason != null) detail = (detail == null ? "" : detail + " · ") + reason;
      if (detail != null) append("   " + detail, SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES);
    }

    private static Icon icon(PNode n) {
      return switch (n.kind) {
        case DICT -> AllIcons.Json.Object;
        case LIST, TUPLE, SET, FROZENSET -> AllIcons.Json.Array;
        case OBJECT, GLOBAL -> AllIcons.Nodes.Class;
        case ARRAY -> AllIcons.Nodes.DataTables;
        case TEXT -> null;
        default -> AllIcons.Debugger.Db_primitive;
      };
    }
  }

  // ----- arrays

  static Shown array(Npy.Data d, Npy.Stats stats, String[][] firstPage, ViewerEditor host) {
    Npy.Header h = d.header;
    JPanel top = new JPanel(new VerticalLayout(0));
    if (d.truncated()) {
      top.add(banner(EditorNotificationPanel.Status.Warning, String.format(
          "The file is shorter than its header says: %,d of %,d data bytes are present. Missing values show as empty cells.",
          d.available, h.dataBytes())));
    }
    JBLabel title = new JBLabel(h.dtype().name() + "   shape " + h.shapeText() + (h.fortran() ? "   Fortran order" : ""));
    title.setFont(JBUI.Fonts.label().biggerOn(2).asBold());
    title.setBorder(JBUI.Borders.empty(10, 10, 2, 10));
    top.add(title);
    top.add(hint(String.format(".npy format %d.%d · dtype %s · %s of data", h.major(), h.minor(), h.dtype().descr(),
        StringUtil.formatFileSize(h.dataBytes()))));
    String statsText = statsText(h, stats);
    if (statsText != null) top.add(hint(statsText));
    if (h.shape().length > 2) top.add(hint("More than two dimensions: rows are the first axis, the other axes are flattened into columns."));
    if (h.shape().length > 1 && h.cols() > MAX_COLS) top.add(hint(String.format("Showing the first %d of %,d columns.", MAX_COLS, h.cols())));
    long named = h.dtype().fields == null ? 0 : h.dtype().fields.stream().filter(f -> !f.name().isEmpty()).count();
    if (h.shape().length <= 1 && named > MAX_COLS) top.add(hint(String.format("Showing the first %d of %,d fields.", MAX_COLS, named)));

    PageModel model = new PageModel(d.columns(MAX_COLS), firstPage);
    JBTable table = new JBTable(model);
    table.setAutoResizeMode(model.getColumnCount() > 8 ? JTable.AUTO_RESIZE_OFF : JTable.AUTO_RESIZE_ALL_COLUMNS);
    for (int c = 0; c < model.getColumnCount(); c++) table.getColumnModel().getColumn(c).setPreferredWidth(JBUI.scale(c == 0 ? 70 : 110));
    table.getColumnModel().getColumn(0).setMaxWidth(JBUI.scale(120));
    if (h.dtype().isNumeric() || h.dtype().kind == 'c') {
      ((DefaultTableCellRenderer) table.getDefaultRenderer(Object.class)).setHorizontalAlignment(SwingConstants.RIGHT);
    }

    JPanel south = pager(d, model, host);
    JPanel root = new JPanel(new BorderLayout());
    root.add(top, BorderLayout.NORTH);
    JScrollPane scroll = ScrollPaneFactory.createScrollPane(table);
    scroll.setColumnHeaderView(table.getTableHeader()); // JTable does this itself once shown; doing it now also covers off-screen painting
    root.add(scroll, BorderLayout.CENTER);
    root.add(south, BorderLayout.SOUTH);
    return new Shown(root, table);
  }

  private static String statsText(Npy.Header h, Npy.Stats s) {
    if (s != null && s.nan() == s.count()) return String.format("All %,d values are NaN.", s.count());
    if (s != null) {
      boolean integral = h.dtype().kind != 'f';
      String text = "min " + number(s.min(), integral) + " · max " + number(s.max(), integral) + " · mean " + number(s.mean(), false);
      return s.nan() > 0 ? text + String.format(" · %,d NaN", s.nan()) : text;
    }
    if (h.dtype().isNumeric() && h.count() > MAX_STATS) return String.format("Statistics are computed for arrays of up to %,d values.", MAX_STATS);
    return null;
  }

  private static String number(double v, boolean integral) {
    if (integral && !Double.isNaN(v) && !Double.isInfinite(v)) return String.valueOf((long) v);
    return Double.isNaN(v) || Double.isInfinite(v) ? PNode.pyFloat(v) : PNode.pyFloat(Double.parseDouble(String.format("%.6g", v)));
  }

  private static JPanel pager(Npy.Data d, PageModel model, ViewerEditor host) {
    long rows = d.header.rows();
    int per = d.rowsPerPage(PAGE, MAX_COLS);
    JBLabel where = new JBLabel();
    Runnable describe = () -> where.setText(rows == 0 ? "No rows"
        : String.format("Rows %,d–%,d of %,d", model.first, model.first + model.rows.length - 1, rows));
    describe.run();
    JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT, JBUI.scale(6), JBUI.scale(4)));
    if (rows > per) {
      java.util.function.LongConsumer go = start -> {
        long s = Math.max(0, Math.min(start, (rows - 1) / per * per));
        host.background(() -> d.page(s, per, MAX_COLS), page -> {
          model.show(s, page);
          describe.run();
        }, where::setText);
      };
      JButton first = new JButton("First"), prev = new JButton("Previous"), next = new JButton("Next"), last = new JButton("Last");
      first.addActionListener(e -> go.accept(0));
      prev.addActionListener(e -> go.accept(model.first - per));
      next.addActionListener(e -> go.accept(model.first + per));
      last.addActionListener(e -> go.accept(rows - 1));
      JBTextField row = new JBTextField(10);
      row.getEmptyText().setText("Go to row");
      row.addActionListener(e -> {
        try {
          long target = Long.parseLong(row.getText().trim().replace(",", ""));
          go.accept(target / per * per);
        } catch (NumberFormatException ex) {
          where.setText("Type a row number");
        }
      });
      bar.add(first);
      bar.add(prev);
      bar.add(next);
      bar.add(last);
      bar.add(row);
    }
    bar.add(where);
    return bar;
  }

  static final class PageModel extends AbstractTableModel {
    private final List<String> columns;
    long first;
    String[][] rows;

    PageModel(List<String> columns, String[][] rows) {
      this.columns = columns;
      this.rows = rows;
    }

    void show(long first, String[][] rows) {
      this.first = first;
      this.rows = rows;
      fireTableDataChanged();
    }

    @Override public int getRowCount() { return rows.length; }

    @Override public int getColumnCount() { return columns.size() + 1; }

    @Override public String getColumnName(int c) { return c == 0 ? "#" : columns.get(c - 1); }

    @Override public Object getValueAt(int r, int c) {
      return c == 0 ? String.valueOf(first + r) : c - 1 < rows[r].length ? rows[r][c - 1] : "";
    }
  }

  // ----- archives

  static Shown archive(Npz npz, ViewerEditor host) {
    JBList<Npz.Member> list = new JBList<>(npz.members);
    list.setCellRenderer(new ColoredListCellRenderer<>() {
      @Override
      protected void customizeCellRenderer(@NotNull JList<? extends Npz.Member> l, Npz.Member m, int index, boolean selected, boolean focus) {
        setIcon(m.header() != null ? AllIcons.Nodes.DataTables : AllIcons.General.Error);
        append(m.name());
        append("   " + (m.header() != null ? m.header().dtype().name() + " " + m.header().shapeText()
            : Npz.NOT_READ.equals(m.problem()) ? "opens when selected" : "not an array"), SimpleTextAttributes.GRAYED_ATTRIBUTES);
      }
    });
    JBLoadingPanel right = new JBLoadingPanel(new BorderLayout(), host);
    Closeable[] current = {null};
    int[] generation = {0};
    host.register(() -> {
      if (current[0] != null) current[0].close();
    });
    list.addListSelectionListener(e -> {
      Npz.Member m = list.getSelectedValue();
      if (e.getValueIsAdjusting() || m == null) return;
      int gen = ++generation[0];
      right.getContentPanel().removeAll();
      right.startLoading();
      Runnable shown = () -> {
        right.stopLoading();
        right.revalidate();
        right.repaint();
      };
      if (m.header() == null && !Npz.NOT_READ.equals(m.problem())) {
        right.add(error(m.name() + " is not a readable .npy array: " + m.problem()).component());
        shown.run();
        return;
      }
      host.background(() -> prepare(Formats.openArray(npz.header(m), npz.opener(m), m.entry().getSize())), p -> {
        if (gen != generation[0]) {
          closeQuietly(p.content());
          return;
        }
        Closeable previous = current[0]; // its page may still be loading, and close() waits for that: not on the UI thread
        ApplicationManager.getApplication().executeOnPooledThread(() -> closeQuietly(previous));
        current[0] = p.content();
        right.add(build(p, host).component());
        shown.run();
      }, err -> {
        if (gen != generation[0]) return;
        right.add(error(err).component());
        shown.run();
      });
    });

    JPanel left = new JPanel(new BorderLayout());
    left.add(hint(npz.members.size() + (npz.members.size() == 1 ? " array" : " arrays") + (npz.membersCut ? " (first 10,000 listed)" : "")),
        BorderLayout.NORTH);
    left.add(ScrollPaneFactory.createScrollPane(list, true), BorderLayout.CENTER);
    JBSplitter split = new JBSplitter(false, 0.25f);
    split.setFirstComponent(left);
    split.setSecondComponent(right);
    if (!npz.members.isEmpty()) list.setSelectedIndex(0);
    return new Shown(split, list);
  }

  private static void closeQuietly(Closeable c) {
    try {
      if (c != null) c.close();
    } catch (IOException ignored) {
    }
  }
}
