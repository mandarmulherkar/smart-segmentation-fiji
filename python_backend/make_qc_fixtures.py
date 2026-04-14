"""
Generate a small set of synthetic TIFF images designed to trigger each
QC flag in the Fiji plugin.

Run:
    python python_backend/make_qc_fixtures.py

Output:
    test_images/qc_batch_weird/
        normal_1.tif        — baseline (~30 dots)
        normal_2.tif        — baseline (~30 dots)
        normal_3.tif        — baseline (~30 dots)
        sparse.tif          — 2 dots          → Count Outlier (low)
        dense.tif           — ~300 dots       → Count Outlier (high)
        giant_blob.tif      — one huge disk   → Blob Detected

Why this works:
    The batch is small enough (6 images) that the std across it is small
    in absolute terms, so z-scores on the two count outliers will easily
    exceed 2. The blob image has a single "cell" that covers ~60% of the
    frame, which trips maxArea > 0.5 * imageArea regardless of z-scores.
    Cellpose on 512×512 synthetic blobs runs in ~2s/image on CPU.
"""

import os
import numpy as np
import tifffile

H, W = 512, 512
BG = 200          # dark background (uint16)
SIGNAL = 2000     # bright "nuclei"
OUT_DIR = os.path.join(os.path.dirname(__file__), "..", "test_images", "qc_batch_weird")


def paint_disk(img: np.ndarray, cy: int, cx: int, radius: int, value: int) -> None:
    """Fill a filled disk centered at (cy, cx) into img with Gaussian-ish falloff."""
    y, x = np.ogrid[:img.shape[0], :img.shape[1]]
    dist2 = (y - cy) ** 2 + (x - cx) ** 2
    mask = dist2 <= radius * radius
    # Softer edges — Cellpose likes smooth blobs, not hard squares
    falloff = np.exp(-dist2 / (2 * (radius / 1.5) ** 2))
    img[mask] = np.maximum(img[mask], (value * falloff[mask]).astype(img.dtype))


def make_normal(seed: int, n_cells: int = 30) -> np.ndarray:
    rng = np.random.default_rng(seed)
    img = np.full((H, W), BG, dtype=np.uint16)
    # Scatter small nuclei-sized disks (~8 px radius) across the frame
    for _ in range(n_cells):
        cy = rng.integers(15, H - 15)
        cx = rng.integers(15, W - 15)
        r = rng.integers(7, 11)
        paint_disk(img, cy, cx, r, SIGNAL)
    # Mild noise so Cellpose doesn't see perfectly flat background
    noise = rng.normal(0, 30, size=img.shape).astype(np.int16)
    img = np.clip(img.astype(np.int32) + noise, 0, 65535).astype(np.uint16)
    return img


def make_sparse(seed: int) -> np.ndarray:
    """Only 2 cells — way below the count mean."""
    rng = np.random.default_rng(seed)
    img = np.full((H, W), BG, dtype=np.uint16)
    paint_disk(img, 150, 180, 9, SIGNAL)
    paint_disk(img, 340, 320, 9, SIGNAL)
    noise = rng.normal(0, 30, size=img.shape).astype(np.int16)
    return np.clip(img.astype(np.int32) + noise, 0, 65535).astype(np.uint16)


def make_dense(seed: int) -> np.ndarray:
    """~300 cells — way above the count mean."""
    rng = np.random.default_rng(seed)
    img = np.full((H, W), BG, dtype=np.uint16)
    # Grid of 20×15 = 300 disks
    for gy in range(20):
        for gx in range(15):
            cy = 20 + gy * 24
            cx = 20 + gx * 32
            paint_disk(img, cy, cx, 7, SIGNAL)
    noise = rng.normal(0, 30, size=img.shape).astype(np.int16)
    return np.clip(img.astype(np.int32) + noise, 0, 65535).astype(np.uint16)


def make_giant_blob(seed: int) -> np.ndarray:
    """One huge bright disk covering ~60% of the frame."""
    rng = np.random.default_rng(seed)
    img = np.full((H, W), BG, dtype=np.uint16)
    # Radius chosen so πr² ≈ 0.6 * H * W → r ≈ 223
    paint_disk(img, H // 2, W // 2, 225, SIGNAL)
    noise = rng.normal(0, 30, size=img.shape).astype(np.int16)
    return np.clip(img.astype(np.int32) + noise, 0, 65535).astype(np.uint16)


def main() -> None:
    os.makedirs(OUT_DIR, exist_ok=True)

    fixtures = {
        "normal_1.tif": make_normal(seed=1),
        "normal_2.tif": make_normal(seed=2),
        "normal_3.tif": make_normal(seed=3),
        "sparse.tif": make_sparse(seed=10),
        "dense.tif": make_dense(seed=20),
        "giant_blob.tif": make_giant_blob(seed=30),
    }

    for name, img in fixtures.items():
        path = os.path.join(OUT_DIR, name)
        tifffile.imwrite(path, img)
        print(f"Wrote {path}  shape={img.shape}  dtype={img.dtype}")

    print(f"\nDone. Point the Fiji plugin's Run Batch at: {os.path.abspath(OUT_DIR)}")


if __name__ == "__main__":
    main()
