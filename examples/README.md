# Examples

Test images aren't checked into git (the Cellpose OSF dataset is ~26 MB and
has its own attribution terms). Pick one of the two options below.

## Option 1 — Synthetic fixtures (fast, zero downloads)

The Python backend ships with a generator that creates a small batch of
synthetic TIFFs designed to trigger every QC flag:

```bash
cd python_backend
python make_qc_fixtures.py
```

Output lands in `test_images/qc_batch_weird/`:

- `normal_1/2/3.tif` — baseline batches (~30 simulated nuclei each)
- `sparse.tif` — 2 cells → **Count Outlier** (low)
- `dense.tif` — ~300 cells → **Count Outlier** (high)
- `giant_blob.tif` — one huge disk → **Mask Explosion**

Point the plugin's **Run Batch** at that folder and you'll see the QC table
light up with warnings and flags.

## Option 2 — Real microscopy data from Cellpose

The upstream Cellpose project publishes a test dataset on OSF
(~1 MB zip of 2D/3D fluorescence images):

```
https://osf.io/download/67f022eb033d25194f82a4ee/
```

Unzip and point **Run Batch** at the `data/` folder. Licensing and
attribution terms live on the OSF page.

## What to do next

1. **Run Batch** → pick an input folder → pick an output folder.
2. Open the generated `run_log.yaml` in the output folder.
3. **Replay from Log** → pick that YAML → pick the same input folder → pick
   a fresh output folder. The QC summary comparison dialog should show all
   deltas at zero (deterministic) or near-zero (if Cellpose nondeterminism).
