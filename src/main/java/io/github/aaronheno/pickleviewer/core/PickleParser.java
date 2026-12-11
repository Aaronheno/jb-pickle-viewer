package io.github.aaronheno.pickleviewer.core;

import io.github.aaronheno.pickleviewer.core.PNode.Entry;
import io.github.aaronheno.pickleviewer.core.PNode.Global;
import io.github.aaronheno.pickleviewer.core.PNode.Kind;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Reads pickle opcode streams (protocols 0 to 5) into a tree of {@link PNode}s. This is a description, not an
 * unpickler: GLOBAL, REDUCE, BUILD and the other opcodes that would import or call something only create nodes that
 * name it. Nothing is imported, called or turned into a live object.
 */
public final class PickleParser {
  public static final class Limits {
    /** Past this many nodes the tree stops growing; the rest of the stream is still read for its globals. */
    public int maxNodes = 1_000_000;
    // shortcut: containers keep their first 10,000 items for display (the count is still exact), page them if users need more.
    public int maxChildren = 10_000;
    public int keepBytes = 64 * 1024;
    public long keepBytesTotal = 64L << 20;
    public int keepChars = 1_000;
    public int maxPickles = 100;
  }

  public static final class Result {
    public PNode root;
    public int protocol;
    public long bytesRead;
    /** Complete pickles read. Files written by several pickle.dump calls hold more than one. */
    public int pickles;
    /** Why reading stopped before the end, or null. */
    public String error;
    /** True when the error is that the data ended early. */
    public boolean truncated;
    /** Set when data after the last complete pickle could not be read as another pickle. */
    public String trailing;
    /** True when the node budget ran out: the tree is incomplete, but globals were still collected to the end. */
    public boolean scanOnly;
    public int outOfBandBuffers;
    /** Extension-registry codes: they name a global this viewer cannot see. */
    public int extensionCodes;
    public boolean globalsCut;
    public final Set<Global> globals = new LinkedHashSet<>();
    int nodes;
    long keptBytes;
    int scanAttached;
    long op0;
  }

  static final class BadPickle extends IOException {
    BadPickle(String message) { super(message); }
  }

  /** Counts bytes and refuses lengths that run past the known end of the input. */
  private static final class In {
    final InputStream in;
    final long limit;
    long pos;
    boolean cut;

    In(InputStream in, long limit) {
      this.in = in.markSupported() ? in : new BufferedInputStream(in, 1 << 16);
      this.limit = limit < 0 ? Long.MAX_VALUE : limit;
    }

    int u1() throws IOException {
      int b = in.read();
      if (b < 0) throw new EOFException();
      pos++;
      return b;
    }

    int peek() throws IOException {
      in.mark(1);
      int b = in.read();
      in.reset();
      return b;
    }

    long le(int n) throws IOException {
      long v = 0;
      for (int i = 0; i < n; i++) v |= (long) u1() << (8 * i);
      return v;
    }

    /** Reads a counted payload, keeping at most {@code keep} bytes and skipping the rest without holding it. */
    byte[] counted(long n, long keep) throws IOException {
      if (n < 0) throw new BadPickle("negative length " + n);
      if (n > limit - pos) throw new BadPickle(String.format("a length of %,d bytes runs past the end of the file", n));
      int k = (int) Math.max(0, Math.min(n, keep));
      byte[] b = in.readNBytes(k);
      pos += b.length;
      if (b.length < k) throw new EOFException();
      in.skipNBytes(n - k);
      pos += n - k;
      return b;
    }

    byte[] line(int keep) throws IOException {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      cut = false;
      for (int c; (c = u1()) != '\n'; ) {
        if (out.size() < keep) out.write(c);
        else cut = true;
      }
      return out.toByteArray();
    }
  }

  private static final Object MARK = new Object();
  private static final int MAX_LINE = 64 * 1024, SCAN_ATTACH = 200_000, SCAN_CHILDREN = 64, MAX_GLOBALS = 100_000;

  private final In in;
  private final Limits lim;
  private final Result r;
  private final ArrayList<Object> stack = new ArrayList<>();
  // shortcut: one memo entry per memoized object is kept even past the node budget (about 50 bytes each), spill to disk if pickles with tens of millions of objects matter.
  private final HashMap<Long, PNode> memo = new HashMap<>();
  private final PNode elided;
  private final int depth;

  private PickleParser(In in, Limits lim, Result r, int depth) {
    this.in = in;
    this.lim = lim;
    this.r = r;
    this.depth = depth;
    this.elided = PNode.text("(not kept: the file has more objects than this viewer keeps)");
  }

  public static Result parse(InputStream input, long length) { return parse(input, length, new Limits()); }

  /** Reads every pickle in the stream. Never throws for bad input: problems end up in {@link Result#error}. */
  public static Result parse(InputStream input, long length, Limits lim) {
    Result r = new Result();
    In in = new In(input, length);
    List<PNode> roots = new ArrayList<>();
    PickleParser vm = null;
    try {
      while (roots.size() < lim.maxPickles && (roots.isEmpty() || in.peek() >= 0)) {
        long start = in.pos;
        vm = new PickleParser(in, lim, r, 0);
        try {
          roots.add(vm.run());
          vm = null;
        } catch (IOException e) {
          if (roots.isEmpty() || e instanceof InterruptedIOException) throw e;
          vm = null;
          r.trailing = String.format("The data after byte %,d is not another pickle (%s), so it is not shown.", start,
              e instanceof EOFException ? "it ends early" : e.getMessage());
          break;
        }
      }
      if (roots.size() == lim.maxPickles && in.peek() >= 0) {
        r.trailing = String.format("Only the first %d pickles in this file are shown.", lim.maxPickles);
      }
    } catch (InterruptedIOException e) {
      r.error = "Reading was cancelled.";
    } catch (EOFException e) {
      r.truncated = true;
      r.error = String.format("The data ends at byte %,d before the pickle is complete; the file is probably truncated.", in.pos);
    } catch (BadPickle e) {
      r.error = String.format("Not a valid pickle: %s (opcode at byte %,d).", e.getMessage(), r.op0);
    } catch (IOException e) {
      r.error = "Could not read the file: " + e.getMessage();
    } catch (RuntimeException e) {
      r.error = String.format("Not a valid pickle: %s (opcode at byte %,d).", e, r.op0);
    }
    r.pickles = roots.size();
    if (vm != null) {
      PNode partial = PNode.text("incomplete pickle: the values read before the problem");
      int i = 0;
      for (Object o : vm.stack) if (o instanceof PNode n) partial.children().add(new Entry("stack[" + i++ + "]", n));
      roots.add(partial);
    }
    if (roots.size() == 1) {
      r.root = roots.get(0);
    } else {
      r.root = PNode.text(roots.size() + " pickles, stored one after another");
      for (int i = 0; i < roots.size(); i++) r.root.children().add(new Entry("pickle " + (i + 1), roots.get(i)));
    }
    r.bytesRead = in.pos;
    return r;
  }

  /** Runs one pickle up to its STOP opcode and returns the value it describes. */
  private PNode run() throws IOException {
    for (long n = 0; ; n++) {
      if ((n & 0xfff) == 0 && Thread.currentThread().isInterrupted()) throw new InterruptedIOException("cancelled");
      r.op0 = in.pos;
      int op = in.u1();
      if (op < 0x80 && "JKMGTUX)]}euhjqr1Qo".indexOf(op) >= 0) r.protocol = Math.max(r.protocol, 1);
      switch (op) {
        case 0x80 -> {
          int p = in.u1();
          if (p > 5) throw new BadPickle("unsupported pickle protocol " + p);
          r.protocol = Math.max(r.protocol, p);
        }
        case 0x95 -> in.le(8); // FRAME only groups opcodes; they are read as usual
        case '.' -> { return pop(); }
        case '(' -> stack.add(MARK);
        case '0' -> {
          if (!stack.isEmpty() && stack.get(stack.size() - 1) == MARK) stack.remove(stack.size() - 1);
          else pop();
        }
        case '1' -> popMark();
        case '2' -> push(top());
        case 'N' -> push(node(Kind.NONE, null));
        case 0x88 -> push(node(Kind.BOOL, true));
        case 0x89 -> push(node(Kind.BOOL, false));
        case 'I' -> {
          String s = ascii(strictLine()).trim();
          push(s.equals("01") ? node(Kind.BOOL, true) : s.equals("00") ? node(Kind.BOOL, false) : integer(s));
        }
        case 'J' -> push(node(Kind.INT, (long) (int) in.le(4)));
        case 'K' -> push(node(Kind.INT, (long) in.u1()));
        case 'M' -> push(node(Kind.INT, in.le(2)));
        case 'L' -> {
          String s = ascii(strictLine()).trim();
          push(integer(s.endsWith("L") ? s.substring(0, s.length() - 1) : s));
        }
        case 0x8a -> push(longLE(in.u1()));
        case 0x8b -> push(longLE((int) in.le(4)));
        case 'F' -> push(node(Kind.FLOAT, parseFloat(ascii(strictLine()))));
        case 'G' -> push(node(Kind.FLOAT, ByteBuffer.wrap(in.counted(8, 8)).getDouble()));
        case 'S' -> push(protocol0String());
        case 'T' -> push(str((int) in.le(4), StandardCharsets.ISO_8859_1));
        case 'U' -> push(str(in.u1(), StandardCharsets.ISO_8859_1));
        case 'V' -> {
          byte[] raw = in.line(lim.keepChars * 6);
          push(strNode(rawUnicodeEscape(raw), raw.length + (in.cut ? 1 : 0), in.cut));
        }
        case 'X' -> push(str(in.le(4), StandardCharsets.UTF_8));
        case 0x8c -> push(str(in.u1(), StandardCharsets.UTF_8));
        case 0x8d -> push(str(in.le(8), StandardCharsets.UTF_8));
        case 'B' -> push(bytes(in.le(4), Kind.BYTES));
        case 'C' -> push(bytes(in.u1(), Kind.BYTES));
        case 0x8e -> push(bytes(in.le(8), Kind.BYTES));
        case 0x96 -> push(bytes(in.le(8), Kind.BYTEARRAY));
        case 0x97 -> push(node(Kind.TEXT, "out-of-band buffer " + ++r.outOfBandBuffers
            + ": not available, the program that saved this pickle kept it outside the file"));
        case 0x98 -> top(); // READONLY_BUFFER only changes mutability
        case ')' -> push(node(Kind.TUPLE, null));
        case 't' -> push(container(Kind.TUPLE, popMark()));
        case 0x85 -> push(container(Kind.TUPLE, popN(1)));
        case 0x86 -> push(container(Kind.TUPLE, popN(2)));
        case 0x87 -> push(container(Kind.TUPLE, popN(3)));
        case ']' -> push(node(Kind.LIST, null));
        case 'l' -> push(container(Kind.LIST, popMark()));
        case 'a' -> {
          PNode v = pop();
          append(top(), v);
        }
        case 'e' -> {
          List<PNode> items = popMark();
          PNode list = top();
          for (PNode v : items) append(list, v);
        }
        case '}' -> push(node(Kind.DICT, null));
        case 'd' -> {
          List<PNode> items = popMark();
          PNode d = node(Kind.DICT, null);
          setItems(d, items);
          push(d);
        }
        case 's' -> {
          PNode v = pop();
          PNode k = pop();
          setItem(top(), k, v);
        }
        case 'u' -> {
          List<PNode> items = popMark();
          setItems(top(), items);
        }
        case 0x8f -> push(node(Kind.SET, null));
        case 0x90 -> {
          List<PNode> items = popMark();
          PNode set = top();
          for (PNode v : items) member(set, v);
        }
        case 0x91 -> {
          PNode f = node(Kind.FROZENSET, null);
          for (PNode v : popMark()) member(f, v);
          push(f);
        }
        case 'c' -> push(global(utf8(strictLine()), utf8(strictLine())));
        case 0x93 -> {
          PNode name = pop();
          PNode module = pop();
          if (module.str() == null || name.str() == null) throw new BadPickle("STACK_GLOBAL needs a module name and a name, both strings");
          push(global(module.str(), name.str()));
        }
        case 'R', 0x81 -> {
          PNode args = pop();
          PNode fn = pop();
          push(call(fn, args));
        }
        case 0x92 -> {
          PNode kwargs = pop();
          PNode args = pop();
          PNode cls = pop();
          PNode obj = call(cls, args);
          if (kwargs.size > 0) add(obj, "kwargs", kwargs);
          push(obj);
        }
        case 'i' -> {
          PNode g = global(utf8(strictLine()), utf8(strictLine()));
          push(call(g, container(Kind.TUPLE, popMark())));
        }
        case 'o' -> {
          List<PNode> items = popMark();
          if (items.isEmpty()) throw new BadPickle("OBJ needs a class");
          push(call(items.get(0), container(Kind.TUPLE, items.subList(1, items.size()))));
        }
        case 'b' -> build();
        case 'P' -> {
          byte[] id = in.line(lim.keepChars);
          push(node(Kind.TEXT, "persistent id " + PNode.repr(ascii(id), 200) + ": resolved by the program that saved the file"));
        }
        case 'Q' -> {
          PNode id = pop();
          PNode ref = node(Kind.TEXT, "persistent reference: resolved by the program that saved the file");
          add(ref, "id", id);
          push(ref);
        }
        case 0x82 -> push(extension(in.u1()));
        case 0x83 -> push(extension(in.le(2)));
        case 0x84 -> push(extension((int) in.le(4)));
        case 'g' -> push(get(memoKey(strictLine())));
        case 'h' -> push(get(in.u1()));
        case 'j' -> push(get(in.le(4)));
        case 'p' -> put(memoKey(strictLine()));
        case 'q' -> put(in.u1());
        case 'r' -> put(in.le(4));
        case 0x94 -> put(memo.size());
        default -> throw new BadPickle(String.format("unknown opcode 0x%02x", op));
      }
    }
  }

  // ----- stack and memo

  private void push(PNode n) { stack.add(n); }

  private PNode top() throws BadPickle {
    if (stack.isEmpty() || stack.get(stack.size() - 1) == MARK) throw new BadPickle("stack underflow");
    return (PNode) stack.get(stack.size() - 1);
  }

  private PNode pop() throws BadPickle {
    PNode n = top();
    stack.remove(stack.size() - 1);
    return n;
  }

  private List<PNode> popN(int n) throws BadPickle {
    PNode[] out = new PNode[n];
    for (int i = n - 1; i >= 0; i--) out[i] = pop();
    return List.of(out);
  }

  private List<PNode> popMark() throws BadPickle {
    int m = stack.lastIndexOf(MARK);
    if (m < 0) throw new BadPickle("MARK missing");
    List<PNode> items = new ArrayList<>(stack.size() - m - 1);
    for (int i = m + 1; i < stack.size(); i++) items.add((PNode) stack.get(i));
    stack.subList(m, stack.size()).clear();
    return items;
  }

  private PNode get(long key) throws BadPickle {
    PNode n = memo.get(key);
    if (n == null) throw new BadPickle("memo entry " + key + " is missing");
    return n;
  }

  private void put(long key) throws BadPickle {
    PNode v = top();
    // Past the node budget only what later opcodes may need is kept: names (for STACK_GLOBAL), classes and dtypes.
    boolean keep = !r.scanOnly || v.kind == Kind.STR || v.kind == Kind.GLOBAL || v.value instanceof DType;
    memo.put(key, keep ? v : elided);
  }

  private static long memoKey(byte[] line) throws BadPickle {
    try {
      return Long.parseLong(ascii(line).trim());
    } catch (NumberFormatException e) {
      throw new BadPickle("bad memo index");
    }
  }

  // ----- values

  private PNode node(Kind k, Object v) {
    if (++r.nodes > lim.maxNodes) r.scanOnly = true;
    PNode n = new PNode(k, v);
    n.scan = r.scanOnly;
    return n;
  }

  private void add(PNode parent, String key, PNode child) {
    List<Entry> c = parent.children();
    if (c.size() >= lim.maxChildren) return;
    // Past the node budget, only small new structures are kept (enough to read joblib array headers), within a reserve.
    if (r.scanOnly && (!parent.scan || c.size() >= SCAN_CHILDREN || ++r.scanAttached > SCAN_ATTACH)) return;
    c.add(new Entry(key, child));
  }

  private void append(PNode list, PNode v) {
    add(list, "[" + list.size + "]", v);
    list.size++;
  }

  private void setItem(PNode dict, PNode k, PNode v) {
    add(dict, k.inline(100), v);
    dict.size++;
  }

  private void setItems(PNode dict, List<PNode> items) throws BadPickle {
    if (items.size() % 2 != 0) throw new BadPickle("odd number of items for a dict");
    for (int i = 0; i < items.size(); i += 2) setItem(dict, items.get(i), items.get(i + 1));
  }

  private void member(PNode set, PNode v) {
    add(set, null, v);
    set.size++;
  }

  private PNode container(Kind kind, List<PNode> items) {
    PNode c = node(kind, null);
    for (PNode v : items) append(c, v);
    return c;
  }

  private PNode global(String module, String name) {
    Global g = new Global(module, name);
    if (r.globals.size() < MAX_GLOBALS) r.globals.add(g);
    else if (!r.globals.contains(g)) r.globalsCut = true;
    return node(Kind.GLOBAL, g);
  }

  private PNode extension(long code) {
    r.extensionCodes++;
    return node(Kind.TEXT, "extension code " + code + ": names a global through copyreg's registry, which this viewer cannot see");
  }

  private PNode call(PNode fn, PNode args) {
    PNode obj = node(Kind.OBJECT, null);
    String name = fn.kind == Kind.GLOBAL ? fn.value.toString() : null;
    obj.value = fn.kind == Kind.GLOBAL ? fn.value : null; // the callable, so the tree can flag risky calls
    obj.cls = name != null ? name : "(" + fn.label() + ")";
    if (name != null && name.matches("copy_?reg\\.(_reconstructor|__newobj__)") && args.childCount() > 0
        && args.children.get(0).value().kind == Kind.GLOBAL) {
      obj.cls = args.children.get(0).value().value.toString();
    }
    if (name == null) add(obj, "callable", fn);
    if (args.size > 0 || args.kind != Kind.TUPLE) add(obj, "args", args);
    try {
      Known.afterCall(obj, name, args);
    } catch (RuntimeException e) {
      obj.note = "could not be interpreted: " + e.getMessage();
    }
    return obj;
  }

  private void build() throws IOException {
    PNode state = pop();
    PNode obj = top();
    add(obj, "state", state);
    try {
      Known.afterBuild(obj, state);
    } catch (RuntimeException e) {
      obj.note = "could not be interpreted: " + e.getMessage();
    }
    if (Known.isJoblibWrapper(obj)) joblibArray(obj, state);
  }

  /** joblib writes each array's raw bytes right after the BUILD of its NumpyArrayWrapper, inside the pickle stream. */
  private void joblibArray(PNode wrapper, PNode state) throws IOException {
    DType dt = Known.dtypeOf(state.child("'dtype'"));
    long[] shape = Known.ints(state.child("'shape'"));
    if (dt == null || shape == null) {
      throw new BadPickle("a joblib array has a dtype or shape this viewer cannot read, so the array bytes after it cannot be skipped");
    }
    if (dt.kind == 'O') {
      // Object arrays are written as a separate pickle at this point.
      if (depth >= 8) throw new BadPickle("joblib object arrays nested too deeply");
      PNode inner = new PickleParser(in, lim, r, depth + 1).run();
      stack.set(stack.size() - 1, inner);
      return;
    }
    PNode align = state.child("'numpy_array_alignment_bytes'");
    if (align != null && align.kind == Kind.INT) in.counted(in.u1(), 0);
    long total;
    try {
      long count = 1;
      for (long d : shape) count = Math.multiplyExact(count, d);
      total = Math.multiplyExact(count, (long) dt.size);
    } catch (ArithmeticException e) {
      throw new BadPickle("a joblib array is too large to be real");
    }
    PNode order = state.child("'order'");
    Known.makeArray(wrapper, dt, shape, order != null && "F".equals(order.str()), bytes(total, Kind.BYTES));
  }

  private PNode str(long n, Charset cs) throws IOException {
    byte[] b = in.counted(n, (long) lim.keepChars * 4);
    return strNode(new String(b, cs), n, b.length < n);
  }

  private PNode strNode(String s, long size, boolean cut) {
    if (s.length() > lim.keepChars) {
      s = s.substring(0, lim.keepChars);
      cut = true;
    }
    PNode n = node(Kind.STR, s);
    n.size = size;
    n.cut = cut;
    return n;
  }

  private PNode bytes(long n, Kind kind) throws IOException {
    long keep = r.scanOnly ? 0 : Math.min(lim.keepBytes, lim.keepBytesTotal - r.keptBytes);
    byte[] b = in.counted(n, keep);
    r.keptBytes += b.length;
    PNode node = node(kind, b);
    node.size = n;
    node.cut = b.length < n;
    return node;
  }

  private PNode protocol0String() throws IOException {
    byte[] raw = in.line(lim.keepChars * 4 + 2);
    boolean cut = in.cut;
    int q = raw.length > 0 ? raw[0] : 0;
    if ((q != '\'' && q != '"') || (!cut && (raw.length < 2 || raw[raw.length - 1] != q))) {
      throw new BadPickle("the STRING argument must be quoted");
    }
    byte[] inner = java.util.Arrays.copyOfRange(raw, 1, cut ? raw.length : raw.length - 1);
    byte[] decoded = escapeDecode(inner);
    return strNode(new String(decoded, StandardCharsets.ISO_8859_1), decoded.length + (cut ? 1 : 0), cut);
  }

  private PNode longLE(int n) throws IOException {
    // shortcut: integers over 1 KB are not decoded (BigInteger.toString is quadratic), show them in hex if anyone needs it.
    byte[] b = in.counted(n, n <= 1024 ? n : 0);
    PNode node;
    if (b.length < n) {
      node = node(Kind.INT, null);
      node.note = String.format("integer of %,d bytes, not decoded", n);
    } else {
      byte[] be = new byte[b.length];
      for (int i = 0; i < b.length; i++) be[i] = b[b.length - 1 - i];
      node = node(Kind.INT, be.length == 0 ? 0L : normal(new BigInteger(be)));
    }
    return node;
  }

  private PNode integer(String s) throws BadPickle {
    try {
      String t = s.replace("_", "");
      boolean neg = t.startsWith("-");
      if (neg || t.startsWith("+")) t = t.substring(1);
      int radix = 10;
      if (t.length() > 2 && t.charAt(0) == '0' && "xXoObB".indexOf(t.charAt(1)) >= 0) {
        radix = switch (Character.toLowerCase(t.charAt(1))) { case 'x' -> 16; case 'o' -> 8; default -> 2; };
        t = t.substring(2);
      }
      if (t.length() > 5000) throw new BadPickle("integer too long");
      BigInteger v = new BigInteger(t, radix);
      return node(Kind.INT, normal(neg ? v.negate() : v));
    } catch (NumberFormatException e) {
      throw new BadPickle("bad integer '" + PNode.repr(s, 40) + "'");
    }
  }

  private static Number normal(BigInteger v) { return v.bitLength() < 64 ? (Number) v.longValue() : v; }

  private static double parseFloat(String s) throws BadPickle {
    String t = s.trim().toLowerCase();
    if (t.matches("[+-]?(inf|infinity)")) return t.startsWith("-") ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
    if (t.matches("[+-]?nan")) return Double.NaN;
    try {
      if (!t.matches("[+-]?[0-9._]*(e[+-]?[0-9]+)?")) throw new NumberFormatException();
      return Double.parseDouble(t.replace("_", ""));
    } catch (NumberFormatException e) {
      throw new BadPickle("bad float '" + PNode.repr(s, 40) + "'");
    }
  }

  private byte[] strictLine() throws IOException {
    byte[] b = in.line(MAX_LINE);
    if (in.cut) throw new BadPickle("text argument longer than " + MAX_LINE + " bytes");
    return b;
  }

  private static String ascii(byte[] b) { return new String(b, StandardCharsets.ISO_8859_1); }

  private static String utf8(byte[] b) { return new String(b, StandardCharsets.UTF_8); }

  /** Python's codecs.escape_decode, used by protocol 0 STRING. */
  static byte[] escapeDecode(byte[] s) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(s.length);
    for (int i = 0; i < s.length; i++) {
      int c = s[i] & 0xff;
      if (c != '\\' || i + 1 >= s.length) {
        out.write(c);
        continue;
      }
      int e = s[++i] & 0xff;
      switch (e) {
        case '\n' -> { }
        case 'a' -> out.write(7);
        case 'b' -> out.write(8);
        case 'f' -> out.write(12);
        case 'n' -> out.write('\n');
        case 'r' -> out.write('\r');
        case 't' -> out.write('\t');
        case 'v' -> out.write(11);
        case 'x' -> {
          int v = i + 2 < s.length ? hex(s, i + 1, 2) : -1;
          if (v < 0) { out.write('\\'); out.write('x'); }
          else { out.write(v); i += 2; }
        }
        default -> {
          if (e >= '0' && e <= '7') {
            int v = e - '0';
            for (int k = 0; k < 2 && i + 1 < s.length && s[i + 1] >= '0' && s[i + 1] <= '7'; k++) v = v * 8 + (s[++i] - '0');
            out.write(v & 0xff);
          } else if (e == '\\' || e == '\'' || e == '"') {
            out.write(e);
          } else {
            out.write('\\');
            out.write(e);
          }
        }
      }
    }
    return out.toByteArray();
  }

  /** Python's raw_unicode_escape decoding, used by protocol 0 UNICODE: only \\uXXXX and \\UXXXXXXXX are escapes. */
  static String rawUnicodeEscape(byte[] s) {
    StringBuilder sb = new StringBuilder(s.length);
    for (int i = 0; i < s.length; i++) {
      int c = s[i] & 0xff;
      if (c == '\\' && i + 1 < s.length && (s[i + 1] == 'u' || s[i + 1] == 'U')) {
        int n = s[i + 1] == 'u' ? 4 : 8;
        int v = i + 1 + n < s.length ? hex(s, i + 2, n) : -1;
        if (v >= 0 && Character.isValidCodePoint(v)) {
          sb.appendCodePoint(v);
          i += 1 + n;
          continue;
        }
      }
      sb.append((char) c);
    }
    return sb.toString();
  }

  private static int hex(byte[] s, int from, int n) {
    long v = 0;
    for (int i = from; i < from + n; i++) {
      int d = Character.digit(s[i], 16);
      if (d < 0) return -1;
      v = v * 16 + d;
    }
    return v > Integer.MAX_VALUE ? -1 : (int) v;
  }
}
