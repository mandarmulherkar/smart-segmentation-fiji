import ij.IJ;
import ij.ImagePlus;
import ij.Prefs;
import ij.plugin.PlugIn;
import ij.io.FileSaver;
import ij.process.ImageProcessor;
import ij.plugin.frame.RoiManager;
import ij.gui.Roi;
import ij.gui.ShapeRoi;
import ij.gui.Overlay;
import ij.gui.ImageCanvas;
import ij.measure.ResultsTable;
import ij.plugin.filter.ThresholdToSelection;

import javax.swing.*;
import javax.swing.table.DefaultTableCellRenderer;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.awt.event.*;
import java.io.*;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;

/**
 * Fiji plugin: Cellpose segmentation + ROI correction + batch processing.
 *
 * Single image: Plugins > Smart Segmentation > Run Segmentation
 * Batch:        Plugins > Smart Segmentation > Run Batch
 *
 * Keyboard shortcuts (single-image mode, image window focused):
 *   D — Delete selected ROI(s)
 *   A — Add current freehand/drawn ROI
 *   M — Merge selected ROIs into one
 */
public class Smart_Segmentation implements PlugIn {

    /** Plugin version — update when making user-visible changes. */
    public static final String PLUGIN_VERSION = "0.3.0";

    /** Fiji Prefs key for the user-selected Python executable. */
    private static final String PREF_PYTHON_PATH = "smartseg.python_path";

    /**
     * Path to the Python executable used for all backend calls. Loaded from
     * Fiji Prefs at startup (defaults to the project venv), and kept in sync
     * with the "Python Executable Path" field in the UI. Volatile because it
     * is read on worker threads and written on the EDT.
     */
    private volatile String pythonPath;

    /**
     * When true (default), every Run/Batch iteration wipes the RoiManager
     * and clears the image overlay before adding new ROIs. Prevents stale
     * ROIs from a previous run from contaminating the next one. Wired to the
     * "Clear ROI Manager on Run" checkbox in the main UI.
     */
    private volatile boolean clearRoiOnRun = true;

    private static final String TEMP_DIR = System.getProperty("java.io.tmpdir");

    private static final String FALLBACK_PROJECT =
        System.getProperty("user.home") + "/workspace/smart-segmentation-plugin";

    private String projectRoot;
    private ImagePlus originalImage;
    private int nextCellId = 1;

    /**
     * Z-score threshold used by the QC flagging rules. User-controlled via
     * the "QC Sensitivity" slider in the main UI. Lower → more sensitive,
     * flags more images as outliers. Default 1.5.
     */
    private volatile double qcThreshold = 1.5;

    /**
     * Single source of truth for segmentation parameters. Used both to build
     * the segment.py CLI command and to populate run_log.yaml — so what gets
     * logged is exactly what got run. One instance per plugin session; could
     * be wired to UI controls later without refactoring call sites.
     */
    private final SegmentationConfig segConfig = new SegmentationConfig();

    /**
     * Snapshot of the most recent batch's QC summary + record count. Written
     * at the end of {@link #runBatchOnFiles} so callers (currently: the
     * replay flow) can read batch results without threading them through the
     * return type. Volatile because it's written on a worker thread and read
     * on the EDT.
     */
    private volatile QCSummary lastSummary;
    private volatile int lastTotalImages;

    /**
     * Holds every segmentation knob we care about for reproducibility.
     * Mutate fields directly (package-private) — there's no hidden state.
     */
    static class SegmentationConfig {
        String modelName         = "cellpose";
        String modelType         = "nuclei";   // nuclei | cyto | auto
        double diameter          = 17.0;       // pixels; matches nuclei preset
        int    minSize           = 15;
        double flowThreshold     = 0.4;
        double cellprobThreshold = 0.0;
        /** How to collapse multi-channel images to a single 2D plane. */
        String channelMode       = "green";    // green | grayscale | mean
    }

    @Override
    public void run(String arg) {
        projectRoot = resolveProjectRoot();
        // Load Python path from Fiji Prefs; fall back to the project venv.
        String defaultPython = projectRoot + "/python_backend/venv/bin/python";
        pythonPath = Prefs.get(PREF_PYTHON_PATH, defaultPython);
        SwingUtilities.invokeLater(this::createUI);
    }

    // ── UI ────────────────────────────────────────────────────────────

    private void createUI() {
        JFrame frame = new JFrame("Smart Segmentation");
        frame.setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
        frame.setSize(680, 380);
        frame.setLocationRelativeTo(null);
        frame.setLayout(new BorderLayout(10, 10));

        ImagePlus activeImg = ij.WindowManager.getCurrentImage();
        String initialText = (activeImg != null)
            ? "Ready — " + activeImg.getTitle()
            : "No image open. Open one, or use Run Batch.";
        JLabel status = new JLabel(initialText, SwingConstants.CENTER);
        status.setBorder(BorderFactory.createEmptyBorder(10, 10, 0, 10));

        JLabel shortcuts = new JLabel(
            "<html><center><small>Shortcuts: D=delete, A=add, M=merge</small></center></html>",
            SwingConstants.CENTER
        );

        JButton runButton = new JButton("Run Segmentation");
        runButton.setFont(runButton.getFont().deriveFont(Font.BOLD, 14f));

        JButton batchButton = new JButton("Run Batch");
        batchButton.setFont(batchButton.getFont().deriveFont(Font.BOLD, 14f));

        JButton loadButton = new JButton("Load Previous");
        loadButton.setFont(loadButton.getFont().deriveFont(Font.BOLD, 14f));
        loadButton.setToolTipText(
            "Rebuild the QC report from a previously saved output folder "
            + "(no segmentation — fast).");

        JButton replayButton = new JButton("Replay from Log");
        replayButton.setFont(replayButton.getFont().deriveFont(Font.BOLD, 14f));
        replayButton.setToolTipText(
            "Load a run_log.yaml and re-run the batch with the same "
            + "SegmentationConfig + QC threshold on the same input files.");

        // QC sensitivity slider — range 1.0–3.0 in 0.1 steps (int 10–30 / 10).
        // Lower threshold = stricter = more images flagged.
        final JLabel sensValueLabel = new JLabel(
            String.format("QC Sensitivity: %.1f", qcThreshold));
        sensValueLabel.setHorizontalAlignment(SwingConstants.CENTER);
        sensValueLabel.setBorder(BorderFactory.createEmptyBorder(4, 8, 2, 8));

        final JSlider sensSlider = new JSlider(10, 30, (int) Math.round(qcThreshold * 10));
        sensSlider.setMajorTickSpacing(5);
        sensSlider.setMinorTickSpacing(1);
        sensSlider.setPaintTicks(true);
        java.util.Hashtable<Integer, JLabel> ticks = new java.util.Hashtable<>();
        ticks.put(10, new JLabel("1.0"));
        ticks.put(15, new JLabel("1.5"));
        ticks.put(20, new JLabel("2.0"));
        ticks.put(25, new JLabel("2.5"));
        ticks.put(30, new JLabel("3.0"));
        sensSlider.setLabelTable(ticks);
        sensSlider.setPaintLabels(true);
        sensSlider.addChangeListener(e -> {
            double v = sensSlider.getValue() / 10.0;
            sensValueLabel.setText(String.format("QC Sensitivity: %.1f", v));
            if (!sensSlider.getValueIsAdjusting()) {
                qcThreshold = v;
                IJ.log(String.format("QC threshold set to %.1f", v));
            }
        });

        JPanel sensPanel = new JPanel(new BorderLayout());
        sensPanel.add(sensValueLabel, BorderLayout.NORTH);
        sensPanel.add(sensSlider, BorderLayout.CENTER);
        sensPanel.setBorder(BorderFactory.createEmptyBorder(0, 16, 4, 16));

        // "Clear ROI Manager on Run" toggle — on by default. See clearRoiOnRun.
        JCheckBox clearRoiCheckbox = new JCheckBox(
            "Clear ROI Manager on Run", clearRoiOnRun);
        clearRoiCheckbox.setToolTipText(
            "When enabled, each Run/Batch iteration wipes the RoiManager "
            + "and image overlay before loading new ROIs. Prevents stale "
            + "ROIs from previous runs.");
        clearRoiCheckbox.setHorizontalAlignment(SwingConstants.CENTER);
        clearRoiCheckbox.addItemListener(e ->
            clearRoiOnRun = clearRoiCheckbox.isSelected());

        JPanel clearRoiPanel = new JPanel(new FlowLayout(FlowLayout.CENTER, 0, 0));
        clearRoiPanel.add(clearRoiCheckbox);
        clearRoiPanel.setBorder(BorderFactory.createEmptyBorder(0, 16, 4, 16));

        // ── Python configuration panel ──
        // Text field + Browse + Test Connection. Loaded from Prefs at startup;
        // changes are persisted on focus-loss AND when Browse/Test is used, so
        // the user never has to hunt for a "save" button.
        JLabel pythonLabel = new JLabel("Python Executable Path:");
        pythonLabel.setBorder(BorderFactory.createEmptyBorder(4, 4, 2, 4));

        final JTextField pythonField = new JTextField(pythonPath);
        pythonField.setToolTipText(
            "Absolute path to the python binary used by segment.py. "
            + "Persisted in Fiji Prefs (" + PREF_PYTHON_PATH + ").");

        JButton browseButton = new JButton("Browse");
        JButton testButton = new JButton("Test Connection");

        // Keep pythonPath + Prefs in sync whenever the user commits a change.
        Runnable commitPythonPath = () -> {
            String v = pythonField.getText().trim();
            if (!v.equals(pythonPath)) {
                pythonPath = v;
                Prefs.set(PREF_PYTHON_PATH, v);
                Prefs.savePreferences();
                IJ.log("Python path set: " + v);
            }
        };
        pythonField.addFocusListener(new FocusAdapter() {
            @Override public void focusLost(FocusEvent e) { commitPythonPath.run(); }
        });
        pythonField.addActionListener(e -> commitPythonPath.run());

        browseButton.addActionListener(e -> {
            JFileChooser fc = new JFileChooser();
            fc.setDialogTitle("Select Python Executable");
            fc.setFileSelectionMode(JFileChooser.FILES_ONLY);
            // Pre-seed with the current path's parent if it's a real file.
            File current = new File(pythonField.getText().trim());
            if (current.isFile()) fc.setSelectedFile(current);
            if (fc.showOpenDialog(frame) != JFileChooser.APPROVE_OPTION) return;
            File picked = fc.getSelectedFile();
            pythonField.setText(picked.getAbsolutePath());
            commitPythonPath.run();
        });

        testButton.addActionListener(e -> {
            commitPythonPath.run();
            String py = pythonPath;
            if (py == null || py.isEmpty() || !new File(py).isFile()) {
                JOptionPane.showMessageDialog(frame,
                    "Python executable does not exist:\n" + py,
                    "Test Connection — error", JOptionPane.ERROR_MESSAGE);
                return;
            }
            testButton.setEnabled(false);
            new Thread(() -> {
                String result;
                boolean ok = false;
                try {
                    ProcessBuilder pb = new ProcessBuilder(
                        py, "-c", "import cellpose; print('OK')");
                    pb.redirectErrorStream(true);
                    Process p = pb.start();
                    StringBuilder out = new StringBuilder();
                    try (BufferedReader br = new BufferedReader(
                            new InputStreamReader(p.getInputStream()))) {
                        String line;
                        while ((line = br.readLine()) != null) {
                            out.append(line).append("\n");
                        }
                    }
                    int code = p.waitFor();
                    ok = (code == 0 && out.toString().contains("OK"));
                    result = out.toString().trim();
                    if (result.isEmpty()) result = "(no output, exit " + code + ")";
                } catch (Exception ex) {
                    result = ex.getMessage();
                }
                final boolean okFinal = ok;
                final String msg = result;
                SwingUtilities.invokeLater(() -> {
                    testButton.setEnabled(true);
                    if (okFinal) {
                        IJ.log("Test Connection: Cellpose Found! (" + py + ")");
                        JOptionPane.showMessageDialog(frame,
                            "Cellpose Found!\n\n" + msg,
                            "Test Connection", JOptionPane.INFORMATION_MESSAGE);
                    } else {
                        IJ.log("Test Connection FAILED: " + msg);
                        JOptionPane.showMessageDialog(frame,
                            "Cellpose import failed:\n\n" + msg,
                            "Test Connection — error", JOptionPane.ERROR_MESSAGE);
                    }
                });
            }).start();
        });

        JPanel pythonButtons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        pythonButtons.add(browseButton);
        pythonButtons.add(testButton);

        JPanel pythonRow = new JPanel(new BorderLayout(6, 0));
        pythonRow.add(pythonField, BorderLayout.CENTER);
        pythonRow.add(pythonButtons, BorderLayout.EAST);

        JPanel pythonPanel = new JPanel(new BorderLayout());
        pythonPanel.add(pythonLabel, BorderLayout.NORTH);
        pythonPanel.add(pythonRow, BorderLayout.CENTER);
        pythonPanel.setBorder(BorderFactory.createEmptyBorder(4, 16, 4, 16));

        // Stack python + sensitivity vertically in the center.
        JPanel centerStack = new JPanel();
        centerStack.setLayout(new BoxLayout(centerStack, BoxLayout.Y_AXIS));
        centerStack.add(pythonPanel);
        centerStack.add(sensPanel);
        centerStack.add(clearRoiPanel);

        JPanel topPanel = new JPanel(new BorderLayout());
        topPanel.add(status, BorderLayout.NORTH);
        topPanel.add(centerStack, BorderLayout.CENTER);
        topPanel.add(shortcuts, BorderLayout.SOUTH);

        JPanel buttonPanel = new JPanel(new FlowLayout(FlowLayout.CENTER, 12, 5));
        buttonPanel.setBorder(BorderFactory.createEmptyBorder(0, 10, 10, 10));
        buttonPanel.add(runButton);
        buttonPanel.add(batchButton);
        buttonPanel.add(loadButton);
        buttonPanel.add(replayButton);

        frame.add(topPanel, BorderLayout.CENTER);
        frame.add(buttonPanel, BorderLayout.SOUTH);

        // ── Single image button ──
        // Treats a single image as a batch of size 1 so it flows through
        // the exact same pipeline: runBatchOnFiles → QC → writeRunLog.
        // The user's currently-active image stays on screen, and we re-attach
        // the ROIs (saved to disk by the batch) to it after the run so the
        // D / A / M / S editing UX is preserved.
        runButton.addActionListener(e -> {
            runButton.setEnabled(false);
            batchButton.setEnabled(false);
            status.setText("Segmenting...");
            new Thread(() -> {
                try {
                    originalImage = IJ.getImage();

                    // 1. Dump the active image to a temp TIFF — runBatchOnFiles
                    //    operates on files, not ImagePlus objects.
                    String inputPath = saveActiveImage();
                    File inputFile = new File(inputPath);

                    // 2. Output folder: reuse the same default we had before.
                    File outputFolder = new File(projectRoot, "output");
                    outputFolder.mkdirs();

                    // 3. Run the batch pipeline with a 1-element list. QC runs
                    //    automatically; run_log.yaml gets written. Single-image
                    //    z-scores will be 0 (std == 0 with n == 1) so only the
                    //    absolute rules — Mask Explosion, No Cells Detected —
                    //    can fire, which is exactly what we want.
                    int result = runBatchOnFiles(
                        new File[] { inputFile }, outputFolder, status, "fresh");

                    // 4. Re-attach ROIs to the user's active image so editing
                    //    still works. runBatchOnFiles closed the temp ImagePlus
                    //    it opened internally — the originalImage is untouched.
                    String baseName = inputFile.getName().replaceAll("(?i)\\.tiff?$", "");
                    File roiZip = new File(outputFolder, baseName + "_ROIs.zip");
                    final int[] roiCountHolder = { 0 };
                    if (roiZip.exists() && originalImage != null) {
                        RoiManager existing = RoiManager.getInstance();
                        final RoiManager rm = (existing != null) ? existing : new RoiManager();
                        final boolean wipeRm = clearRoiOnRun;
                        final String zipPath = roiZip.getAbsolutePath();
                        // All RoiManager mutations on the EDT — the manager
                        // window may already be painted from a previous run,
                        // and concurrent writes from a worker thread crash
                        // the FlatLaf list UI with an AIOOBE.
                        runOnEdt(() -> {
                            if (wipeRm) {
                                rm.reset();
                                originalImage.setOverlay(null);
                            }
                            rm.runCommand("Open", zipPath);
                            refreshOverlay(originalImage, rm);
                            roiCountHolder[0] = rm.getCount();
                        });
                        installKeyListener(originalImage);
                    }
                    int roiCount = roiCountHolder[0];

                    final int roiCountFinal = roiCount;
                    final int resultFinal = result;
                    SwingUtilities.invokeLater(() -> {
                        if (resultFinal > 0) {
                            status.setText("Done — " + roiCountFinal
                                + " ROIs. Use D/A/M keys.");
                        } else {
                            status.setText("Segmentation failed — see Log.");
                        }
                        runButton.setEnabled(true);
                        batchButton.setEnabled(true);
                    });
                } catch (Exception ex) {
                    IJ.log("ERROR: " + ex.getMessage());
                    SwingUtilities.invokeLater(() -> {
                        status.setText("Error — see Log.");
                        runButton.setEnabled(true);
                        batchButton.setEnabled(true);
                    });
                }
            }).start();
        });

        // ── Batch button ──
        batchButton.addActionListener(e -> {
            // Prompt for input folder
            JFileChooser inputChooser = new JFileChooser();
            inputChooser.setDialogTitle("Select Input Folder (TIFF images)");
            inputChooser.setFileSelectionMode(JFileChooser.FILES_AND_DIRECTORIES);
            if (inputChooser.showOpenDialog(frame) != JFileChooser.APPROVE_OPTION) return;
            File inputSelection = inputChooser.getSelectedFile();
            // If the user picked a file instead of a folder, fall back to its parent.
            File inputFolder = inputSelection.isDirectory()
                ? inputSelection
                : inputSelection.getParentFile();
            if (inputFolder == null || !inputFolder.isDirectory()) {
                JOptionPane.showMessageDialog(frame,
                    "Please select a folder containing TIFF images.",
                    "Invalid selection", JOptionPane.WARNING_MESSAGE);
                return;
            }

            // Prompt for output folder
            JFileChooser outputChooser = new JFileChooser(inputFolder.getParentFile());
            outputChooser.setDialogTitle("Select Output Folder");
            outputChooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            if (outputChooser.showOpenDialog(frame) != JFileChooser.APPROVE_OPTION) return;
            File outputFolder = outputChooser.getSelectedFile();

            runButton.setEnabled(false);
            batchButton.setEnabled(false);
            status.setText("Batch starting...");

            new Thread(() -> {
                int result = runBatch(inputFolder, outputFolder, status);
                SwingUtilities.invokeLater(() -> {
                    status.setText("Batch complete: " + result + " images processed.");
                    runButton.setEnabled(true);
                    batchButton.setEnabled(true);
                });
            }).start();
        });

        // ── Load Previous button ──
        // Rebuilds QCRecords from existing ROI zips + measurement CSVs and
        // pops the QC table, skipping Cellpose entirely. Lets you iterate on
        // the QC / gallery UI without waiting through another batch.
        loadButton.addActionListener(e -> {
            JFileChooser inputChooser = new JFileChooser();
            inputChooser.setDialogTitle("Select Original Input Folder (TIFF images)");
            inputChooser.setFileSelectionMode(JFileChooser.FILES_AND_DIRECTORIES);
            if (inputChooser.showOpenDialog(frame) != JFileChooser.APPROVE_OPTION) return;
            File inputSel = inputChooser.getSelectedFile();
            File inputFolder = inputSel.isDirectory() ? inputSel : inputSel.getParentFile();
            if (inputFolder == null || !inputFolder.isDirectory()) {
                JOptionPane.showMessageDialog(frame,
                    "Please select a folder containing the original TIFF images.",
                    "Invalid selection", JOptionPane.WARNING_MESSAGE);
                return;
            }

            JFileChooser outputChooser = new JFileChooser(inputFolder.getParentFile());
            outputChooser.setDialogTitle("Select Previous Output Folder");
            outputChooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            if (outputChooser.showOpenDialog(frame) != JFileChooser.APPROVE_OPTION) return;
            File outputFolder = outputChooser.getSelectedFile();

            runButton.setEnabled(false);
            batchButton.setEnabled(false);
            loadButton.setEnabled(false);
            status.setText("Loading previous batch...");

            new Thread(() -> {
                int result = loadPreviousBatch(inputFolder, outputFolder, status);
                SwingUtilities.invokeLater(() -> {
                    status.setText("Loaded " + result + " records from previous batch.");
                    runButton.setEnabled(true);
                    batchButton.setEnabled(true);
                    loadButton.setEnabled(true);
                });
            }).start();
        });

        // ── Replay from Log button ──
        // Parse a run_log.yaml, apply its SegmentationConfig + QC threshold
        // to the current session, resolve the listed input files against a
        // user-chosen base folder, and re-run the batch pipeline with
        // runMode="replay".
        replayButton.addActionListener(e -> {
            JFileChooser yamlChooser = new JFileChooser();
            yamlChooser.setDialogTitle("Select run_log.yaml");
            yamlChooser.setFileSelectionMode(JFileChooser.FILES_ONLY);
            if (yamlChooser.showOpenDialog(frame) != JFileChooser.APPROVE_OPTION) return;
            File yamlFile = yamlChooser.getSelectedFile();

            final ReplayPlan plan;
            try {
                plan = parseRunLog(yamlFile);
            } catch (Exception ex) {
                IJ.log("Replay: YAML parse failed — " + ex.getMessage());
                JOptionPane.showMessageDialog(frame,
                    "Failed to parse YAML:\n" + ex.getMessage(),
                    "Parse error", JOptionPane.ERROR_MESSAGE);
                return;
            }

            if (plan.inputFilenames.isEmpty()) {
                JOptionPane.showMessageDialog(frame,
                    "No input filenames found in the log — nothing to replay.",
                    "Empty log", JOptionPane.WARNING_MESSAGE);
                return;
            }

            // Ask for base input folder (log stores filenames only).
            JFileChooser inputChooser = new JFileChooser(yamlFile.getParentFile());
            inputChooser.setDialogTitle("Select Folder Containing the Original Input TIFFs");
            inputChooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            if (inputChooser.showOpenDialog(frame) != JFileChooser.APPROVE_OPTION) return;
            File inputFolder = inputChooser.getSelectedFile();

            // Resolve filenames against the chosen folder; collect any misses.
            List<File> resolved = new ArrayList<>();
            List<String> missing = new ArrayList<>();
            for (String name : plan.inputFilenames) {
                File f = new File(inputFolder, name);
                if (f.isFile()) resolved.add(f);
                else missing.add(name);
            }

            if (!missing.isEmpty()) {
                int show = Math.min(missing.size(), 10);
                StringBuilder msg = new StringBuilder();
                msg.append("Missing ").append(missing.size()).append(" / ")
                   .append(plan.inputFilenames.size()).append(" files:\n  ");
                for (int i = 0; i < show; i++) {
                    if (i > 0) msg.append("\n  ");
                    msg.append(missing.get(i));
                }
                if (missing.size() > show) {
                    msg.append("\n  ... and ").append(missing.size() - show).append(" more");
                }
                msg.append("\n\nContinue with the ").append(resolved.size())
                   .append(" file(s) that were found?");
                int choice = JOptionPane.showConfirmDialog(frame, msg.toString(),
                    "Missing input files",
                    JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE);
                if (choice != JOptionPane.OK_OPTION) return;
            }
            if (resolved.isEmpty()) {
                JOptionPane.showMessageDialog(frame,
                    "No input files could be resolved — aborting replay.",
                    "Nothing to do", JOptionPane.WARNING_MESSAGE);
                return;
            }

            // Output folder for replay — do NOT default to the original, to
            // avoid clobbering the fresh run's outputs.
            JFileChooser outputChooser = new JFileChooser(inputFolder.getParentFile());
            outputChooser.setDialogTitle("Select Output Folder for Replay");
            outputChooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            if (outputChooser.showOpenDialog(frame) != JFileChooser.APPROVE_OPTION) return;
            File outputFolder = outputChooser.getSelectedFile();

            // Apply the parsed config to this session's live state. The batch
            // pipeline reads from segConfig + qcThreshold, so mutating them is
            // all we need — runBatchOnFiles will pick up the new values.
            segConfig.modelName         = plan.cfg.modelName;
            segConfig.modelType         = plan.cfg.modelType;
            segConfig.diameter          = plan.cfg.diameter;
            segConfig.minSize           = plan.cfg.minSize;
            segConfig.flowThreshold     = plan.cfg.flowThreshold;
            segConfig.cellprobThreshold = plan.cfg.cellprobThreshold;
            segConfig.channelMode       = plan.cfg.channelMode;
            if (plan.zThreshold != null) {
                qcThreshold = plan.zThreshold;
                sensSlider.setValue((int) Math.round(plan.zThreshold * 10));
            }

            IJ.log("═══════════════════════════════════════════");
            IJ.log("Replaying batch from: " + yamlFile.getAbsolutePath());
            IJ.log(String.format(
                "Loaded config: model=%s/%s diameter=%.2f min_size=%d "
                + "flow=%.2f cellprob=%.2f channel=%s qc_z=%.2f",
                segConfig.modelName, segConfig.modelType, segConfig.diameter,
                segConfig.minSize, segConfig.flowThreshold,
                segConfig.cellprobThreshold, segConfig.channelMode, qcThreshold));
            IJ.log("Resolved " + resolved.size() + " / "
                + plan.inputFilenames.size() + " input file(s)");
            IJ.log("═══════════════════════════════════════════");

            File[] files = resolved.toArray(new File[0]);
            Arrays.sort(files);

            runButton.setEnabled(false);
            batchButton.setEnabled(false);
            loadButton.setEnabled(false);
            replayButton.setEnabled(false);
            status.setText("Replay starting...");

            new Thread(() -> {
                int result = runBatchOnFiles(files, outputFolder, status, "replay");
                QCSummary newSummary = lastSummary;
                int newTotal = lastTotalImages;
                SwingUtilities.invokeLater(() -> {
                    status.setText("Replay complete: " + result + " images processed.");
                    runButton.setEnabled(true);
                    batchButton.setEnabled(true);
                    loadButton.setEnabled(true);
                    replayButton.setEnabled(true);
                    showReplayComparison(frame, plan, newTotal, newSummary);
                });
            }).start();
        });

        frame.setVisible(true);
    }

    // ── Batch processing ──────────────────────────────────────────────

    /**
     * Processes all .tif/.tiff files in inputFolder.
     * For each image: segment → ROIs → save ROI zip + measurements CSV.
     * Returns the number of successfully processed images.
     */
    private int runBatch(File inputFolder, File outputFolder, JLabel status) {
        File[] tiffFiles = inputFolder.listFiles((dir, name) -> {
            String lower = name.toLowerCase();
            return lower.endsWith(".tif") || lower.endsWith(".tiff");
        });

        if (tiffFiles == null || tiffFiles.length == 0) {
            IJ.log("Batch: no .tif/.tiff files found in " + inputFolder.getAbsolutePath());
            return 0;
        }

        Arrays.sort(tiffFiles);
        return runBatchOnFiles(tiffFiles, outputFolder, status, "fresh");
    }

    /**
     * Core batch pipeline. Takes a pre-resolved file list so callers can drive
     * it from enumeration ({@link #runBatch}) or from a parsed run_log.yaml
     * ({@link #parseRunLog} + replay). {@code runMode} is stamped into the
     * generated run_log.yaml.
     */
    private int runBatchOnFiles(File[] tiffFiles, File outputFolder, JLabel status, String runMode) {
        int total = tiffFiles.length;
        int success = 0;
        List<QCRecord> qcRecords = new ArrayList<>();

        outputFolder.mkdirs();

        IJ.log("═══════════════════════════════════════════");
        IJ.log("Batch (" + runMode + "): " + total + " images");
        IJ.log("Output: " + outputFolder.getAbsolutePath());
        IJ.log("═══════════════════════════════════════════");

        for (int i = 0; i < total; i++) {
            File inputFile = tiffFiles[i];
            String baseName = inputFile.getName().replaceAll("(?i)\\.tiff?$", "");

            String progressMsg = "Processing " + (i + 1) + " / " + total + ": " + inputFile.getName();
            IJ.log("── " + progressMsg);
            SwingUtilities.invokeLater(() -> status.setText(progressMsg));

            try {
                // Output paths for this image
                File maskFile = new File(outputFolder, baseName + "_mask.tif");
                File roiFile  = new File(outputFolder, baseName + "_ROIs.zip");
                File csvFile  = new File(outputFolder, baseName + "_measurements.csv");

                // 1. Run Python segmentation (input is already a TIFF on disk)
                runPython(inputFile.getAbsolutePath(), maskFile.getAbsolutePath(), segConfig);

                // 2. Open the original image to associate ROIs with it
                ImagePlus imp = IJ.openImage(inputFile.getAbsolutePath());
                if (imp == null) {
                    throw new RuntimeException("Failed to open: " + inputFile.getName());
                }
                imp.show();

                // 3. Load mask → ROIs
                int roiCount = loadMaskAndCreateROIs(maskFile.getAbsolutePath(), imp);

                // 4. Save ROIs as zip
                RoiManager rm = RoiManager.getInstance();
                if (rm != null && rm.getCount() > 0) {
                    rm.runCommand("Save", roiFile.getAbsolutePath());
                    IJ.log("  ROIs saved: " + roiFile.getName());
                }

                // 5. Measure and save CSV
                if (rm != null && rm.getCount() > 0) {
                    saveMeasurements(imp, rm, csvFile);
                    IJ.log("  Measurements saved: " + csvFile.getName());
                }

                // 5b. Collect QC stats for this image
                QCRecord rec = new QCRecord();
                rec.filename = inputFile.getName();
                rec.imagePath = inputFile.getAbsolutePath();
                rec.roiZipPath = roiFile.getAbsolutePath();
                rec.imageArea = (double) imp.getWidth() * imp.getHeight();
                rec.cellCount = (rm != null) ? rm.getCount() : 0;
                double sumArea = 0.0, maxArea = 0.0;
                if (rm != null) {
                    for (int j = 0; j < rm.getCount(); j++) {
                        Roi r = rm.getRoi(j);
                        imp.setRoi(r);
                        double a = imp.getProcessor().getStatistics().area;
                        sumArea += a;
                        if (a > maxArea) maxArea = a;
                    }
                    imp.deleteRoi();
                }
                rec.avgArea = rec.cellCount > 0 ? sumArea / rec.cellCount : 0.0;
                rec.maxArea = maxArea;
                qcRecords.add(rec);

                IJ.log("  Done — " + roiCount + " ROIs.");
                success++;

                // 6. Clean up — aggressive teardown to keep large batches
                //    from leaking ImagePlus / ROI state across iterations.
                //    RoiManager and ImagePlus overlay are Swing-backed, so
                //    mutate them on the EDT to avoid racing the repaint.
                final ImagePlus impForEdt = imp;
                final RoiManager rmForEdt = rm;
                final boolean wipeRm = clearRoiOnRun;
                runOnEdt(() -> {
                    impForEdt.setOverlay(null);
                    if (wipeRm && rmForEdt != null) rmForEdt.reset();
                });
                imp.changes = false;
                imp.close();
                System.gc();

                Runtime rt = Runtime.getRuntime();
                long usedMB = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);
                long maxMB  = rt.maxMemory() / (1024 * 1024);
                IJ.log(String.format("  Memory: %d / %d MB", usedMB, maxMB));

            } catch (Exception ex) {
                IJ.log("  FAILED: " + ex.getMessage());
                // Continue with next image
            }
        }

        IJ.log("═══════════════════════════════════════════");
        IJ.log("Batch complete: " + success + " / " + total + " images processed.");
        IJ.log("Output folder: " + outputFolder.getAbsolutePath());
        IJ.log("═══════════════════════════════════════════");

        // Run QC pass + show interactive table. Snapshot the threshold before
        // runQC so the log records the same value runQC used internally.
        double thresholdUsed = qcThreshold;
        QCSummary summary = runQC(qcRecords);
        lastSummary = summary;
        lastTotalImages = qcRecords.size();

        // Write reproducibility log
        try {
            writeRunLog(outputFolder, qcRecords, summary, thresholdUsed, segConfig, runMode);
        } catch (Exception ex) {
            IJ.log("Warning: failed to write run log — " + ex.getMessage());
        }

        return success;
    }

    // ── Load previous batch (no segmentation) ─────────────────────────

    /**
     * Rebuilds a {@code List<QCRecord>} from a previously saved output folder
     * and runs the QC pass on it — without calling Cellpose.
     *
     * For each TIFF in {@code inputFolder}, looks for a matching
     * {@code <base>_ROIs.zip} and {@code <base>_measurements.csv} in
     * {@code outputFolder}. Per-ROI areas are read from the CSV (fast), and
     * the image is opened briefly only to read its dimensions for
     * {@code imageArea}. Records without a ROI zip are skipped with a log note.
     *
     * Triggers {@link #runQC} at the end, so the QC table + gallery work
     * exactly as after a fresh batch.
     */
    private int loadPreviousBatch(File inputFolder, File outputFolder, JLabel status) {
        File[] tiffFiles = inputFolder.listFiles((dir, name) -> {
            String lower = name.toLowerCase();
            return lower.endsWith(".tif") || lower.endsWith(".tiff");
        });

        if (tiffFiles == null || tiffFiles.length == 0) {
            IJ.log("Load: no .tif/.tiff files found in " + inputFolder.getAbsolutePath());
            return 0;
        }

        Arrays.sort(tiffFiles);
        int total = tiffFiles.length;
        List<QCRecord> qcRecords = new ArrayList<>();

        IJ.log("═══════════════════════════════════════════");
        IJ.log("Load previous batch: " + total + " candidate images");
        IJ.log("Input:  " + inputFolder.getAbsolutePath());
        IJ.log("Output: " + outputFolder.getAbsolutePath());
        IJ.log("═══════════════════════════════════════════");

        for (int i = 0; i < total; i++) {
            File inputFile = tiffFiles[i];
            String baseName = inputFile.getName().replaceAll("(?i)\\.tiff?$", "");
            File roiFile = new File(outputFolder, baseName + "_ROIs.zip");
            File csvFile = new File(outputFolder, baseName + "_measurements.csv");

            if (!roiFile.exists()) {
                IJ.log("Skip (no ROI zip): " + inputFile.getName());
                continue;
            }

            String progressMsg = "Loading " + (i + 1) + " / " + total + ": " + inputFile.getName();
            SwingUtilities.invokeLater(() -> status.setText(progressMsg));

            try {
                QCRecord rec = new QCRecord();
                rec.filename = inputFile.getName();
                rec.imagePath = inputFile.getAbsolutePath();
                rec.roiZipPath = roiFile.getAbsolutePath();

                // Open image briefly for dimensions only.
                ImagePlus imp = IJ.openImage(inputFile.getAbsolutePath());
                if (imp == null) {
                    IJ.log("  Failed to open: " + inputFile.getName());
                    continue;
                }
                rec.imageArea = (double) imp.getWidth() * imp.getHeight();
                imp.close();

                // Per-ROI areas come from the saved CSV — no re-measuring.
                double[] areas = readAreasFromCsv(csvFile);
                rec.cellCount = areas.length;
                double sum = 0.0, max = 0.0;
                for (double a : areas) {
                    sum += a;
                    if (a > max) max = a;
                }
                rec.avgArea = areas.length > 0 ? sum / areas.length : 0.0;
                rec.maxArea = max;

                qcRecords.add(rec);
                IJ.log("  Loaded: " + inputFile.getName() + " — " + areas.length + " ROIs");
            } catch (Exception ex) {
                IJ.log("  FAILED: " + inputFile.getName() + " — " + ex.getMessage());
            }
        }

        IJ.log("═══════════════════════════════════════════");
        IJ.log("Load complete: " + qcRecords.size() + " / " + total + " records loaded.");
        IJ.log("═══════════════════════════════════════════");

        double thresholdUsed = qcThreshold;
        QCSummary summary = runQC(qcRecords);

        // Write a replay log — distinct filename so the original fresh-run log
        // is preserved for provenance.
        try {
            writeRunLog(outputFolder, qcRecords, summary, thresholdUsed, segConfig, "replay");
        } catch (Exception ex) {
            IJ.log("Warning: failed to write replay log — " + ex.getMessage());
        }

        return qcRecords.size();
    }

    /**
     * Parses ROI areas from a ResultsTable-style CSV saved by
     * {@link #saveMeasurements}. Looks up the "Area" column by header name
     * (position is not guaranteed — ResultsTable can prepend a counter column
     * depending on settings), skips malformed rows silently.
     */
    private static double[] readAreasFromCsv(File csvFile) throws IOException {
        if (!csvFile.exists()) return new double[0];

        List<Double> areas = new ArrayList<>();
        try (BufferedReader br = new BufferedReader(new FileReader(csvFile))) {
            String header = br.readLine();
            if (header == null) return new double[0];

            String[] cols = header.split(",");
            int areaCol = -1;
            for (int i = 0; i < cols.length; i++) {
                String c = cols[i].replace("\"", "").trim();
                if ("Area".equalsIgnoreCase(c)) { areaCol = i; break; }
            }
            if (areaCol < 0) {
                IJ.log("  CSV has no 'Area' column — header: " + header);
                return new double[0];
            }

            String line;
            while ((line = br.readLine()) != null) {
                String[] parts = line.split(",");
                if (parts.length > areaCol) {
                    try {
                        areas.add(Double.parseDouble(parts[areaCol].replace("\"", "").trim()));
                    } catch (NumberFormatException ignored) { /* skip bad row */ }
                }
            }
        }

        double[] out = new double[areas.size()];
        for (int i = 0; i < areas.size(); i++) out[i] = areas.get(i);
        return out;
    }

    // ── Reproducibility run log ───────────────────────────────────────

    /**
     * Writes a {@code run_log.yaml} into {@code outputFolder} capturing
     * everything needed to reproduce the batch: timestamp, model settings,
     * QC threshold, environment, inputs, outputs, and per-record results.
     *
     * The YAML is built by hand — no third-party library — because the
     * structure is small and flat, and pulling in snakeyaml would blow up
     * the plugin JAR for no real benefit. All string values are double-quoted
     * with JSON-style escaping so paths with spaces or colons parse cleanly.
     *
     * Notes:
     *  - Model parameters reflect the current defaults in segment.py. If you
     *    change those in Python, update the writer here too.
     *  - Device is always CPU because segment.py currently hardcodes
     *    {@code gpu=False}.
     *  - Python version is best-effort (captured via {@code python --version}).
     */
    private void writeRunLog(File outputFolder, List<QCRecord> records,
                             QCSummary summary, double zThreshold,
                             SegmentationConfig cfg, String runMode) throws IOException {
        LocalDateTime nowLocal = LocalDateTime.now();
        Instant nowInstant = Instant.now();
        String timestampLocal = nowLocal.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        String timestampUtc = nowInstant.atOffset(ZoneOffset.UTC)
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        String runId = nowLocal.format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));

        String pyPath = pythonPath;
        String pythonVersion = getPythonVersion(pyPath);
        String scriptPath = projectRoot + "/python_backend/segment.py";
        String scriptMtime = getFileMtime(scriptPath);
        String fijiVersion = getFijiVersion();

        StringBuilder sb = new StringBuilder();
        sb.append("# Smart Segmentation — batch run log\n");
        sb.append("# Generated automatically; edit at your own risk.\n\n");

        sb.append("run:\n");
        sb.append("  timestamp_local: ").append(yq(timestampLocal)).append("\n");
        sb.append("  timestamp_utc: ").append(yq(timestampUtc)).append("\n");
        sb.append("  run_id: ").append(yq(runId)).append("\n");
        sb.append("  run_mode: ").append(yq(runMode == null ? "unknown" : runMode)).append("\n");
        sb.append("  plugin_version: ").append(yq(PLUGIN_VERSION)).append("\n");
        sb.append("  fiji_version: ").append(yq(fijiVersion)).append("\n\n");

        sb.append("model:\n");
        sb.append("  name: ").append(yq(cfg.modelName)).append("\n");
        sb.append("  type: ").append(yq(cfg.modelType)).append("\n");
        sb.append(String.format("  diameter: %.2f%n", cfg.diameter));
        sb.append("  min_size: ").append(cfg.minSize).append("\n");
        sb.append(String.format("  flow_threshold: %.2f%n", cfg.flowThreshold));
        sb.append(String.format("  cellprob_threshold: %.2f%n", cfg.cellprobThreshold));
        sb.append("  channel_mode: ").append(yq(cfg.channelMode)).append("\n\n");

        sb.append("qc:\n");
        sb.append("  z_threshold: ").append(String.format("%.2f", zThreshold)).append("\n");
        sb.append("  warn_threshold: ").append(String.format("%.2f", WARN_Z_THRESHOLD)).append("\n");
        sb.append("  blob_area_fraction: 0.50\n\n");

        sb.append("environment:\n");
        sb.append("  python_path: ").append(yq(pyPath)).append("\n");
        sb.append("  python_version: ").append(yq(pythonVersion)).append("\n");
        sb.append("  script_path: ").append(yq(scriptPath)).append("\n");
        sb.append("  script_mtime: ").append(yq(scriptMtime)).append("\n");
        sb.append("  device: CPU\n");
        sb.append("  os: ").append(yq(System.getProperty("os.name", "unknown")
            + " " + System.getProperty("os.version", ""))).append("\n");
        sb.append("  java_version: ").append(yq(System.getProperty("java.version", "unknown"))).append("\n\n");

        sb.append("results:\n");
        sb.append("  total_images: ").append(records.size()).append("\n");
        sb.append("  flagged_count: ").append(summary.flaggedCount).append("\n");
        sb.append("  warning_count: ").append(summary.warnCount).append("\n");
        sb.append(String.format("  mean_cell_count: %.2f%n", summary.meanCount));
        sb.append(String.format("  std_cell_count: %.2f%n", summary.stdCount));
        sb.append(String.format("  mean_avg_area: %.2f%n", summary.meanArea));
        sb.append(String.format("  std_avg_area: %.2f%n%n", summary.stdArea));

        sb.append("inputs:\n");
        for (QCRecord r : records) {
            sb.append("  - ").append(yq(r.filename)).append("\n");
        }
        sb.append("\n");

        sb.append("outputs:\n");
        for (QCRecord r : records) {
            String base = r.filename.replaceAll("(?i)\\.tiff?$", "");
            String maskPath = new File(outputFolder, base + "_mask.tif").getAbsolutePath();
            String roiPath  = r.roiZipPath != null ? r.roiZipPath : "";
            String csvPath  = new File(outputFolder, base + "_measurements.csv").getAbsolutePath();
            sb.append("  - filename: ").append(yq(r.filename)).append("\n");
            sb.append("    mask: ").append(yq(maskPath)).append("\n");
            sb.append("    roi_zip: ").append(yq(roiPath)).append("\n");
            sb.append("    csv: ").append(yq(csvPath)).append("\n");
            sb.append("    cell_count: ").append(r.cellCount).append("\n");
            sb.append(String.format("    avg_area: %.2f%n", r.avgArea));
            sb.append(String.format("    max_area: %.2f%n", r.maxArea));
            sb.append(String.format("    z_count: %.3f%n", r.zCount));
            sb.append(String.format("    z_area: %.3f%n", r.zArea));
            sb.append("    tier: ").append(yq(r.tier == null ? "OK" : r.tier)).append("\n");
            sb.append("    status: ").append(yq(r.status == null ? "OK" : r.status)).append("\n");
        }

        String logName = "replay".equals(runMode)
            ? "run_log_replay_" + runId + ".yaml"
            : "run_log.yaml";
        File logFile = new File(outputFolder, logName);
        try (FileWriter fw = new FileWriter(logFile)) {
            fw.write(sb.toString());
        }

        // Validation: confirm the file actually landed and has content.
        if (logFile.exists() && logFile.length() > 0) {
            IJ.log("Run log written: " + logFile.getAbsolutePath()
                + " (" + logFile.length() + " bytes)");
        } else {
            IJ.log("Warning: run log missing or empty after write: "
                + logFile.getAbsolutePath());
        }
    }

    // ── Replay: YAML parsing ──────────────────────────────────────────

    /**
     * Minimal parsed view of a run_log.yaml — only what replay actually needs.
     * Unknown/missing keys fall back to the {@link SegmentationConfig} defaults
     * and {@code zThreshold = null}, so a partially filled log still replays.
     */
    static class ReplayPlan {
        SegmentationConfig cfg = new SegmentationConfig();
        Double zThreshold;                          // null if qc.z_threshold absent
        List<String> inputFilenames = new ArrayList<>();
        // Original run's results — used for post-replay comparison.
        // All nullable so a partial/older log still replays.
        Integer origTotalImages;
        Integer origFlaggedCount;
        Double  origMeanCount;
    }

    /**
     * Parse a run_log.yaml produced by {@link #writeRunLog}. This is a
     * deliberately minimal parser tailored to the flat, two-space-indented
     * structure we emit: a handful of top-level sections ({@code model},
     * {@code qc}, {@code inputs}, …) whose children are either {@code key:
     * value} scalars or {@code - value} list items. No nested maps, no block
     * scalars, no anchors — so a line-by-line state machine is enough and we
     * avoid pulling in snakeyaml.
     *
     * Strategy:
     *   1. Track the current top-level section by watching for unindented
     *      {@code name:} lines.
     *   2. For indented lines, pick scalar vs. list based on whether the
     *      trimmed line starts with {@code - }.
     *   3. Strip JSON-style double quoting (matches {@code yq()}'s output).
     *
     * Robustness: unknown keys are ignored, malformed numbers fall back to the
     * config defaults, and comments ({@code #}) are stripped before parsing.
     */
    private static ReplayPlan parseRunLog(File yamlFile) throws IOException {
        ReplayPlan plan = new ReplayPlan();
        String section = "";

        try (BufferedReader br = new BufferedReader(new FileReader(yamlFile))) {
            String raw;
            while ((raw = br.readLine()) != null) {
                // Strip trailing comment; keep quoted-string content intact
                // enough for our simple values (no '#' in our emitted paths).
                int hash = raw.indexOf('#');
                String line = hash >= 0 ? raw.substring(0, hash) : raw;
                if (line.trim().isEmpty()) continue;

                // Top-level section header: no leading whitespace + ends with ':'
                if (!Character.isWhitespace(line.charAt(0))) {
                    String t = line.trim();
                    if (t.endsWith(":")) {
                        section = t.substring(0, t.length() - 1);
                        continue;
                    }
                }

                String trimmed = line.trim();

                // List item — only `inputs:` matters for replay.
                if (trimmed.startsWith("- ")) {
                    if ("inputs".equals(section)) {
                        plan.inputFilenames.add(unquoteYaml(trimmed.substring(2).trim()));
                    }
                    continue;
                }

                // key: value scalar
                int colon = trimmed.indexOf(':');
                if (colon < 0) continue;
                String key = trimmed.substring(0, colon).trim();
                String val = unquoteYaml(trimmed.substring(colon + 1).trim());
                if (val.isEmpty()) continue;

                if ("model".equals(section)) {
                    switch (key) {
                        case "name":               plan.cfg.modelName = val; break;
                        case "type":               plan.cfg.modelType = val; break;
                        case "diameter":           plan.cfg.diameter = parseDoubleOr(val, plan.cfg.diameter); break;
                        case "min_size":           plan.cfg.minSize = parseIntOr(val, plan.cfg.minSize); break;
                        case "flow_threshold":     plan.cfg.flowThreshold = parseDoubleOr(val, plan.cfg.flowThreshold); break;
                        case "cellprob_threshold": plan.cfg.cellprobThreshold = parseDoubleOr(val, plan.cfg.cellprobThreshold); break;
                        case "channel_mode":       plan.cfg.channelMode = val; break;
                        default: /* ignore unknown */
                    }
                } else if ("qc".equals(section)) {
                    if ("z_threshold".equals(key)) {
                        try { plan.zThreshold = Double.parseDouble(val); }
                        catch (NumberFormatException ignored) { /* leave null */ }
                    }
                } else if ("results".equals(section)) {
                    switch (key) {
                        case "total_images":
                            try { plan.origTotalImages = Integer.parseInt(val); }
                            catch (NumberFormatException ignored) {}
                            break;
                        case "flagged_count":
                            try { plan.origFlaggedCount = Integer.parseInt(val); }
                            catch (NumberFormatException ignored) {}
                            break;
                        case "mean_cell_count":
                            try { plan.origMeanCount = Double.parseDouble(val); }
                            catch (NumberFormatException ignored) {}
                            break;
                        default: /* ignore */
                    }
                }
                // Other sections (run, environment, results, outputs) are
                // informational only — replay doesn't need them.
            }
        }
        return plan;
    }

    /**
     * Compare the original run's summary (from the parsed log) with the new
     * replay summary, and show the deltas in a dialog + log. Missing original
     * fields render as "n/a" so an older log doesn't break the dialog.
     */
    private static void showReplayComparison(JFrame parent, ReplayPlan plan,
                                             int newTotal, QCSummary newSummary) {
        if (newSummary == null) return;

        String totalRow   = formatDeltaInt(plan.origTotalImages,  newTotal);
        String flaggedRow = formatDeltaInt(plan.origFlaggedCount, newSummary.flaggedCount);
        String meanRow    = formatDeltaDouble(plan.origMeanCount, newSummary.meanCount);

        String text =
              "total_images:    " + totalRow   + "\n"
            + "flagged_count:   " + flaggedRow + "\n"
            + "mean_cell_count: " + meanRow;

        IJ.log("── Replay comparison ──");
        for (String line : text.split("\n")) IJ.log("  " + line);

        JOptionPane.showMessageDialog(parent,
            "Replay vs. original:\n\n" + text,
            "Replay comparison", JOptionPane.INFORMATION_MESSAGE);
    }

    private static String formatDeltaInt(Integer orig, int now) {
        if (orig == null) return "n/a → " + now;
        int delta = now - orig;
        return orig + " → " + now + "  (" + (delta >= 0 ? "+" : "") + delta + ")";
    }

    private static String formatDeltaDouble(Double orig, double now) {
        if (orig == null) return String.format("n/a → %.2f", now);
        double delta = now - orig;
        return String.format("%.2f → %.2f  (%s%.2f)",
            orig, now, delta >= 0 ? "+" : "", delta);
    }

    /**
     * Reverse of {@link #yq}: if the value is wrapped in double quotes, strip
     * them and undo JSON-style escapes. Unquoted values pass through.
     */
    private static String unquoteYaml(String s) {
        if (s.length() >= 2 && s.charAt(0) == '"' && s.charAt(s.length() - 1) == '"') {
            String inner = s.substring(1, s.length() - 1);
            StringBuilder out = new StringBuilder(inner.length());
            for (int i = 0; i < inner.length(); i++) {
                char c = inner.charAt(i);
                if (c == '\\' && i + 1 < inner.length()) {
                    char n = inner.charAt(++i);
                    switch (n) {
                        case '"':  out.append('"');  break;
                        case '\\': out.append('\\'); break;
                        case 'n':  out.append('\n'); break;
                        case 'r':  out.append('\r'); break;
                        case 't':  out.append('\t'); break;
                        default:   out.append(n);
                    }
                } else {
                    out.append(c);
                }
            }
            return out.toString();
        }
        return s;
    }

    private static double parseDoubleOr(String s, double fallback) {
        try { return Double.parseDouble(s); } catch (NumberFormatException e) { return fallback; }
    }

    private static int parseIntOr(String s, int fallback) {
        try { return Integer.parseInt(s); } catch (NumberFormatException e) { return fallback; }
    }

    /** Best-effort file-mtime reader. Returns "unknown" on any failure. */
    private static String getFileMtime(String path) {
        try {
            File f = new File(path);
            if (!f.exists()) return "unknown";
            return Instant.ofEpochMilli(f.lastModified())
                .atOffset(ZoneOffset.UTC)
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        } catch (Exception e) {
            return "unknown";
        }
    }

    /** Best-effort Fiji/ImageJ version via {@code ij.ImageJ.VERSION}. */
    private static String getFijiVersion() {
        try {
            return ij.ImageJ.VERSION != null ? ij.ImageJ.VERSION : "unknown";
        } catch (Throwable e) {
            return "unknown";
        }
    }

    /**
     * YAML string quoting — double-quoted flow scalar with JSON-style escaping.
     * Always wraps in quotes so we never have to reason about which YAML
     * reserved chars might be in the value (colons in timestamps, slashes
     * in paths, etc.).
     */
    private static String yq(String s) {
        if (s == null) return "\"\"";
        StringBuilder out = new StringBuilder(s.length() + 2);
        out.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':  out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\n': out.append("\\n");  break;
                case '\r': out.append("\\r");  break;
                case '\t': out.append("\\t");  break;
                default:
                    if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
                    else out.append(c);
            }
        }
        out.append('"');
        return out.toString();
    }

    /**
     * Best-effort {@code python --version} capture. Returns "unknown" on any
     * failure so a dodgy Python install never aborts the log write.
     */
    private static String getPythonVersion(String pythonPath) {
        if (!new File(pythonPath).exists()) return "unknown";
        try {
            ProcessBuilder pb = new ProcessBuilder(pythonPath, "--version");
            pb.redirectErrorStream(true);
            Process p = pb.start();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(p.getInputStream()))) {
                String line = br.readLine();
                p.waitFor();
                return line != null ? line.trim() : "unknown";
            }
        } catch (Exception e) {
            return "unknown";
        }
    }

    // ── QC / anomaly detection ────────────────────────────────────────

    /**
     * Per-image stats + anomaly flags collected during batch.
     * Package-private so unit tests in the same package can construct instances
     * without reflection.
     */
    static class QCRecord {
        String filename;
        String imagePath;
        String roiZipPath;
        int cellCount;
        double avgArea;
        double maxArea;
        double imageArea;
        double zCount;
        double zArea;
        /** Human-readable flag reasons, comma-joined, or "OK". Used for display. */
        String status;
        /** Tier: "OK", "WARNING", or "FLAGGED". Drives table coloring + summary. */
        String tier;
    }

    /** Batch-level summary returned by {@link #computeQCFlags}. */
    static class QCSummary {
        double meanCount;
        double stdCount;
        double meanArea;
        double stdArea;
        int flaggedCount;
        int warnCount;
    }

    /** Below-threshold but still suspicious: rows where |z| exceeds this become WARNING. */
    static final double WARN_Z_THRESHOLD = 1.2;

    /**
     * Pure function — no ImageJ, no Swing, no I/O.
     *
     * Computes batch mean/std for cell count and avg area, then assigns each
     * record a {@code status} string (flag reasons), a {@code tier}
     * ({@code "OK"}, {@code "WARNING"}, or {@code "FLAGGED"}), and z-scores.
     *
     * Rules (T = {@code zThreshold}, W = {@link #WARN_Z_THRESHOLD} = 1.2):
     *   cellCount == 0                       → FLAGGED, "No Cells Detected"
     *   |z_count| > T                        → FLAGGED, "Count Outlier"
     *   W < |z_count| <= T                   → WARNING, "Count Warning"
     *   |z_area|  > T                        → FLAGGED, "Size Outlier"
     *   W < |z_area|  <= T                   → WARNING, "Size Warning"
     *   maxArea > 0.5 * imageArea            → FLAGGED, "Mask Explosion"
     *
     * A record can accumulate multiple reasons. If any reason is a hard flag,
     * the tier is FLAGGED even if other reasons are only warnings.
     *
     * Edge cases:
     *   - empty list: returns a zeroed summary, no mutation
     *   - std == 0: z-scores are set to 0.0, so only the zero-cell and
     *     blob heuristics can fire
     */
    static QCSummary computeQCFlags(List<QCRecord> records, double zThreshold) {
        QCSummary summary = new QCSummary();
        int n = records.size();
        if (n == 0) return summary;

        double sumCount = 0.0, sumArea = 0.0;
        for (QCRecord r : records) {
            sumCount += r.cellCount;
            sumArea += r.avgArea;
        }
        summary.meanCount = sumCount / n;
        summary.meanArea = sumArea / n;

        double varCount = 0.0, varArea = 0.0;
        for (QCRecord r : records) {
            varCount += Math.pow(r.cellCount - summary.meanCount, 2);
            varArea += Math.pow(r.avgArea - summary.meanArea, 2);
        }
        summary.stdCount = Math.sqrt(varCount / n);
        summary.stdArea = Math.sqrt(varArea / n);

        for (QCRecord r : records) {
            r.zCount = summary.stdCount > 0
                ? (r.cellCount - summary.meanCount) / summary.stdCount : 0.0;
            r.zArea = summary.stdArea > 0
                ? (r.avgArea - summary.meanArea) / summary.stdArea : 0.0;

            List<String> reasons = new ArrayList<>();
            boolean hasFlag = false;
            boolean hasWarn = false;

            if (r.cellCount == 0) {
                reasons.add("No Cells Detected");
                hasFlag = true;
            }

            double absZC = Math.abs(r.zCount);
            if (absZC > zThreshold) {
                reasons.add("Count Outlier");
                hasFlag = true;
            } else if (absZC > WARN_Z_THRESHOLD) {
                reasons.add("Count Warning");
                hasWarn = true;
            }

            double absZA = Math.abs(r.zArea);
            if (absZA > zThreshold) {
                reasons.add("Size Outlier");
                hasFlag = true;
            } else if (absZA > WARN_Z_THRESHOLD) {
                reasons.add("Size Warning");
                hasWarn = true;
            }

            // "Mask Explosion" — largest ROI dominates more than half the
            // frame. Almost always a cellpose misfire (entire image merged
            // into one giant mask). Hard flag regardless of z-scores.
            if (r.imageArea > 0 && r.maxArea > 0.5 * r.imageArea) {
                reasons.add("Mask Explosion");
                hasFlag = true;
            }

            r.status = reasons.isEmpty() ? "OK" : String.join(", ", reasons);
            if (hasFlag) {
                r.tier = "FLAGGED";
                summary.flaggedCount++;
            } else if (hasWarn) {
                r.tier = "WARNING";
                summary.warnCount++;
            } else {
                r.tier = "OK";
            }
        }
        return summary;
    }

    /**
     * Thin wrapper: runs the pure QC math, logs a summary via ImageJ, and
     * pops the QC table on the EDT. Kept separate so tests can exercise the
     * math directly without needing ImageJ on the classpath.
     */
    private QCSummary runQC(List<QCRecord> records) {
        int n = records.size();
        if (n == 0) {
            IJ.log("QC: no records — nothing to analyze.");
            return new QCSummary();
        }

        double threshold = qcThreshold;  // snapshot in case user moves slider mid-run
        QCSummary s = computeQCFlags(records, threshold);

        IJ.log(String.format(
            "QC stats — mean cell count: %.1f (σ %.1f), mean avg area: %.1f (σ %.1f)",
            s.meanCount, s.stdCount, s.meanArea, s.stdArea));
        IJ.log(String.format(
            "QC complete: %d flagged, %d warnings out of %d images (threshold |z| > %.1f)",
            s.flaggedCount, s.warnCount, n, threshold));

        SwingUtilities.invokeLater(() -> showQCTable(records));
        return s;
    }

    /**
     * Builds a simple JTable of QC records. Clicking a row opens the
     * corresponding image and loads its ROI zip as an overlay.
     */
    private void showQCTable(List<QCRecord> records) {
        final String[] cols = {
            "Filename", "Cell Count", "Avg Area",
            "Z(Count)", "Z(Area)", "Status", "Flag Reason"
        };
        // Typed column classes → JTable's auto-sorter compares numerically
        // (Integer/Double) instead of lexicographically.
        final Class<?>[] colClasses = {
            String.class, Integer.class, Double.class,
            Double.class, Double.class, String.class, String.class
        };

        Object[][] data = new Object[records.size()][cols.length];
        int flaggedCount = 0;
        int warnCount = 0;
        for (int i = 0; i < records.size(); i++) {
            QCRecord r = records.get(i);
            String tier = r.tier == null ? "OK" : r.tier;
            if ("FLAGGED".equals(tier)) flaggedCount++;
            else if ("WARNING".equals(tier)) warnCount++;
            data[i][0] = r.filename;
            data[i][1] = r.cellCount;
            data[i][2] = r.avgArea;
            data[i][3] = r.zCount;
            data[i][4] = r.zArea;
            data[i][5] = tier;
            data[i][6] = "OK".equals(tier) ? "—" : r.status;
        }
        final int flaggedFinal = flaggedCount;
        final int warnFinal = warnCount;

        javax.swing.table.DefaultTableModel model =
            new javax.swing.table.DefaultTableModel(data, cols) {
                @Override public boolean isCellEditable(int row, int col) { return false; }
                @Override public Class<?> getColumnClass(int col) { return colClasses[col]; }
            };

        JTable table = new JTable(model);
        table.setAutoCreateRowSorter(true);
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.setRowHeight(22);

        // Three-tier row highlight: OK → white, WARNING → pale yellow,
        // FLAGGED → pale red. Alternating shades give subtle zebra striping.
        final Color warnBg    = new Color(255, 248, 200);
        final Color warnBgAlt = new Color(255, 242, 170);
        final Color flagBg    = new Color(255, 224, 224);
        final Color flagBgAlt = new Color(255, 210, 210);

        final java.util.function.BiFunction<JTable, Integer, Color> rowBg =
            (t, row) -> {
                int modelRow = t.convertRowIndexToModel(row);
                Object tier = t.getModel().getValueAt(modelRow, 5);
                if ("FLAGGED".equals(tier)) return row % 2 == 0 ? flagBg : flagBgAlt;
                if ("WARNING".equals(tier)) return row % 2 == 0 ? warnBg : warnBgAlt;
                return Color.WHITE;
            };

        table.setDefaultRenderer(Object.class, new DefaultTableCellRenderer() {
            @Override
            public Component getTableCellRendererComponent(
                    JTable t, Object value, boolean isSelected, boolean hasFocus,
                    int row, int col) {
                Component c = super.getTableCellRendererComponent(
                    t, value, isSelected, hasFocus, row, col);
                if (!isSelected) c.setBackground(rowBg.apply(t, row));
                return c;
            }
        });
        // Number columns use the numeric renderer — wrap it the same way.
        for (int ci : new int[]{2, 3, 4}) {
            table.getColumnModel().getColumn(ci).setCellRenderer(new DefaultTableCellRenderer() {
                @Override
                public Component getTableCellRendererComponent(
                        JTable t, Object value, boolean isSelected, boolean hasFocus,
                        int row, int col) {
                    Component c = super.getTableCellRendererComponent(
                        t, value, isSelected, hasFocus, row, col);
                    setHorizontalAlignment(SwingConstants.RIGHT);
                    if (value instanceof Double) {
                        setText(String.format("%.2f", (Double) value));
                    }
                    if (!isSelected) c.setBackground(rowBg.apply(t, row));
                    return c;
                }
            });
        }

        table.getSelectionModel().addListSelectionListener(e -> {
            if (e.getValueIsAdjusting()) return;
            int viewRow = table.getSelectedRow();
            if (viewRow < 0) return;
            int modelRow = table.convertRowIndexToModel(viewRow);
            openQCRecord(records.get(modelRow));
        });

        // Summary header — processed / flagged / warning counts, always visible.
        JLabel summary = new JLabel(String.format(
            "  %d images processed    •    %d flagged    •    %d warnings",
            records.size(), flaggedFinal, warnFinal));
        summary.setFont(summary.getFont().deriveFont(Font.BOLD, 14f));
        summary.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));
        if (flaggedFinal > 0)      summary.setForeground(new Color(160, 0, 0));
        else if (warnFinal > 0)    summary.setForeground(new Color(160, 120, 0));

        JButton galleryBtn = new JButton("Show Flagged Gallery");
        galleryBtn.setEnabled(flaggedFinal > 0);
        galleryBtn.addActionListener(e -> {
            List<QCRecord> flaggedRecs = new ArrayList<>();
            for (QCRecord r : records) {
                if ("FLAGGED".equals(r.tier)) flaggedRecs.add(r);
            }
            showThumbnailGallery(flaggedRecs);
        });

        JPanel header = new JPanel(new BorderLayout());
        header.add(summary, BorderLayout.WEST);
        JPanel btnWrap = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 6));
        btnWrap.add(galleryBtn);
        header.add(btnWrap, BorderLayout.EAST);

        JPanel root = new JPanel(new BorderLayout());
        root.add(header, BorderLayout.NORTH);
        root.add(new JScrollPane(table), BorderLayout.CENTER);

        JFrame frame = new JFrame("Batch QC Report");
        frame.setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
        frame.setSize(900, 450);
        frame.setLocationRelativeTo(null);
        frame.setContentPane(root);
        frame.setVisible(true);
    }

    // ── Thumbnail gallery ─────────────────────────────────────────────

    /**
     * Builds a gallery window showing small previews of flagged images with
     * their filenames and flag reasons. Clicking a thumbnail reuses
     * {@link #openQCRecord} to open the full image + ROIs.
     *
     * Thumbnail generation runs on a background thread: opening 5–20 TIFFs,
     * loading ROI zips, and flattening overlays can take a few seconds and
     * we don't want to freeze the EDT. The frame shows a "Generating..."
     * placeholder until the cards are ready.
     */
    private void showThumbnailGallery(List<QCRecord> flagged) {
        JFrame frame = new JFrame("Flagged Images (" + flagged.size() + ")");
        frame.setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
        frame.setSize(900, 700);
        frame.setLocationRelativeTo(null);

        JLabel loading = new JLabel(
            "Generating thumbnails for " + flagged.size() + " images...",
            SwingConstants.CENTER);
        loading.setFont(loading.getFont().deriveFont(Font.ITALIC, 13f));
        frame.setContentPane(loading);
        frame.setVisible(true);

        new Thread(() -> {
            final int THUMB_MAX = 180;
            List<JPanel> cards = new ArrayList<>();
            for (QCRecord r : flagged) {
                BufferedImage thumb = null;
                try {
                    thumb = renderThumbnail(r, THUMB_MAX);
                } catch (Exception ex) {
                    IJ.log("Thumbnail failed for " + r.filename + ": " + ex.getMessage());
                }
                cards.add(buildThumbnailCard(r, thumb));
            }

            SwingUtilities.invokeLater(() -> {
                JPanel grid = new JPanel(new GridLayout(0, 4, 12, 12));
                grid.setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));
                grid.setBackground(Color.WHITE);
                for (JPanel c : cards) grid.add(c);

                JScrollPane scroll = new JScrollPane(grid);
                scroll.getVerticalScrollBar().setUnitIncrement(16);
                frame.setContentPane(scroll);
                frame.revalidate();
                frame.repaint();
            });
        }, "qc-thumbnail-worker").start();
    }

    /**
     * Renders a single flagged image as a scaled BufferedImage with ROIs burned in.
     *
     * Pipeline: open TIFF → load ROIs into the (shared) RoiManager → attach as
     * overlay → flatten to bake the yellow strokes into pixels → resize so the
     * longest side is {@code maxDim} → return the BufferedImage.
     *
     * Caveat: this reuses the singleton RoiManager, so calling it clobbers
     * whatever ROIs are currently loaded there. Acceptable inside the gallery
     * flow — the user will reload via click-to-open anyway — but do not call
     * this from code paths where the RoiManager state matters.
     */
    private BufferedImage renderThumbnail(QCRecord r, int maxDim) {
        ImagePlus imp = IJ.openImage(r.imagePath);
        if (imp == null) return null;

        try {
            RoiManager rm = RoiManager.getInstance();
            if (rm == null) rm = new RoiManager(false);  // headless = non-visible
            rm.reset();

            File roiFile = new File(r.roiZipPath);
            if (roiFile.exists()) {
                rm.runCommand("Open", r.roiZipPath);
            }

            Overlay ov = new Overlay();
            for (Roi roi : rm.getRoisAsArray()) {
                Roi copy = (Roi) roi.clone();
                copy.setStrokeColor(Color.YELLOW);
                copy.setStrokeWidth(1.0);
                ov.add(copy);
            }
            imp.setOverlay(ov);

            // Flatten bakes the overlay into the processor pixels.
            ImagePlus flat = imp.flatten();
            ImageProcessor ip = flat.getProcessor();

            int w = ip.getWidth(), h = ip.getHeight();
            double scale = (double) maxDim / Math.max(w, h);
            int tw = Math.max(1, (int) Math.round(w * scale));
            int th = Math.max(1, (int) Math.round(h * scale));
            ip.setInterpolationMethod(ImageProcessor.BILINEAR);
            ImageProcessor scaled = ip.resize(tw, th);

            BufferedImage bi = scaled.getBufferedImage();
            flat.close();
            return bi;
        } finally {
            imp.close();
        }
    }

    /**
     * Builds one card for the gallery grid: thumbnail on top, filename +
     * flag reason below, click → open full image with ROIs.
     */
    private JPanel buildThumbnailCard(QCRecord r, BufferedImage thumb) {
        JPanel card = new JPanel(new BorderLayout(4, 4));
        card.setBackground(Color.WHITE);
        card.setBorder(BorderFactory.createCompoundBorder(
            BorderFactory.createLineBorder(new Color(200, 200, 200)),
            BorderFactory.createEmptyBorder(6, 6, 6, 6)
        ));

        JLabel imgLabel;
        if (thumb != null) {
            imgLabel = new JLabel(new ImageIcon(thumb));
        } else {
            imgLabel = new JLabel("(preview unavailable)", SwingConstants.CENTER);
            imgLabel.setPreferredSize(new Dimension(180, 180));
            imgLabel.setForeground(Color.GRAY);
        }
        imgLabel.setHorizontalAlignment(SwingConstants.CENTER);

        // Use HTML so long filenames wrap instead of blowing up the cell width.
        String html = "<html><div style='text-align:center;width:170px;'>"
            + "<b>" + escapeHtml(r.filename) + "</b><br>"
            + "<font color='#a00000'>" + escapeHtml(r.status) + "</font>"
            + "</div></html>";
        JLabel text = new JLabel(html, SwingConstants.CENTER);
        text.setBorder(BorderFactory.createEmptyBorder(4, 2, 2, 2));

        card.add(imgLabel, BorderLayout.CENTER);
        card.add(text, BorderLayout.SOUTH);

        card.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        card.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) { openQCRecord(r); }
            @Override public void mouseEntered(MouseEvent e) {
                card.setBackground(new Color(245, 245, 255));
            }
            @Override public void mouseExited(MouseEvent e) {
                card.setBackground(Color.WHITE);
            }
        });

        return card;
    }

    private static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
    }

    /** Opens the image for a QC record and loads its saved ROI zip as an overlay. */
    private void openQCRecord(QCRecord r) {
        try {
            File imgFile = new File(r.imagePath);
            if (!imgFile.exists()) {
                IJ.log("QC open: image not found — " + r.imagePath);
                return;
            }
            ImagePlus imp = IJ.openImage(r.imagePath);
            if (imp == null) {
                IJ.log("QC open: failed to load " + r.imagePath);
                return;
            }
            imp.show();

            RoiManager rm = RoiManager.getInstance();
            if (rm == null) rm = new RoiManager();
            // Always wipe before loading a record, regardless of the
            // batch-time toggle — otherwise clicking a second row leaks
            // the previous row's ROIs onto the new image.
            rm.reset();
            imp.setOverlay(null);

            File roiFile = r.roiZipPath != null ? new File(r.roiZipPath) : null;
            if (roiFile != null && roiFile.exists()) {
                rm.runCommand("Open", r.roiZipPath);
                refreshOverlay(imp, rm);
                IJ.log("QC open: " + r.filename + " — " + rm.getCount() + " ROIs loaded.");
            } else {
                IJ.log("QC open: ROI zip missing — " + r.roiZipPath);
            }

            // Surface both windows so the user can start correcting
            // immediately with D / A / M / S. Install the keyboard
            // shortcut listener on the freshly-opened image — without
            // this, pressing D does nothing because the listener was
            // only ever attached to the original run's ImagePlus.
            installKeyListener(imp);
            rm.toFront();
            if (imp.getWindow() != null) {
                imp.getWindow().toFront();
                imp.getWindow().requestFocus();
            }
        } catch (Exception ex) {
            IJ.log("QC open failed: " + ex.getMessage());
        }
    }

    /**
     * Measures all ROIs on the image and saves results as CSV.
     * Columns: ROI name, area, mean intensity, X centroid, Y centroid.
     */
    private void saveMeasurements(ImagePlus imp, RoiManager rm, File csvFile) {
        ResultsTable rt = new ResultsTable();

        for (int i = 0; i < rm.getCount(); i++) {
            Roi roi = rm.getRoi(i);
            imp.setRoi(roi);
            ImageProcessor ip = imp.getProcessor();

            rt.incrementCounter();
            rt.addValue("Label", roi.getName());
            rt.addValue("Area", ip.getStatistics().area);
            rt.addValue("Mean", ip.getStatistics().mean);
            rt.addValue("X", ip.getStatistics().xCentroid);
            rt.addValue("Y", ip.getStatistics().yCentroid);
        }

        imp.deleteRoi();

        try {
            rt.saveAs(csvFile.getAbsolutePath());
        } catch (IOException ex) {
            IJ.log("  Warning: failed to save CSV — " + ex.getMessage());
        }
    }

    // ── Key listener ──────────────────────────────────────────────────

    private void installKeyListener(ImagePlus imp) {
        if (imp == null || imp.getWindow() == null) return;

        ImageCanvas canvas = imp.getCanvas();
        for (KeyListener kl : canvas.getKeyListeners()) {
            if (kl instanceof RoiCorrectionKeyListener) {
                canvas.removeKeyListener(kl);
            }
        }

        canvas.addKeyListener(new RoiCorrectionKeyListener(imp, this));
        IJ.log("Keyboard shortcuts active: D=delete, A=add, M=merge");
    }

    private static class RoiCorrectionKeyListener extends KeyAdapter {
        private final ImagePlus imp;
        private final Smart_Segmentation plugin;

        RoiCorrectionKeyListener(ImagePlus imp, Smart_Segmentation plugin) {
            this.imp = imp;
            this.plugin = plugin;
        }

        @Override
        public void keyPressed(KeyEvent e) {
            switch (e.getKeyCode()) {
                case KeyEvent.VK_D:
                    e.consume();
                    plugin.deleteSelectedROIs(imp);
                    break;
                case KeyEvent.VK_A:
                    e.consume();
                    plugin.addCurrentROI(imp);
                    break;
                case KeyEvent.VK_M:
                    e.consume();
                    plugin.mergeSelectedROIs(imp);
                    break;
            }
        }
    }

    // ── ROI correction actions ────────────────────────────────────────

    void deleteSelectedROIs(ImagePlus imp) {
        RoiManager rm = RoiManager.getInstance();
        if (rm == null) return;

        int[] selected = rm.getSelectedIndexes();
        if (selected.length == 0) {
            IJ.log("Delete: no ROI selected.");
            return;
        }

        for (int i = selected.length - 1; i >= 0; i--) {
            rm.select(selected[i]);
            rm.runCommand("Delete");
        }

        imp.deleteRoi();
        IJ.log("Deleted " + selected.length + " ROI(s). Remaining: " + rm.getCount());
        refreshOverlay(imp, rm);
    }

    void addCurrentROI(ImagePlus imp) {
        Roi roi = imp.getRoi();
        if (roi == null) {
            IJ.log("Add: draw a selection on the image first.");
            return;
        }

        RoiManager rm = RoiManager.getInstance();
        if (rm == null) {
            rm = new RoiManager();
        }

        roi.setName("Cell-" + nextCellId++);
        rm.addRoi(roi);
        imp.deleteRoi();

        IJ.log("Added ROI: " + roi.getName() + ". Total: " + rm.getCount());
        refreshOverlay(imp, rm);
    }

    void mergeSelectedROIs(ImagePlus imp) {
        RoiManager rm = RoiManager.getInstance();
        if (rm == null) return;

        int[] selected = rm.getSelectedIndexes();
        if (selected.length < 2) {
            IJ.log("Merge: select 2 or more ROIs in the ROI Manager.");
            return;
        }

        ShapeRoi combined = new ShapeRoi(rm.getRoi(selected[0]));
        for (int i = 1; i < selected.length; i++) {
            combined = combined.or(new ShapeRoi(rm.getRoi(selected[i])));
        }

        for (int i = selected.length - 1; i >= 0; i--) {
            rm.select(selected[i]);
            rm.runCommand("Delete");
        }

        combined.setName("Cell-" + nextCellId++);
        rm.addRoi(combined);

        imp.deleteRoi();
        IJ.log("Merged " + selected.length + " ROIs → " + combined.getName()
               + ". Total: " + rm.getCount());
        refreshOverlay(imp, rm);
    }

    // ── Overlay sync ──────────────────────────────────────────────────

    private void refreshOverlay(ImagePlus imp, RoiManager rm) {
        Overlay overlay = new Overlay();
        for (Roi r : rm.getRoisAsArray()) {
            r.setStrokeColor(Color.YELLOW);
            r.setStrokeWidth(1.0);
            overlay.add(r);
        }
        imp.setOverlay(overlay);
        imp.updateAndDraw();
    }

    // ── Segmentation pipeline ─────────────────────────────────────────

    private String saveActiveImage() {
        ImagePlus imp = IJ.getImage();
        if (imp == null) {
            throw new RuntimeException("No image is open.");
        }

        String filename = sanitizeFilename(imp.getTitle());
        File outputFile = new File(TEMP_DIR, filename + ".tif");
        String outputPath = outputFile.getAbsolutePath();

        IJ.log("Saving active image to: " + outputPath);
        FileSaver saver = new FileSaver(imp);
        boolean ok = saver.saveAsTiff(outputPath);

        if (!ok) {
            throw new RuntimeException("Failed to save TIFF to: " + outputPath);
        }

        IJ.log("Image saved.");
        return outputPath;
    }

    private void runPython(String inputPath, String outputPath,
                           SegmentationConfig cfg) throws Exception {
        String python = pythonPath;
        String script = projectRoot + "/python_backend/segment.py";

        if (python == null || python.isEmpty() || !new File(python).exists()) {
            throw new RuntimeException(
                "Python executable not found at: " + python + "\n" +
                "Set the path in the plugin UI (\"Python Executable Path\") "
                + "or run: cd python_backend && python3 -m venv venv && "
                + "source venv/bin/activate && pip install -r requirements.txt"
            );
        }
        if (!new File(script).exists()) {
            throw new RuntimeException("segment.py not found at: " + script);
        }

        // Build the full argv from the config — every parameter is passed
        // explicitly so segment.py never relies on its own hidden defaults.
        List<String> argv = new ArrayList<>();
        argv.add(python);
        argv.add(script);
        argv.add("--input");              argv.add(inputPath);
        argv.add("--output");             argv.add(outputPath);
        argv.add("--mode");               argv.add(cfg.modelType);
        argv.add("--diameter");           argv.add(String.valueOf(cfg.diameter));
        argv.add("--min-size");           argv.add(String.valueOf(cfg.minSize));
        argv.add("--flow-threshold");     argv.add(String.valueOf(cfg.flowThreshold));
        argv.add("--cellprob-threshold"); argv.add(String.valueOf(cfg.cellprobThreshold));
        argv.add("--channel-mode");       argv.add(cfg.channelMode);

        IJ.log("Running: " + script);
        IJ.log("  --input  " + inputPath);
        IJ.log("  --output " + outputPath);
        IJ.log(String.format(
            "  mode=%s diameter=%.1f min_size=%d flow=%.2f cellprob=%.2f channel=%s",
            cfg.modelType, cfg.diameter, cfg.minSize,
            cfg.flowThreshold, cfg.cellprobThreshold, cfg.channelMode));

        ProcessBuilder pb = new ProcessBuilder(argv);
        pb.directory(new File(projectRoot, "python_backend"));
        pb.redirectErrorStream(true);

        Process proc = pb.start();

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(proc.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                IJ.log("[Python] " + line);
            }
        }

        int exitCode = proc.waitFor();

        if (exitCode != 0) {
            throw new RuntimeException("Python exited with code " + exitCode + " — see log above.");
        }

        IJ.log("Segmentation finished.");
        IJ.log("Output mask: " + outputPath);
    }

    private int loadMaskAndCreateROIs(String maskPath, ImagePlus originalImage) {
        IJ.log("Loading mask: " + maskPath);
        ImagePlus maskImage = IJ.openImage(maskPath);
        if (maskImage == null) {
            throw new RuntimeException("Failed to load mask: " + maskPath);
        }

        ImageProcessor ip = maskImage.getProcessor();
        int width = ip.getWidth();
        int height = ip.getHeight();

        TreeSet<Integer> labels = new TreeSet<>();
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int val = (int) ip.getf(x, y);
                if (val > 0) {
                    labels.add(val);
                }
            }
        }

        IJ.log("Found " + labels.size() + " labels in mask.");

        // Build the Roi list on the calling thread — cheap, no shared state.
        // The RoiManager is a Swing component, so we defer every mutation
        // until we have the full batch, then do one atomic EDT update
        // below. Without this, concurrent repaints on the EDT can index
        // into a DefaultListModel whose Vector was just emptied by reset()
        // → ArrayIndexOutOfBoundsException out of FlatListUI.paintCell.
        ThresholdToSelection tts = new ThresholdToSelection();
        final List<Roi> newRois = new ArrayList<>();
        for (int label : labels) {
            ip.setThreshold(label, label, ImageProcessor.NO_LUT_UPDATE);
            maskImage.setProcessor(ip);

            Roi roi = tts.convert(ip);
            if (roi != null) {
                roi.setName("Cell-" + label);
                newRois.add(roi);
            }
        }

        RoiManager existing = RoiManager.getInstance();
        final RoiManager rm = (existing != null) ? existing : new RoiManager();
        final boolean clearFirst = clearRoiOnRun;
        final ImagePlus imgForOverlay = originalImage;

        runOnEdt(() -> {
            if (clearFirst) {
                rm.reset();
                if (imgForOverlay != null) imgForOverlay.setOverlay(null);
            }
            for (Roi r : newRois) rm.addRoi(r);
            if (imgForOverlay != null && !newRois.isEmpty()) {
                refreshOverlay(imgForOverlay, rm);
            }
        });

        nextCellId = labels.isEmpty() ? 1 : labels.last() + 1;

        IJ.log("Created " + newRois.size() + " ROIs.");
        if (imgForOverlay != null && !newRois.isEmpty()) {
            IJ.log("Overlay applied to: " + imgForOverlay.getTitle());
        }

        maskImage.close();
        return newRois.size();
    }

    /**
     * Run a block on the EDT and block until it completes. If we're already
     * on the EDT, just run it inline. Exceptions are swallowed + logged so a
     * UI hiccup can't abort a batch. Use this for any mutation of
     * {@link RoiManager} (or any other Swing model) from a worker thread —
     * without it, EDT repaints can race against our writes and crash with
     * an ArrayIndexOutOfBoundsException from the list UI delegate.
     */
    private static void runOnEdt(Runnable r) {
        if (SwingUtilities.isEventDispatchThread()) {
            r.run();
            return;
        }
        try {
            SwingUtilities.invokeAndWait(r);
        } catch (Exception ex) {
            IJ.log("EDT dispatch failed: " + ex.getMessage());
        }
    }

    private String resolveProjectRoot() {
        try {
            File jarFile = new File(
                Smart_Segmentation.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI()
            );
            File candidate = jarFile.getParentFile().getParentFile();
            if (new File(candidate, "python_backend/segment.py").exists()) {
                IJ.log("Project root (from JAR): " + candidate.getAbsolutePath());
                return candidate.getAbsolutePath();
            }
        } catch (Exception ignored) {
        }

        IJ.log("Project root (fallback): " + FALLBACK_PROJECT);
        return FALLBACK_PROJECT;
    }

    private String sanitizeFilename(String title) {
        if (title == null || title.isBlank()) {
            return "input";
        }
        String name = title.replaceAll("\\.[^.]+$", "");
        name = name.replaceAll("[^a-zA-Z0-9_\\-]", "_");
        return name.isEmpty() ? "input" : name;
    }
}
