# Smart Segmentation Plugin for Fiji

Reproducible, human-in-the-loop cell segmentation with QC, batch processing, and replayable pipelines.

Designed to bridge deep learning (Cellpose) with real-world microscopy workflows inside Fiji.

![Segmentation overlay](docs/screenshots/01_segmentation.png)

---

## Key Features

- Run segmentation directly in Fiji
- Fast keyboard-driven correction (D/M/S)
- Batch processing for large datasets
- QC system with anomaly detection
- YAML-based reproducibility and replay

---

## Why This Exists

Modern segmentation workflows are fragmented.

Typical workflow:
Fiji → export → Python → segmentation → export → Fiji → manual correction → analysis

Problems:
- Time-consuming and manual
- Difficult to validate at scale
- Not reproducible

This plugin unifies segmentation, correction, QC, and reproducibility inside Fiji.

---

## Features

### Segmentation inside Fiji
Run deep learning segmentation without leaving Fiji.

### Correction-first workflow
Keyboard-driven editing:
- D → Delete ROI
- M → Merge ROIs
- S → Split ROIs

![Jump-to-fix workflow](docs/screenshots/03_workflow.png)

### Batch processing
Run segmentation across folders of images.

### QC and anomaly detection
- Z-score based detection (cell count, area)
- Heuristic rules (e.g., large blob detection)
- QC table with clickable navigation

![QC table with flags](docs/screenshots/02_qc.png)

### Reproducibility and replay
Each batch generates a run_log.yaml file.

Replay any run using:
Replay from Log

![run_log.yaml](docs/screenshots/04_run_log.png)

---

## System Overview

Image → Segmentation → ROI → QC → Fix → Export  
                      ↓  
                   YAML log  
                      ↓  
                   Replay  

---

## Installation

1. Install plugin
Download `plugin/smart-segmentation.jar` from this repo (or the latest
[release](https://github.com/mandarmulherkar/smart-segmentation-fiji/releases))
and copy it into:
```
Fiji.app/plugins/
```
Restart Fiji. The plugin appears under **Plugins → Smart Segmentation**.

2. Install Python dependencies
```bash
cd python_backend
python3 -m venv venv
source venv/bin/activate
pip install -r requirements.txt
```

3. Configure Python path
Open the plugin and set **Python Executable Path** to your venv's python, e.g.
`/path/to/smart-segmentation-fiji/python_backend/venv/bin/python`. Click
**Test Connection** — it should report "Cellpose Found!". The path is
persisted in Fiji Prefs.

## Building from source

```bash
cd plugin
./build.sh            # auto-detects Fiji at ~/workspace/Fiji, /Applications/Fiji.app, ~/Fiji.app
./test.sh             # 14-test JUnit-style suite, no external dependencies
```

---

## Usage

Single image  
Plugins → Smart Segmentation → Run

Batch mode  
Run Batch → select input folder → select output folder

Replay a pipeline  
Replay from Log → select run_log.yaml → rerun

---

## Outputs

Per image:
- ROIs.zip
- measurements.csv
- mask.tif

Per batch:
- run_log.yaml
- run_log_replay.yaml

---

## Reproducibility

Each run captures:
- Model configuration
- QC thresholds
- Environment details
- Input and output files
- Per-image statistics

---

## Use Cases

- Neuroscience (cell counting, activation)
- Histology
- Fluorescence microscopy
- General ROI-based analysis

---

## What Makes This Different

- Works entirely inside Fiji
- Designed for fast human correction
- Built-in QC system
- Reproducible via logs and replay

---

## Design Philosophy

This project does not aim to improve segmentation accuracy.

It focuses on:
- Workflow efficiency
- Human-in-the-loop correction
- Trust through QC
- Reproducibility

---

## Limitations

- 2D images only
- QC is heuristic-based
- Requires local Python installation
- Currently supports Cellpose only

---

## Future Work

- Multi-model support
- 3D data support
- Improved QC methods
- Bundled Python environment

---

## Status

Active development. Functional but evolving.