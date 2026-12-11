# Pickle & NumPy Viewer

A read-only viewer for Python pickle and NumPy files in JetBrains IDEs. It opens `.pkl`, `.pickle`, `.joblib`, `.npy` and `.npz` files as a tree or table. No Python interpreter or project setup is needed.

- Pickles are never executed. The viewer reads the pickle opcodes itself (protocols 0 to 5) and shows dicts, lists, tuples, sets, numbers, strings and bytes. Objects are shown as their class name with the arguments and state they were saved with. Nothing is imported or called.
- A summary at the top lists every global the pickle references and warns when one of them can run code or reach the system on load (for example `os.system`, `subprocess`, `builtins.eval`). A reference is not proof that a file is malicious.
- NumPy arrays inside pickles show dtype, shape and first values. pandas DataFrames and Series are named, with column names where they can be read. scikit-learn estimators show their parameters.
- `.joblib`: plain files, arrays stored after the pickle, and zlib or gzip compression.
- `.npy`: header (format versions 1 to 3, byte order, structured dtypes, Fortran order) and a paged table for numeric, boolean and fixed-width string arrays. Min, max and mean are shown for arrays up to 10 million values. Large files are read page by page.
- `.npz`: lists the arrays and opens the one you select.

## What it does not do

- It does not rebuild pandas DataFrames as a table.
- It does not read joblib files compressed with bz2, xz, lzma or lz4, or out-of-band pickle buffers (they are not stored in the file).
- It does not edit files and does not open PyTorch `.pt` files.
- `.pkl` files that are text (Apple's Pkl configuration language) are left to their own editor.

## Install

From the JetBrains Marketplace once the plugin is listed. Until then, build the zip (below) and use **Settings | Plugins | gear icon | Install Plugin from Disk** with the file from `build/distributions`.

## Build

Needs JDK 21.

```
./gradlew buildPlugin
```

The plugin archive is written to `build/distributions`.

## Licence

MIT. See `LICENSE`.
