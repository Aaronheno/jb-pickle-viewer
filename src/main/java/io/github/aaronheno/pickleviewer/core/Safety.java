package io.github.aaronheno.pickleviewer.core;

import java.util.Map;
import java.util.Set;

/**
 * Names that can run code, touch the system or load more data when a pickle is loaded with {@code pickle.load}.
 * A match means the pickle references the name, not that the file is malicious.
 */
public final class Safety {
  private Safety() {}

  private static final String SHELL = "can run system commands";
  private static final String CODE = "can evaluate or compile Python code";
  private static final String IMPORT = "can import arbitrary modules";
  private static final String ATTR = "can reach arbitrary attributes or call other functions";
  private static final String FILES = "can read, write or delete files";
  private static final String NET = "can open network connections";
  private static final String NATIVE = "can load native code";
  private static final String NESTED = "can load further serialized data";
  private static final String PROCESS = "can change the running interpreter";

  /** Whole modules (and their submodules). */
  private static final Map<String, String> MODULES = Map.ofEntries(
      Map.entry("os", SHELL), Map.entry("posix", SHELL), Map.entry("nt", SHELL), Map.entry("subprocess", SHELL),
      Map.entry("_posixsubprocess", SHELL), Map.entry("pty", SHELL), Map.entry("commands", SHELL), Map.entry("popen2", SHELL),
      Map.entry("multiprocessing", SHELL), Map.entry("asyncio", SHELL), Map.entry("_winapi", SHELL), Map.entry("winreg", FILES),
      Map.entry("sys", PROCESS), Map.entry("signal", PROCESS), Map.entry("shutil", FILES), Map.entry("tempfile", FILES),
      Map.entry("socket", NET), Map.entry("_socket", NET), Map.entry("ssl", NET), Map.entry("urllib", NET), Map.entry("urllib2", NET),
      Map.entry("urllib3", NET), Map.entry("http", NET), Map.entry("httplib", NET), Map.entry("requests", NET), Map.entry("ftplib", NET),
      Map.entry("telnetlib", NET), Map.entry("smtplib", NET), Map.entry("xmlrpc", NET), Map.entry("webbrowser", NET),
      Map.entry("runpy", CODE), Map.entry("code", CODE), Map.entry("codeop", CODE), Map.entry("timeit", CODE),
      Map.entry("cProfile", CODE), Map.entry("profile", CODE), Map.entry("trace", CODE), Map.entry("pdb", CODE), Map.entry("bdb", CODE),
      Map.entry("pydoc", CODE), Map.entry("doctest", CODE), Map.entry("distutils", CODE), Map.entry("setuptools", CODE), Map.entry("pip", CODE),
      Map.entry("venv", CODE), Map.entry("ensurepip", CODE),
      Map.entry("importlib", IMPORT), Map.entry("imp", IMPORT), Map.entry("zipimport", IMPORT), Map.entry("pkgutil", IMPORT),
      Map.entry("ctypes", NATIVE), Map.entry("_ctypes", NATIVE), Map.entry("cffi", NATIVE),
      Map.entry("pickle", NESTED), Map.entry("_pickle", NESTED), Map.entry("cPickle", NESTED), Map.entry("marshal", NESTED),
      Map.entry("shelve", NESTED), Map.entry("dill", CODE), Map.entry("cloudpickle", CODE),
      Map.entry("numpy.testing", CODE), Map.entry("logging.config", IMPORT));

  /** Single names inside otherwise harmless modules. */
  private static final Map<String, String> NAMES = Map.ofEntries(
      Map.entry("eval", CODE), Map.entry("exec", CODE), Map.entry("execfile", CODE), Map.entry("compile", CODE),
      Map.entry("__import__", IMPORT), Map.entry("reload", IMPORT), Map.entry("getattr", ATTR), Map.entry("setattr", ATTR),
      Map.entry("delattr", ATTR), Map.entry("globals", ATTR), Map.entry("locals", ATTR), Map.entry("vars", ATTR),
      Map.entry("open", FILES), Map.entry("file", FILES), Map.entry("input", PROCESS), Map.entry("breakpoint", CODE),
      Map.entry("apply", ATTR), Map.entry("exit", PROCESS), Map.entry("quit", PROCESS), Map.entry("help", CODE));

  private static final Map<String, String> QUALIFIED = Map.ofEntries(
      Map.entry("operator.methodcaller", ATTR), Map.entry("operator.attrgetter", ATTR), Map.entry("_operator.methodcaller", ATTR),
      Map.entry("_operator.attrgetter", ATTR), Map.entry("types.FunctionType", CODE), Map.entry("types.CodeType", CODE),
      Map.entry("types.LambdaType", CODE), Map.entry("types.MethodType", ATTR), Map.entry("io.open", FILES),
      Map.entry("_io.open", FILES), Map.entry("io.FileIO", FILES), Map.entry("_io.FileIO", FILES), Map.entry("codecs.open", FILES),
      Map.entry("numpy.load", NESTED), Map.entry("numpy.fromfile", FILES), Map.entry("inspect.getattr_static", ATTR),
      Map.entry("joblib.load", NESTED), Map.entry("pandas.read_pickle", NESTED), Map.entry("pandas.io.pickle.read_pickle", NESTED),
      Map.entry("torch.load", NESTED), Map.entry("joblib.numpy_pickle_compat.NDArrayWrapper", NESTED),
      Map.entry("copyreg.add_extension", IMPORT), Map.entry("copy_reg.add_extension", IMPORT),
      Map.entry("numpy.lib._npyio_impl.load", NESTED), Map.entry("numpy.lib.npyio.load", NESTED),
      Map.entry("numpy.ctypeslib.load_library", NATIVE));

  /** Attributes that reach other objects by name, whatever they belong to. */
  private static final Set<String> REACH = Set.of("__dict__", "__getattribute__", "__globals__", "__builtins__", "__subclasses__");

  /**
   * Why loading a pickle that references {@code g} is risky, or null when the name is not known to be risky. This is a list
   * of known names and a few rules, not a proof: null does not mean the name is safe.
   */
  public static String reason(PNode.Global g) {
    String full = g.toString(), q = QUALIFIED.get(full);
    if (q != null) return q;
    String module = g.module();
    if (module.equals("builtins") || module.equals("__builtin__") || module.equals("__builtins__")) q = NAMES.get(g.name());
    // Whole modules, also when a dotted name walks into one: numpy + "testing.runstring". Their keys have one or two parts.
    int one = full.indexOf('.'), two = one < 0 ? -1 : full.indexOf('.', one + 1);
    if (q == null && one >= 0) q = MODULES.get(two < 0 ? full : full.substring(0, two));
    if (q == null) q = MODULES.get(one < 0 ? full : full.substring(0, one));
    if (q != null) return q;
    // pickle.load looks a dotted name up one attribute at a time, and any step can be a risky module or builtin under
    // another name: posixpath + "os.system", random + "_os.system", builtins + "abs.__self__.eval".
    boolean dotted = g.name().indexOf('.') >= 0;
    for (String part : g.name().split("\\.")) {
      if (REACH.contains(part)) return ATTR;
      if (!dotted) break;
      int i = 0;
      while (i < part.length() && part.charAt(i) == '_') i++;
      q = NAMES.getOrDefault(part, MODULES.get(part.substring(i)));
      if (q != null) return q;
    }
    return null;
  }
}
