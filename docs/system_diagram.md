+------------------+
|  Microscopy Data |
+------------------+
          |
          v
+------------------+
| Fiji Plugin (UI) |
| - Run / Batch    |
| - Correction UX  |
+------------------+
          |
          v
+--------------------------+
| Python Backend           |
| (Cellpose / ML Model)    |
+--------------------------+
          |
          v
+--------------------------+
| Segmentation Masks       |
| → ROI Manager (Fiji)     |
+--------------------------+
          |
          v
+--------------------------+
| QC + Anomaly Detection   |
| - Z-score                |
| - Heuristics             |
| - QC Table + Gallery     |
+--------------------------+
          |
          v
+--------------------------+
| Human Correction Loop    |
| (Delete / Merge / Split) |
+--------------------------+
          |
          v
+--------------------------+
| Outputs                  |
| - ROIs (.zip)            |
| - Measurements (.csv)    |
| - run_log.yaml           |
+--------------------------+
          |
          v
+--------------------------+
| Replay System            |
| YAML → Re-run Pipeline   |
+--------------------------+