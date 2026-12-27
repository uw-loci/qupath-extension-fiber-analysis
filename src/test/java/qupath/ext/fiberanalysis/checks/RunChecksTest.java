/*
 * Copyright 2026 Mike Nelson and contributors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package qupath.ext.fiberanalysis.checks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import qupath.ext.fiberanalysis.checks.RunChecks.Finding;
import qupath.ext.fiberanalysis.checks.RunChecks.Guard;
import qupath.ext.fiberanalysis.checks.RunChecks.Histogram;
import qupath.ext.fiberanalysis.checks.RunChecks.ImageKind;
import qupath.ext.fiberanalysis.checks.RunChecks.Settings;
import qupath.ext.fiberanalysis.checks.RunChecks.Status;

/**
 * Each check fires on a synthetic positive, stays quiet on a clean one, and says "not checked" on
 * empty input. Plain JUnit, so the copy in Fiber Tracing runs without AssertJ.
 */
class RunChecksTest {

    private static final Settings ON = Settings.defaults();

    /** Background around 100, fiber spread evenly from 400 to 1000: the area hardly moves with the cut. */
    private static Histogram clean() {
        long[] c = new long[1100];
        for (int v = 50; v < 150; v++) c[v] = 1000;
        for (int v = 400; v < 1000; v++) c[v] = 100;
        return new Histogram(c, 1.0);
    }

    private static Finding find(List<Finding> list, Guard g) {
        return list.stream().filter(f -> f.guard() == g).findFirst().orElseThrow();
    }

    @Test
    void sensitiveWhenTheFiberSitsJustAboveTheCut() {
        long[] c = new long[600];
        for (int v = 50; v < 150; v++) c[v] = 1000;
        for (int v = 300; v < 330; v++) c[v] = 1000; // all fiber within 10 % of the cut at 300
        Finding f = find(RunChecks.intensity("img", new Histogram(c, 1.0), 300, ON), Guard.THRESHOLD_SENSITIVE);
        assertEquals(Status.FIRED, f.status());
        assertEquals(1.0, f.value(), 1e-9);
    }

    @Test
    void quietOnACleanHistogram() {
        List<Finding> all = RunChecks.intensity("img", clean(), 400, ON);
        assertEquals(Status.PASSED, find(all, Guard.THRESHOLD_SENSITIVE).status());
        assertEquals(Status.PASSED, find(all, Guard.DEBRIS).status());
        // 1.1 x 400 = 440: 40 levels of 100 px leave, out of 60000 fiber pixels.
        assertEquals(4000 / 60000.0, find(all, Guard.THRESHOLD_SENSITIVE).value(), 1e-9);
        assertNull(RunChecks.message(all, null));
    }

    @Test
    void debrisWhenTheBrightestFewArePastFifteenTimesTheMedian() {
        long[] c = new long[30000];
        for (int v = 400; v < 600; v++) c[v] = 100; // 20000 fiber pixels, median ~500
        c[20000] = 100; // 0.5 % debris at 40 x the median
        Finding f = find(RunChecks.intensity("img", new Histogram(c, 1.0), 400, ON), Guard.DEBRIS);
        assertEquals(Status.FIRED, f.status());
        assertEquals(20000 / 500.0, f.value(), 1.0);
    }

    @Test
    void debrisNeedsEnoughFiberPixels() {
        long[] c = new long[2000];
        c[100] = 5000;
        c[1500] = 150;
        Finding f = find(RunChecks.intensity("img", new Histogram(c, 1.0), 400, ON), Guard.DEBRIS);
        assertEquals(Status.NOT_CHECKED, f.status());
    }

    @Test
    void quantilesInterpolateLikeNumpy() {
        // values 1, 2, 3, 4: numpy.percentile(..., 50) = 2.5, (..., 99.9) = 3.997
        Histogram h = new Histogram(new long[] {0, 1, 1, 1, 1}, 1.0);
        assertEquals(2.5, h.quantile(0, 5, 0.5), 1e-12);
        assertEquals(3.997, h.quantile(0, 5, 0.999), 1e-12);
        Histogram same = Histogram.ofSparse(
                List.of(new long[] {1, 1}, new long[] {2, 1}, new long[] {3, 1}, new long[] {4, 1}), 1.0);
        assertEquals(4, same.total());
        assertEquals(2, same.countAtOrAbove(2.5));
    }

    @Test
    void emptyInputIsNotChecked() {
        List<Finding> none = RunChecks.intensity("img", new Histogram(new long[0], 1.0), 400, ON);
        for (Finding f : none)
            assertEquals(Status.NOT_CHECKED, f.status(), f.guard().code());
        List<Finding> noCut = RunChecks.intensity("img", clean(), Double.NaN, ON);
        for (Finding f : noCut)
            assertEquals(Status.NOT_CHECKED, f.status(), f.guard().code());
        assertEquals(Status.NOT_CHECKED, RunChecks.emptyArea("img", 0, 0, ON).status());
        assertEquals(Status.NOT_CHECKED, RunChecks.emptyArea("img", -1, 100, ON).status());
        assertEquals(Status.NOT_CHECKED, RunChecks.noFiber("img", 0, 0, ON).status());
        assertEquals(Status.NOT_CHECKED, RunChecks.clipped("img", 0, 0, ON).status());
        assertEquals(
                Status.NOT_CHECKED,
                RunChecks.fewFibers("img", new double[0], new double[0], ON).status());
        assertEquals(
                Status.NOT_CHECKED, RunChecks.fewFibers("img", null, null, ON).status());
        assertEquals(
                Status.NOT_CHECKED,
                RunChecks.wrongImage(null, "?", Map.of("a", new ImageKind("c", "UINT16", "OTHER")), ON)
                        .get(0)
                        .status());
    }

    @Test
    void backgroundIsRecordedAndNeverFires() {
        Finding bg = find(RunChecks.intensity("img", clean(), 400, ON), Guard.BACKGROUND);
        assertEquals(Status.PASSED, bg.status());
        assertEquals(99.5 / 400, bg.value(), 1e-9);
        assertTrue(Double.isNaN(bg.limit()));
    }

    @Test
    void clippedFiresPastOnePercent() {
        assertEquals(Status.FIRED, RunChecks.clipped("img", 20, 1000, ON).status());
        assertEquals(Status.PASSED, RunChecks.clipped("img", 5, 1000, ON).status());
    }

    @Test
    void emptyAreaFiresPastFivePercent() {
        assertEquals(Status.FIRED, RunChecks.emptyArea("img", 140, 1000, ON).status());
        assertEquals(Status.PASSED, RunChecks.emptyArea("img", 0, 1000, ON).status());
    }

    @Test
    void randomAlignmentLimitIsSqrtLn20OverN() {
        assertEquals(1.7308, RunChecks.randomAlignment(1), 1e-4);
        assertEquals(1.7308 / Math.sqrt(50), RunChecks.randomAlignment(50), 1e-4);
        assertTrue(Double.isNaN(RunChecks.randomAlignment(0)));
    }

    @Test
    void fewFibersFiresWhenMostPiecesLookRandom() {
        // n = 5: random reaches 0.774 one time in 20. 0.6 cannot be told from random, 0.9 can.
        Finding sparse = RunChecks.fewFibers("img", new double[] {0.6, 0.6, 0.9}, new double[] {5, 5, 5}, ON);
        assertEquals(Status.FIRED, sparse.status());
        assertEquals(2 / 3.0, sparse.value(), 1e-9);
        Finding dense = RunChecks.fewFibers("img", new double[] {0.6, 0.6, 0.9}, new double[] {50, 50, 50}, ON);
        assertEquals(Status.PASSED, dense.status());
        // Windows without an alignment or without fibers are not counted.
        Finding mixed = RunChecks.fewFibers("img", new double[] {Double.NaN, 0.9, 0.2}, new double[] {50, 5, 0}, ON);
        assertEquals(0.0, mixed.value(), 1e-9);
        assertTrue(mixed.note().startsWith("0 of 1;"), mixed.note());
        // The note says how many fibers a piece usually holds, so the user knows to use larger windows.
        assertEquals("2 of 3; usually 5 fibers each, where random directions reach 0.77", sparse.note());
    }

    @Test
    void noFiberFiresAtZero() {
        assertEquals(Status.FIRED, RunChecks.noFiber("img", 0, 1000, ON).status());
        assertEquals(Status.PASSED, RunChecks.noFiber("img", 1, 1000, ON).status());
    }

    @Test
    void wrongImageNamesWhatDiffers() {
        ImageKind ref = new ImageKind("Retardance", "UINT16", "OTHER");
        Map<String, ImageKind> images = new LinkedHashMap<>();
        images.put("same", new ImageKind("Retardance", "UINT16", "OTHER"));
        images.put("other", new ImageKind("SHG", "UINT8", "OTHER"));
        List<Finding> out = RunChecks.wrongImage(ref, "ref.tif", images, ON);
        assertEquals(Status.PASSED, out.get(0).status());
        assertEquals(Status.FIRED, out.get(1).status());
        assertTrue(out.get(1).note().contains("channel SHG vs Retardance"));
        assertTrue(out.get(1).note().contains("pixel type UINT8 vs UINT16"));
        assertTrue(out.get(1).note().contains("ref.tif"));
    }

    @Test
    void anUnsetImageTypeIsNotADifference() {
        // QuPath sets the type when an image is first opened; a batch reads images never opened.
        ImageKind ref = new ImageKind("Retardance", "UINT16", "FLUORESCENCE");
        Map<String, ImageKind> images = new LinkedHashMap<>();
        images.put("never opened", new ImageKind("Retardance", "UINT16", "UNSET"));
        images.put("no type", new ImageKind("Retardance", "UINT16", null));
        images.put("brightfield", new ImageKind("Retardance", "UINT16", "BRIGHTFIELD_OTHER"));
        List<Finding> out = RunChecks.wrongImage(ref, "ref.tif", images, ON);
        assertEquals(Status.PASSED, out.get(0).status());
        assertEquals(Status.PASSED, out.get(1).status());
        assertEquals(Status.FIRED, out.get(2).status());
    }

    @Test
    void mixedBatchByPixelSizeOrSettings() {
        Map<String, Double> px = new LinkedHashMap<>();
        px.put("a", 0.50);
        px.put("b", 0.505);
        assertEquals(
                Status.PASSED,
                RunChecks.mixedBatch(px, Map.of("a", "k", "b", "k"), ON).status());
        px.put("c", 0.25);
        assertEquals(
                Status.FIRED, RunChecks.mixedBatch(px, Map.of("a", "k"), ON).status());
        px.remove("c");
        assertEquals(
                Status.FIRED,
                RunChecks.mixedBatch(px, Map.of("a", "k", "b", "j"), ON).status());
    }

    @Test
    void offIsRecordedAsOffNotAsPassed() {
        Settings master = new Settings(false, EnumSet.allOf(Guard.class), 0.5, 15, 0.01, 0.05, 0.5, 0.02);
        for (Finding f : RunChecks.intensity("img", clean(), 400, master)) assertEquals(Status.OFF, f.status());
        Settings noG7 =
                new Settings(true, EnumSet.complementOf(EnumSet.of(Guard.NO_FIBER)), 0.5, 15, 0.01, 0.05, 0.5, 0.02);
        Finding f = RunChecks.noFiber("img", 0, 1000, noG7);
        assertEquals(Status.OFF, f.status());
        assertFalse((Boolean) f.toRecord().get("on"));
        assertEquals(Status.FIRED, RunChecks.noFiber("img", 0, 1000, ON).status());
    }

    @Test
    void oneMessageForTheRunNamesImagesValuesLimitAndAdvice() {
        List<Finding> all = new java.util.ArrayList<>();
        all.add(RunChecks.noFiber("image A", 0, 1000, ON));
        all.add(RunChecks.noFiber("image B", 0, 1000, ON));
        all.add(RunChecks.noFiber("image C", 10, 1000, ON));
        all.add(RunChecks.emptyArea("image B", 140, 1000, ON));
        String msg = RunChecks.message(all, Map.of(Guard.EMPTY_AREA, "Redraw it."));
        assertTrue(msg.startsWith("Empty area (G5): image B 14.0 % (limit 5.0 %). Redraw it."), msg);
        assertTrue(msg.contains("No fiber (G7): image A; image B."), msg);
        assertFalse(msg.contains("image C"), msg);
    }

    @Test
    void recordCarriesEveryField() {
        Map<String, Object> r = RunChecks.emptyArea("img", 140, 1000, ON).toRecord();
        assertEquals("G5", r.get("guard"));
        assertEquals(true, r.get("on"));
        assertEquals(true, r.get("fired"));
        assertEquals(0.14, (Double) r.get("value"), 1e-12);
        assertEquals(0.05, (Double) r.get("limit"), 1e-12);
    }
}
