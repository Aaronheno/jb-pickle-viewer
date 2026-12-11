"""Writes the test fixtures with the real libraries. It never loads a pickle.

Run from the project root:
  uv run --no-project --with numpy --with pandas --with scikit-learn --with joblib python tools/make_fixtures.py
Last run with numpy 2.5.5, pandas 3.1.2, scikit-learn 1.10.0, joblib 1.6.0. The tests pin these versions' output
(for example the scikit-learn version string), so re-running it with newer libraries may need test updates.
"""
import os
import pathlib
import pickle
import sys

import joblib
import numpy as np
import pandas as pd
from numpy.lib import format as npformat
from sklearn.linear_model import LogisticRegression
from sklearn.pipeline import Pipeline
from sklearn.preprocessing import StandardScaler

out = pathlib.Path(sys.argv[1] if len(sys.argv) > 1 else "src/test/resources/fixtures")
out.mkdir(parents=True, exist_ok=True)

# Plain Python data, every protocol. The shared list exercises the memo.
flags = [True, False, None]
data = {
    "name": "example", "count": 3, "ratio": 0.5, "flags": flags, "again": flags,
    "nested": {"t": (1, 2, 3), "s": {7}, "fs": frozenset({"a"}), "b": b"\x00\x01",
               "big": 2 ** 80, "neg": -5, "u": "café ☃"},
}
for p in range(6):
    (out / f"data_p{p}.pkl").write_bytes(pickle.dumps(data, protocol=p))

# NumPy arrays inside pickles.
arrays = {
    "f8_2d": np.arange(12, dtype=np.float64).reshape(3, 4) / 4,
    "i4_be": np.array([1, -2, 3], dtype=">i4"),
    "flags": np.array([True, False]),
    "words": np.array(["ab", "cde"]),
    "objects": np.array([1, "x", None], dtype=object),
    "scalar": np.float32(3.5),
}
(out / "numpy_p4.pkl").write_bytes(pickle.dumps(arrays, protocol=4))
(out / "numpy_p2.pkl").write_bytes(pickle.dumps(arrays, protocol=2))
(out / "numpy_p5.pkl").write_bytes(pickle.dumps(arrays["f8_2d"], protocol=5))
buffers = []
(out / "numpy_oob.pkl").write_bytes(pickle.dumps(arrays["f8_2d"], protocol=5, buffer_callback=buffers.append))

# pandas.
df = pd.DataFrame({"a": [1, 2, 3], "b": [0.5, 1.5, 2.5], "c": ["x", "y", "z"]})
df.to_pickle(out / "dataframe.pkl")

# scikit-learn through joblib, plain and compressed.
X = np.array([[0.0, 1.0], [1.0, 0.0], [2.0, 1.0], [3.0, 0.0]])
y = np.array([0, 0, 1, 1])
model = Pipeline([("scale", StandardScaler()), ("clf", LogisticRegression(C=0.5, max_iter=200))]).fit(X, y)
joblib.dump(model, out / "model.joblib")
joblib.dump({"model": model, "fortran": np.asfortranarray(np.arange(6, dtype=np.int16).reshape(2, 3)),
             "objects": np.array([1, "x"], dtype=object)}, out / "bundle.joblib")
for name in ["zlib", "gzip", "bz2", "xz", "lzma"]:
    joblib.dump(model, out / f"model_{name}.joblib", compress=(name, 3))
(out / "model.pkl").write_bytes(pickle.dumps(model))


# A pickle that references os.system. Writing it runs nothing; only loading it would.
class Shell:
    def __reduce__(self):
        return os.system, ("echo hello",)


(out / "references_system.pkl").write_bytes(pickle.dumps({"payload": Shell()}, protocol=2))

# .npy and .npz.
np.save(out / "f8_2d.npy", np.arange(12, dtype=np.float64).reshape(3, 4) / 4)
np.save(out / "i4_be.npy", np.array([1, -2, 300], dtype=">i4"))
np.save(out / "fortran.npy", np.asfortranarray(np.arange(6, dtype=np.int16).reshape(2, 3)))
np.save(out / "bool.npy", np.array([True, False, True]))
np.save(out / "unicode.npy", np.array(["ab", "café"]))
np.save(out / "bytes.npy", np.array([b"ab", b"c"]))
np.save(out / "struct.npy", np.array([(1, 2.5, b"x"), (2, -1.0, b"yz")],
                                      dtype=[("id", "<i4"), ("val", "<f8"), ("tag", "S2")]))
np.save(out / "objects.npy", np.array([1, "x", None], dtype=object), allow_pickle=True)
np.save(out / "scalar.npy", np.float32(3.5))
np.save(out / "cube.npy", np.arange(24, dtype=np.uint8).reshape(2, 3, 4))
np.save(out / "half_complex.npy", np.array([1.5 + 2j, -1j], dtype=np.complex64))
np.save(out / "f2.npy", np.array([0.5, -2.0], dtype=np.float16))
with open(out / "v2.npy", "wb") as f:
    npformat.write_array(f, np.arange(3, dtype=np.int64), version=(2, 0))
with open(out / "v3.npy", "wb") as f:
    npformat.write_array(f, np.zeros(2, dtype=[("été", "<f4")]), version=(3, 0))
np.savez(out / "arrays.npz", a=np.arange(5), b=np.eye(3))
np.savez_compressed(out / "arrays_compressed.npz", a=np.arange(5), b=np.eye(3), s=np.array(["x"]))

# Apple Pkl configuration text, which shares the .pkl extension.
(out / "config.pkl").write_text('amends "pkl:Project"\n\npackage {\n  name = "demo"\n  version = "1.0.0"\n}\n')

print("numpy", np.__version__, "pandas", pd.__version__, "joblib", joblib.__version__)
for p in sorted(out.iterdir()):
    print(f"{p.stat().st_size:>8}  {p.name}")
