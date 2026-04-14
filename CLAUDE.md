# Smart Segmentation Plugin

## Project overview

A Fiji (ImageJ) plugin with a Python backend that performs cell/nuclei segmentation on microscopy images using Cellpose.

## Architecture

```
smart-segmentation-plugin/
├── CLAUDE.md              # Project context for Claude Code
├── python_backend/        # Python segmentation backend
│   ├── segment.py         # CLI entry point — loads TIFF, runs Cellpose, saves mask
│   ├── requirements.txt   # Python dependencies (cellpose, tifffile, numpy)
│   └── venv/              # Local virtual environment (not committed)
├── fiji_plugin/           # Fiji/ImageJ plugin (Java side, TBD)
├── test_images/           # Input: sample images for testing
│   └── DATA_SOURCES.md    # Provenance and licensing for test images
└── output/                # Output: segmentation masks (auto-created by segment.py)
```

## Key commands

```bash
# Setup
cd python_backend && python3 -m venv venv && source venv/bin/activate && pip install -r requirements.txt

# Run segmentation (output defaults to ../output/<name>_mask.tif)
python python_backend/segment.py --input test_images/sample.tif
```

## Conventions

- Segmentation backend is CLI-based: `--input` and `--output` flags, exit code 0/1
- Output masks are int32 TIFF label images (each object = unique integer)
- Cellpose `nuclei` model is the default; more models may be added later
