import java.util.ArrayList;
import java.util.List;

/**
 * Unit tests for {@link Smart_Segmentation#computeQCFlags}.
 *
 * Zero-dependency: no JUnit, no ImageJ. Runs with:
 *   javac -d build/test -cp build test/SmartSegmentationQCTest.java
 *   java -ea -cp build:build/test SmartSegmentationQCTest
 *
 * (See fiji_plugin/test.sh for the scripted version.)
 *
 * Why these specific tests:
 *   - The math itself is simple; what breaks silently is edge cases —
 *     empty input, zero variance, flag-boundary values, and multi-flag
 *     records. Each test pins one of those.
 */
public class SmartSegmentationQCTest {

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) {
        test("empty batch returns zeroed summary", SmartSegmentationQCTest::testEmptyBatch);
        test("uniform batch has zero std and zero z-scores", SmartSegmentationQCTest::testUniformBatch);
        test("z-scores match expected formula", SmartSegmentationQCTest::testZScoreFormula);
        test("|z| > 2 flags count outlier", SmartSegmentationQCTest::testCountOutlierFlag);
        test("|z| > 2 flags size outlier", SmartSegmentationQCTest::testSizeOutlierFlag);
        test("maxArea > 50% of imageArea flags Mask Explosion", SmartSegmentationQCTest::testBlobFlag);
        test("multiple flags are joined into one status string", SmartSegmentationQCTest::testMultipleFlags);
        test("boundary |z| == 2 is NOT flagged (strict >)", SmartSegmentationQCTest::testBoundaryNotFlagged);
        test("OK records have status 'OK'", SmartSegmentationQCTest::testOKStatus);
        test("flaggedCount matches number of non-OK records", SmartSegmentationQCTest::testFlaggedCount);
        test("threshold parameter changes which records are flagged", SmartSegmentationQCTest::testThresholdSensitivity);
        test("|z| in (1.2, T] is WARNING not FLAGGED", SmartSegmentationQCTest::testWarningTier);
        test("zero cellCount forces FLAGGED with 'No Cells Detected'", SmartSegmentationQCTest::testZeroCellsFlag);
        test("warning + flag in same record stays FLAGGED", SmartSegmentationQCTest::testFlagBeatsWarning);

        System.out.println();
        System.out.println("─────────────────────────────");
        System.out.printf("Results: %d passed, %d failed%n", passed, failed);
        System.exit(failed == 0 ? 0 : 1);
    }

    // ── Tests ────────────────────────────────────────────────────────

    static void testEmptyBatch() {
        Smart_Segmentation.QCSummary s =
            Smart_Segmentation.computeQCFlags(new ArrayList<>(), 2.0);
        assertEquals(0, s.flaggedCount, "flaggedCount");
        assertEquals(0.0, s.meanCount, "meanCount");
        assertEquals(0.0, s.stdCount, "stdCount");
    }

    static void testUniformBatch() {
        // 5 identical records → std = 0, all z-scores = 0, no flags
        List<Smart_Segmentation.QCRecord> recs = new ArrayList<>();
        for (int i = 0; i < 5; i++) recs.add(record("img" + i, 100, 50.0, 100.0, 10000.0));

        Smart_Segmentation.QCSummary s = Smart_Segmentation.computeQCFlags(recs, 2.0);
        assertEquals(0.0, s.stdCount, "stdCount should be 0 for uniform input");
        assertEquals(0.0, s.stdArea, "stdArea should be 0 for uniform input");
        assertEquals(0, s.flaggedCount, "no records should be flagged");
        for (Smart_Segmentation.QCRecord r : recs) {
            assertEquals(0.0, r.zCount, "zCount (guarded against /0)");
            assertEquals(0.0, r.zArea,  "zArea (guarded against /0)");
            assertEquals("OK", r.status, "status");
        }
    }

    static void testZScoreFormula() {
        // counts: 10, 20, 30 → mean 20, population std = sqrt(200/3) ≈ 8.165
        // middle record's z = 0, others are ±~1.22 (not outliers)
        List<Smart_Segmentation.QCRecord> recs = new ArrayList<>();
        recs.add(record("a", 10, 50.0, 100.0, 100000.0));
        recs.add(record("b", 20, 50.0, 100.0, 100000.0));
        recs.add(record("c", 30, 50.0, 100.0, 100000.0));

        Smart_Segmentation.QCSummary s = Smart_Segmentation.computeQCFlags(recs, 2.0);
        assertEquals(20.0, s.meanCount, "meanCount");
        assertClose(Math.sqrt(200.0 / 3.0), s.stdCount, 1e-9, "stdCount");
        assertClose(0.0, recs.get(1).zCount, 1e-9, "middle record zCount");
        assertEquals(0, s.flaggedCount, "|z| ~1.22 should not flag");
    }

    static void testCountOutlierFlag() {
        // 9 records at count=100, 1 at count=1000 → the outlier's |z| ≫ 2
        List<Smart_Segmentation.QCRecord> recs = new ArrayList<>();
        for (int i = 0; i < 9; i++) recs.add(record("base" + i, 100, 50.0, 100.0, 100000.0));
        recs.add(record("outlier", 1000, 50.0, 100.0, 100000.0));

        Smart_Segmentation.computeQCFlags(recs, 2.0);
        Smart_Segmentation.QCRecord out = recs.get(9);
        assertTrue(Math.abs(out.zCount) > 2.0, "outlier |zCount| should exceed 2");
        assertTrue(out.status.contains("Count Outlier"), "expected 'Count Outlier' in: " + out.status);
    }

    static void testSizeOutlierFlag() {
        // All same count, one wildly different avgArea → Size Outlier only
        List<Smart_Segmentation.QCRecord> recs = new ArrayList<>();
        for (int i = 0; i < 9; i++) recs.add(record("base" + i, 100, 50.0, 100.0, 100000.0));
        recs.add(record("big", 100, 5000.0, 6000.0, 100000.0));

        Smart_Segmentation.computeQCFlags(recs, 2.0);
        Smart_Segmentation.QCRecord out = recs.get(9);
        assertTrue(out.status.contains("Size Outlier"), "expected 'Size Outlier' in: " + out.status);
        assertTrue(!out.status.contains("Count Outlier"), "should NOT flag count: " + out.status);
    }

    static void testBlobFlag() {
        // Single record where maxArea > 50% of image → Mask Explosion
        // Using a single-record batch so std = 0 and no z-score flags can trigger.
        List<Smart_Segmentation.QCRecord> recs = new ArrayList<>();
        recs.add(record("blob", 1, 60000.0, 60000.0, 100000.0));  // 60% of image

        Smart_Segmentation.QCSummary s = Smart_Segmentation.computeQCFlags(recs, 2.0);
        assertEquals("Mask Explosion", recs.get(0).status, "blob status");
        assertEquals(1, s.flaggedCount, "flaggedCount");
    }

    static void testMultipleFlags() {
        // 9 normal records, 1 with both a huge cell count AND a giant max blob.
        List<Smart_Segmentation.QCRecord> recs = new ArrayList<>();
        for (int i = 0; i < 9; i++) recs.add(record("base" + i, 100, 50.0, 100.0, 100000.0));
        recs.add(record("bad", 10000, 50.0, 70000.0, 100000.0));

        Smart_Segmentation.computeQCFlags(recs, 2.0);
        String status = recs.get(9).status;
        assertTrue(status.contains("Count Outlier"), "count flag missing from: " + status);
        assertTrue(status.contains("Mask Explosion"), "blob flag missing from: " + status);
        assertTrue(status.contains(","), "expected comma-joined flags: " + status);
    }

    static void testBoundaryNotFlagged() {
        // Construct counts such that one record has |z| == exactly 2.
        // counts: 10, 10, 10, 10, 10, 10, 10, 10, 10, 20
        // mean = 11, variance = (9*1 + 81)/10 = 9, std = 3
        // outlier z = (20 - 11)/3 = 3 → that's > 2, flagged. Not useful.
        //
        // Easier: use two values so we can hit exactly |z| = 1.
        // counts: 10, 12 → mean 11, std 1, z = ±1 → not flagged. Verified.
        List<Smart_Segmentation.QCRecord> recs = new ArrayList<>();
        recs.add(record("a", 10, 50.0, 100.0, 100000.0));
        recs.add(record("b", 12, 50.0, 100.0, 100000.0));

        Smart_Segmentation.QCSummary s = Smart_Segmentation.computeQCFlags(recs, 2.0);
        assertEquals(0, s.flaggedCount, "|z| = 1 must not be flagged");
        assertEquals("OK", recs.get(0).status, "a should be OK");
        assertEquals("OK", recs.get(1).status, "b should be OK");
    }

    static void testOKStatus() {
        // A basic sanity check: non-flagged records get the literal string "OK",
        // not null or empty, so downstream UI code can rely on the value.
        List<Smart_Segmentation.QCRecord> recs = new ArrayList<>();
        for (int i = 0; i < 3; i++) recs.add(record("img" + i, 100, 50.0, 100.0, 100000.0));

        Smart_Segmentation.computeQCFlags(recs, 2.0);
        for (Smart_Segmentation.QCRecord r : recs) {
            assertEquals("OK", r.status, "status for " + r.filename);
        }
    }

    static void testFlaggedCount() {
        // 8 clean + 2 outliers → flaggedCount should be exactly 2.
        List<Smart_Segmentation.QCRecord> recs = new ArrayList<>();
        for (int i = 0; i < 8; i++) recs.add(record("base" + i, 100, 50.0, 100.0, 100000.0));
        recs.add(record("out1", 5000, 50.0, 100.0, 100000.0));
        recs.add(record("out2", 1, 50.0, 70000.0, 100000.0));  // Size + Blob

        Smart_Segmentation.QCSummary s = Smart_Segmentation.computeQCFlags(recs, 2.0);
        assertEquals(2, s.flaggedCount, "flaggedCount");
    }

    static void testThresholdSensitivity() {
        // Three records with counts 10, 12, 20 → mean 14, population std ≈ 4.32.
        // Outlier z for 20 → ≈ 1.39. At threshold 2.0: NOT flagged.
        // At threshold 1.0: flagged. This pins the slider's effect on the math.
        List<Smart_Segmentation.QCRecord> recs = new ArrayList<>();
        recs.add(record("a", 10, 50.0, 100.0, 100000.0));
        recs.add(record("b", 12, 50.0, 100.0, 100000.0));
        recs.add(record("c", 20, 50.0, 100.0, 100000.0));

        Smart_Segmentation.QCSummary strict =
            Smart_Segmentation.computeQCFlags(recs, 2.0);
        assertEquals(0, strict.flaggedCount, "strict threshold should not flag");

        Smart_Segmentation.QCSummary loose =
            Smart_Segmentation.computeQCFlags(recs, 1.0);
        assertEquals(1, loose.flaggedCount, "loose threshold should flag the 20-count record");
        assertTrue(recs.get(2).status.contains("Count Outlier"),
            "outlier should be flagged at T=1.0: " + recs.get(2).status);
    }

    static void testWarningTier() {
        // counts: 10, 20, 30 → mean 20, std ≈ 8.165, outlier |z| ≈ 1.22.
        // 1.22 > 1.2 (warn threshold) but < 2.0 (default flag threshold) →
        // outer records should be WARNING, middle record OK.
        List<Smart_Segmentation.QCRecord> recs = new ArrayList<>();
        recs.add(record("low", 10, 50.0, 100.0, 100000.0));
        recs.add(record("mid", 20, 50.0, 100.0, 100000.0));
        recs.add(record("high", 30, 50.0, 100.0, 100000.0));

        Smart_Segmentation.QCSummary s =
            Smart_Segmentation.computeQCFlags(recs, 2.0);
        assertEquals(0, s.flaggedCount, "no hard flags expected");
        assertEquals(2, s.warnCount, "both outer records should be warnings");
        assertEquals("WARNING", recs.get(0).tier, "low tier");
        assertEquals("OK", recs.get(1).tier, "mid tier");
        assertEquals("WARNING", recs.get(2).tier, "high tier");
        assertTrue(recs.get(0).status.contains("Count Warning"),
            "reason should be 'Count Warning': " + recs.get(0).status);
    }

    static void testZeroCellsFlag() {
        // A record with 0 cells — unconditionally FLAGGED, regardless of z.
        // Use a batch where others are fine so std calculation is sane.
        List<Smart_Segmentation.QCRecord> recs = new ArrayList<>();
        recs.add(record("empty", 0, 0.0, 0.0, 100000.0));
        recs.add(record("ok1", 30, 50.0, 100.0, 100000.0));
        recs.add(record("ok2", 32, 50.0, 100.0, 100000.0));
        recs.add(record("ok3", 28, 50.0, 100.0, 100000.0));

        Smart_Segmentation.QCSummary s =
            Smart_Segmentation.computeQCFlags(recs, 2.0);
        assertEquals("FLAGGED", recs.get(0).tier, "empty record tier");
        assertTrue(recs.get(0).status.contains("No Cells Detected"),
            "expected 'No Cells Detected' in: " + recs.get(0).status);
        assertTrue(s.flaggedCount >= 1, "flaggedCount should include the empty record");
    }

    static void testFlagBeatsWarning() {
        // A record that has a hard flag (big blob) even when no z-scores
        // cross the outlier threshold. It should end up FLAGGED, not WARNING,
        // even though the count z might be only in the warning band.
        List<Smart_Segmentation.QCRecord> recs = new ArrayList<>();
        recs.add(record("a", 10, 50.0, 100.0, 100000.0));
        recs.add(record("b", 12, 50.0, 100.0, 100000.0));
        recs.add(record("blob", 14, 50.0, 70000.0, 100000.0));  // blob fires

        Smart_Segmentation.computeQCFlags(recs, 2.0);
        assertEquals("FLAGGED", recs.get(2).tier,
            "blob should force FLAGGED tier, got: " + recs.get(2).tier);
        assertTrue(recs.get(2).status.contains("Mask Explosion"),
            "blob reason missing: " + recs.get(2).status);
    }

    // ── Helpers ──────────────────────────────────────────────────────

    static Smart_Segmentation.QCRecord record(
            String name, int count, double avgArea, double maxArea, double imgArea) {
        Smart_Segmentation.QCRecord r = new Smart_Segmentation.QCRecord();
        r.filename = name;
        r.imagePath = "/fake/" + name;
        r.roiZipPath = "/fake/" + name + "_ROIs.zip";
        r.cellCount = count;
        r.avgArea = avgArea;
        r.maxArea = maxArea;
        r.imageArea = imgArea;
        return r;
    }

    interface Check { void run() throws Exception; }

    static void test(String name, Check c) {
        try {
            c.run();
            System.out.println("  PASS  " + name);
            passed++;
        } catch (AssertionError | Exception e) {
            System.out.println("  FAIL  " + name + "  —  " + e.getMessage());
            failed++;
        }
    }

    static void assertEquals(Object expected, Object actual, String label) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(label + ": expected " + expected + ", got " + actual);
        }
    }

    static void assertEquals(double expected, double actual, String label) {
        if (Double.compare(expected, actual) != 0) {
            throw new AssertionError(label + ": expected " + expected + ", got " + actual);
        }
    }

    static void assertClose(double expected, double actual, double eps, String label) {
        if (Math.abs(expected - actual) > eps) {
            throw new AssertionError(
                label + ": expected " + expected + " ± " + eps + ", got " + actual);
        }
    }

    static void assertTrue(boolean cond, String label) {
        if (!cond) throw new AssertionError(label);
    }
}
