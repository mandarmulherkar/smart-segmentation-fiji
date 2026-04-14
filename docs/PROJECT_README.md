# Smart Segmentation Plugin

A Fiji (ImageJ) plugin that runs AI-powered cell segmentation using [Cellpose](https://github.com/MouseLand/cellpose).

## How it works

1. You open a microscopy image in Fiji
2. The plugin calls a Python backend (`segment.py`)
3. Cellpose segments the nuclei/cells
4. The labeled mask is returned as a TIFF and loaded back into Fiji

## Quick start

### 1. Set up the Python backend

```bash
cd python_backend
python3 -m venv venv
source venv/bin/activate
pip install -r requirements.txt
```

### 2. Run segmentation on a test image
**First run:** Cellpose will download its model weights (~1.2 GB). This is a one-time download and may take a few minutes. Subsequent runs will use the   
    cached model.
```bash
# Output defaults to ../output/<input_name>_mask.tif
python segment.py --input ../test_images/sample.tif

# Or specify a custom output path
python segment.py --input ../test_images/sample.tif --output ../output/my_mask.tif
```

You should see output like:

```
2026-04-11 00:30:00 [INFO] Loading image from: ../test_images/sample.tif
2026-04-11 00:30:00 [INFO] Image loaded — shape: (677, 677), dtype: uint8
2026-04-11 00:30:00 [INFO] Initializing Cellpose nuclei model...
2026-04-11 00:30:01 [INFO] Running segmentation...
2026-04-11 00:30:05 [INFO] Segmentation complete — 42 object(s) detected
2026-04-11 00:30:05 [INFO] Mask saved to: ../output/sample_mask.tif
2026-04-11 00:30:05 [INFO] Done.
```

### 3. View the result in Fiji

1. Open `output/sample_mask.tif` in Fiji
2. Go to **Image > Lookup Tables > Glasbey** to color each nucleus differently
3. Compare with `reference_nuclei_masks.png` in `test_images/`

## Test images

Sample fluorescence microscopy images are included in `test_images/`. See [`test_images/DATA_SOURCES.md`](test_images/DATA_SOURCES.md) for provenance, download links, and licensing.

## Project structure

```
smart-segmentation-plugin/
├── README.md                       # This file
├── CLAUDE.md                       # Project context for Claude Code
├── python_backend/
│   ├── segment.py                  # Segmentation CLI
│   └── requirements.txt            # Python dependencies
├── fiji_plugin/                    # Fiji/ImageJ plugin (Java)
│   ├── src/Smart_Segmentation.java # Plugin source code
│   ├── plugins.config              # Fiji menu registration
│   └── build.sh                    # Compile + install script
├── test_images/                    # Input: sample images for testing
│   ├── sample.tif                  # Grayscale fluorescence test image
│   ├── sample_rgb.tif              # RGB fluorescence test image
│   ├── reference_nuclei_masks.png  # Ground-truth masks for comparison
│   └── DATA_SOURCES.md             # Image provenance and licensing
└── output/                         # Output: segmentation masks go here
```

## Building the Fiji plugin

```bash
cd fiji_plugin

# Auto-detect Fiji in /Applications
./build.sh

# Or specify the Fiji path
./build.sh /path/to/Fiji.app
```

This compiles the Java source, packages it as `Smart_Segmentation.jar`, and copies it into Fiji's `plugins/` folder. Restart Fiji and find it under **Plugins > Smart Segmentation**.

## Requirements

- Python 3.9+
- Fiji (ImageJ) — [download here](https://fiji.sc/)
- JDK 8+ (for compiling the plugin)
- ~1.2 GB disk space for Cellpose model weights (downloaded on first run)
