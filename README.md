# Pickle & NumPy Viewer

A read-only viewer for Python pickle and NumPy files in JetBrains IDEs. It opens `.pkl`, `.pickle`, `.joblib`, `.npy` and `.npz` files as a tree or table. No Python interpreter or project setup is needed.

- Pickles are never executed. The viewer reads the pickle opcodes itself (protocols 0 to 5) and shows dicts, lists, tuples, sets, numbers, strings and bytes. Objects are shown as their class name with the arguments and state they were saved with. Nothing is imported or called.
- A summary at the top lists every global the pickle references and warns when one of them can run code or reach the system on load (for example `os.system`, `subprocess`, `builtins.eval`). A file with joblib arrays is also read the way `pickle.load` reads it, and names that only that reading reaches are listed too. The summary says the rest was not checked when the viewer stops reading early, and when it meets a joblib array that it recognises it cannot follow. The check is a list of known names plus a few rules, not a guarantee: when it finds nothing, that is not proof the file is safe to load. A reference is not proof that a file is malicious.
- NumPy arrays inside pickles show dtype, shape and first values. pandas DataFrames and Series are named, with column names where they can be read. scikit-learn estimators show their parameters.
- `.joblib`: plain files, arrays stored after the pickle, and zlib or gzip compression.
- `.npy`: header (format versions 1 to 3, byte order, structured dtypes, Fortran order) and a paged table for numeric, boolean and fixed-width string arrays. Min, max and mean are shown for numeric arrays of up to 10 million values. Large files are read page by page.
- `.npz`: lists the arrays and opens the one you select.

## What it does not do

- It does not rebuild pandas DataFrames as a table.
- It does not read joblib files compressed with bz2, xz, lzma or lz4, or out-of-band pickle buffers (they are not stored in the file).
- It does not edit files and does not open PyTorch `.pt` files.
- It does not read a pickle past a million values held at once (on its stack or in its memo): reading stops there and the summary says the names after that point were not checked. Very long strings show only their start.
- It does not read files in place unless they are on the local disk: a file inside a jar or zip, or on a remote or in-memory file system, is copied to the system temp folder, and the copy is deleted when the viewer closes.
- `.pkl` files that are text (Apple's Pkl configuration language) are left to their own editor.

## Install

In the IDE: **Settings | Plugins | Marketplace**, search for "Pickle & NumPy Viewer" and press Install. The plugin's page is on the [JetBrains Marketplace](https://plugins.jetbrains.com/plugin/37271-pickle--numpy-viewer). To use your own build instead, build the zip (below) and use **Settings | Plugins | gear icon | Install Plugin from Disk** with the file from `build/distributions`.

## Build

Needs JDK 21.

```
./gradlew buildPlugin
```

The plugin archive is written to `build/distributions`.

## Licence

MIT. See `LICENSE`.
