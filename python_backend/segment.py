"""
Cellpose segmentation backend for Fiji plugin.
Loads a TIFF image, runs cell/nuclei segmentation, and saves a labeled mask.

All segmentation knobs are CLI flags — no hidden defaults inside the
functions. The Fiji plugin passes every parameter explicitly so the
run_log.yaml can record the exact values that were used.
"""

import argparse
import os
import sys
import logging
import warnings

import numpy as np
import tifffile
from cellpose import models

# Suppress PyTorch sparse tensor warning (cosmetic, not actionable).
warnings.filterwarnings("ignore", message="Sparse invariant checks")

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(message)s",
    stream=sys.stdout,
)
# Flush after every log line so output appears in real time
logging.StreamHandler.emit = (lambda _orig: lambda self, record: (_orig(self, record), self.flush()))(logging.StreamHandler.emit)
logger = logging.getLogger(__name__)

# Diameter presets (pixels) — used as CLI *defaults* only. The Fiji plugin
# always passes --diameter explicitly so the log is authoritative.
DIAMETER_PRESETS = {
    "nuclei": 17.0,
    "cyto": 30.0,
    "auto": None,
}

CHANNEL_MODES = ("green", "grayscale", "mean")


def load_image(path: str, channel_mode: str) -> np.ndarray:
    """Load a TIFF and collapse multi-channel images to a single 2D array.

    channel_mode:
      - "green":     pick the green channel (index 1). Best for fluorescence.
      - "grayscale": ITU-R BT.601 luminance (0.299 R + 0.587 G + 0.114 B).
      - "mean":      average across channels.

    Single-channel images pass through untouched regardless of mode.
    """
    logger.info("Loading image from: %s", path)
    image = tifffile.imread(path)
    logger.info("Image loaded — shape: %s, dtype: %s", image.shape, image.dtype)

    if image.ndim == 3 and image.shape[-1] in (2, 3, 4):
        src_dtype = image.dtype
        channels = image.shape[-1]
        logger.info("Detected %d-channel image — channel_mode=%s", channels, channel_mode)

        if channel_mode == "green" and channels >= 2:
            image = image[:, :, 1]
        elif channel_mode == "grayscale" and channels >= 3:
            r, g, b = image[:, :, 0], image[:, :, 1], image[:, :, 2]
            image = (0.299 * r + 0.587 * g + 0.114 * b).astype(src_dtype)
        else:
            # Fallback: mean across channels. Also handles 2/4-channel cases
            # where "green" / "grayscale" don't cleanly apply.
            image = image.mean(axis=-1).astype(src_dtype)

    logger.info("Image ready for segmentation — shape: %s", image.shape)
    return image


def run_segmentation(
    image: np.ndarray,
    diameter: float | None,
    min_size: int,
    flow_threshold: float,
    cellprob_threshold: float,
) -> np.ndarray:
    logger.info("Initializing Cellpose model...")
    model = models.CellposeModel(gpu=False)

    logger.info(
        "Running segmentation — diameter=%s, min_size=%d, "
        "flow_threshold=%.2f, cellprob_threshold=%.2f",
        diameter if diameter is not None else "auto",
        min_size, flow_threshold, cellprob_threshold,
    )

    masks, flows, styles = model.eval(
        image,
        diameter=diameter,
        min_size=min_size,
        flow_threshold=flow_threshold,
        cellprob_threshold=cellprob_threshold,
    )

    num_objects = int(masks.max())
    logger.info("Segmentation complete — %d object(s) detected", num_objects)
    return masks.astype(np.int32)


def save_mask(mask: np.ndarray, path: str) -> None:
    tifffile.imwrite(path, mask)
    logger.info("Mask saved to: %s", path)


def main() -> None:
    parser = argparse.ArgumentParser(
        description="Run Cellpose segmentation on a TIFF image."
    )
    parser.add_argument("--input", required=True, help="Path to input TIFF image")
    parser.add_argument(
        "--output", default=None,
        help="Path for output mask TIFF (default: ../output/<input_name>_mask.tif)",
    )
    parser.add_argument(
        "--mode", default="nuclei", choices=["nuclei", "cyto", "auto"],
        help="Segmentation mode. Only affects default diameter if --diameter not given.",
    )
    parser.add_argument(
        "--diameter", type=float, default=None,
        help="Object diameter in pixels. Overrides --mode preset.",
    )
    parser.add_argument(
        "--min-size", type=int, default=15,
        help="Minimum size (in pixels) for a detected object to be kept.",
    )
    parser.add_argument(
        "--flow-threshold", type=float, default=0.4,
        help="Cellpose flow error threshold (lower = stricter).",
    )
    parser.add_argument(
        "--cellprob-threshold", type=float, default=0.0,
        help="Cellpose cell probability threshold (lower = more cells).",
    )
    parser.add_argument(
        "--channel-mode", default="green", choices=CHANNEL_MODES,
        help="How to collapse multi-channel images to a single plane.",
    )
    args = parser.parse_args()

    # Resolve diameter: explicit --diameter wins, otherwise use mode preset
    if args.diameter is not None:
        diameter = args.diameter
        logger.info("Using explicit diameter: %.1f px", diameter)
    else:
        diameter = DIAMETER_PRESETS[args.mode]

    # Default output: ../output/<input_name>_mask.tif
    if args.output is None:
        input_basename = os.path.splitext(os.path.basename(args.input))[0]
        output_dir = os.path.join(os.path.dirname(__file__), "..", "output")
        os.makedirs(output_dir, exist_ok=True)
        args.output = os.path.join(output_dir, f"{input_basename}_mask.tif")

    try:
        image = load_image(args.input, args.channel_mode)
        mask = run_segmentation(
            image,
            diameter=diameter,
            min_size=args.min_size,
            flow_threshold=args.flow_threshold,
            cellprob_threshold=args.cellprob_threshold,
        )
        save_mask(mask, args.output)
        logger.info("Done.")
    except FileNotFoundError:
        logger.error("Input file not found: %s", args.input)
        sys.exit(1)
    except Exception as exc:
        logger.error("Segmentation failed: %s", exc)
        sys.exit(1)


if __name__ == "__main__":
    main()
