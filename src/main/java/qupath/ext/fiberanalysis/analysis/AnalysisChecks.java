/*
 * Copyright 2026 Mike Nelson and contributors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package qupath.ext.fiberanalysis.analysis;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import qupath.ext.fiberanalysis.checks.RunChecks;
import qupath.ext.fiberanalysis.checks.RunChecks.Finding;
import qupath.ext.fiberanalysis.checks.RunChecks.Guard;
import qupath.ext.fiberanalysis.checks.RunChecks.Histogram;
import qupath.ext.fiberanalysis.checks.RunChecks.ImageKind;
import qupath.ext.fiberanalysis.checks.RunChecks.Settings;
import qupath.ext.fiberanalysis.checks.RunChecks.Status;
import qupath.fx.dialogs.Dialogs;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ImageServer;

/**
 * Fiber Analysis's side of the run checks: turns what Python measured per annotation into
 * {@link RunChecks} findings, keeps them for a run or a whole batch, writes {@code checks.json}
 * into each run folder and shows one message.
 */
final class AnalysisChecks {

    private static final Logger logger = LoggerFactory.getLogger(AnalysisChecks.class);

    /** What to do, worded for this extension. */
    static final Map<Guard, String> ADVICE = advice();

    private static Map<Guard, String> advice() {
        Map<Guard, String> m = new EnumMap<>(Guard.class);
        m.put(
                Guard.DEBRIS,
                "Look for debris, dust or folds. To leave them out, set \"Ignore above\" (Run dialog, section 2)"
                        + " to a gray level above the collagen and below the debris.");
        m.put(
                Guard.CLIPPED,
                "These fiber pixels sit at the image's largest value, so they are saturated and their"
                        + " brightness is clipped.");
        m.put(
                Guard.FEW_FIBERS,
                "In most windows the order parameter cannot be told from random directions: a window holds"
                        + " too few fibers (the usual ridge count is given above). Larger windows hold more fibers"
                        + " (Window size, Run dialog section 3); or read the order parameter only where the ridge"
                        + " count is high.");
        return m;
    }

    /**
     * What Python measured on one annotation's analyzed pixels; tiles of one annotation add up.
     *
     * @param counts       histogram counts, or null when the mask came without a threshold
     * @param binWidth     histogram bin width
     * @param unit         "gray level" or "response"
     * @param cut          the threshold in that unit, NaN when none
     * @param zonePx       analysis-zone pixels (ignored pixels left out)
     * @param emptyPx      zone pixels in never-imaged blocks
     * @param fiberPx      fiber pixels in the zone
     * @param clippedPx    fiber pixels at the data type's maximum
     */
    record Measured(
            long[] counts,
            double binWidth,
            String unit,
            double cut,
            long zonePx,
            long emptyPx,
            long fiberPx,
            long clippedPx) {

        /**
         * @param json the script's {@code check_inputs_json}, or null when the script sent none
         * @return the measurement, or null when there is none
         */
        static Measured parse(Object json) {
            if (json == null) return null;
            JsonElement e = JsonParser.parseString(String.valueOf(json));
            if (!e.isJsonObject() || !e.getAsJsonObject().has("zone_pixels")) return null;
            JsonObject o = e.getAsJsonObject();
            long[] counts = null;
            double width = Double.NaN;
            double cut = Double.NaN;
            String unit = null;
            if (o.has("cut") && !o.get("cut").isJsonNull()) {
                cut = o.get("cut").getAsDouble();
                width = o.get("bin_width").getAsDouble();
                unit = o.get("unit").getAsString();
                JsonArray pairs = o.getAsJsonArray("counts");
                int n = 0;
                for (JsonElement p : pairs)
                    n = Math.max(n, p.getAsJsonArray().get(0).getAsInt() + 1);
                counts = new long[n];
                for (JsonElement p : pairs) {
                    JsonArray a = p.getAsJsonArray();
                    counts[a.get(0).getAsInt()] += a.get(1).getAsLong();
                }
            }
            return new Measured(
                    counts,
                    width,
                    unit,
                    cut,
                    o.get("zone_pixels").getAsLong(),
                    o.get("empty_block_zone_pixels").getAsLong(),
                    o.get("fiber_pixels").getAsLong(),
                    o.get("clipped_fiber_pixels").getAsLong());
        }

        /**
         * @param other another tile of the same annotation, or null
         * @return the two added up; without a histogram when the tiles disagree on its scale
         */
        Measured plus(Measured other) {
            if (other == null) return this;
            long[] c = null;
            boolean same = counts != null
                    && other.counts != null
                    && binWidth == other.binWidth
                    && Double.compare(cut, other.cut) == 0;
            if (same) {
                c = new long[Math.max(counts.length, other.counts.length)];
                for (int i = 0; i < counts.length; i++) c[i] += counts[i];
                for (int i = 0; i < other.counts.length; i++) c[i] += other.counts[i];
            }
            return new Measured(
                    c,
                    same ? binWidth : Double.NaN,
                    same ? unit : null,
                    same ? cut : Double.NaN,
                    zonePx + other.zonePx,
                    emptyPx + other.emptyPx,
                    fiberPx + other.fiberPx,
                    clippedPx + other.clippedPx);
        }
    }

    /**
     * Alignment and ridge count of each window, from a {@code windows.json}.
     *
     * @param windowsJson the file
     * @return {alignment, ridge count}, or null when the file is missing or has no ridge counts
     */
    static double[][] windowAlignment(Path windowsJson) {
        if (windowsJson == null || !Files.isRegularFile(windowsJson)) return null;
        try {
            JsonObject o = JsonParser.parseString(Files.readString(windowsJson)).getAsJsonObject();
            JsonArray ws = o.getAsJsonArray("windows");
            List<double[]> pairs = new ArrayList<>();
            boolean anyCount = false;
            for (JsonElement el : ws) {
                JsonObject w = el.getAsJsonObject();
                if (w.has("included")
                        && !w.get("included").isJsonNull()
                        && !w.get("included").getAsBoolean()) continue;
                double a = num(w, "order_parameter");
                double n = num(w, "n_fibers");
                if (!Double.isNaN(n)) anyCount = true;
                pairs.add(new double[] {a, n});
            }
            if (!anyCount) return null;
            double[][] out = new double[2][pairs.size()];
            for (int i = 0; i < pairs.size(); i++) {
                out[0][i] = pairs.get(i)[0];
                out[1][i] = pairs.get(i)[1];
            }
            return out;
        } catch (Exception ex) {
            logger.debug("Could not read {} for the run checks: {}", windowsJson, ex.getMessage());
            return null;
        }
    }

    private static double num(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsDouble() : Double.NaN;
    }

    /**
     * Every per-annotation check.
     *
     * @param subject      image and annotation, as the message names it
     * @param m            what Python measured, or null when nothing was
     * @param windowsJson  the annotation's windows.json, or null
     * @param windowsOn    whether the run measured windows
     * @param s            settings
     * @return the findings
     */
    static List<Finding> evaluate(String subject, Measured m, Path windowsJson, boolean windowsOn, Settings s) {
        List<Finding> out = new ArrayList<>();
        if (m == null) {
            for (Guard g : List.of(
                    Guard.THRESHOLD_SENSITIVE,
                    Guard.DEBRIS,
                    Guard.BACKGROUND,
                    Guard.CLIPPED,
                    Guard.EMPTY_AREA,
                    Guard.NO_FIBER)) {
                out.add(
                        s.isOn(g)
                                ? new Finding(
                                        g, subject, Status.NOT_CHECKED, Double.NaN, Double.NaN, "", "not measured")
                                : new Finding(g, subject, Status.OFF, Double.NaN, Double.NaN, "", "check off"));
            }
        } else {
            Histogram h = m.counts() == null ? null : new Histogram(m.counts(), m.binWidth());
            out.addAll(RunChecks.intensity(subject, h, m.cut(), s));
            out.add(RunChecks.clipped(subject, m.clippedPx(), m.fiberPx(), s));
            out.add(RunChecks.emptyArea(subject, m.emptyPx(), m.zonePx(), s));
            out.add(RunChecks.noFiber(subject, m.fiberPx(), m.zonePx(), s));
        }
        double[][] al = windowsOn ? windowAlignment(windowsJson) : null;
        if (al != null) out.add(RunChecks.fewFibers(subject, al[0], al[1], s));
        else if (!s.isOn(Guard.FEW_FIBERS)) out.add(RunChecks.fewFibers(subject, null, null, s));
        else {
            out.add(new Finding(
                    Guard.FEW_FIBERS,
                    subject,
                    Status.NOT_CHECKED,
                    Double.NaN,
                    Double.NaN,
                    "",
                    windowsOn
                            ? "no ridge count per window: it needs Straightness with tortuosity on"
                            : "no windows were measured"));
        }
        return out;
    }

    /**
     * @param data   the image
     * @param choice the source-channel choice
     * @return what kind of image it is, for G3; null when it cannot be read
     */
    static ImageKind kindOf(ImageData<BufferedImage> data, String choice) {
        if (data == null || data.getServer() == null) return null;
        try {
            ImageServer<BufferedImage> server = data.getServer();
            String channel = choice;
            if (SourceChannel.bandIndex(server, choice) < 0 && server.nChannels() == 1) {
                channel = server.getChannel(0).getName();
            }
            return new ImageKind(
                    channel,
                    server.getPixelType().name(),
                    data.getImageType() == null ? "UNSET" : data.getImageType().name());
        } catch (Exception ex) {
            logger.debug("Could not read the image kind: {}", ex.getMessage());
            return null;
        }
    }

    /** @return the kind as a JSON-ready map, for a calibration file */
    static Map<String, Object> kindRecord(ImageKind k) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("channel", k.channel());
        m.put("pixel_type", k.bitDepth());
        m.put("image_type", k.imageType());
        return m;
    }

    /**
     * @param o a map written by {@link #kindRecord}, or null
     * @return the kind, or null
     */
    static ImageKind kindFrom(JsonObject o) {
        if (o == null || !o.has("channel") || !o.has("pixel_type") || !o.has("image_type")) return null;
        return new ImageKind(
                o.get("channel").getAsString(),
                o.get("pixel_type").getAsString(),
                o.get("image_type").getAsString());
    }

    /**
     * @param name   a calibration
     * @param projDir the project folder
     * @return the first kind of image it was fitted on, or null when it predates the record
     */
    static ImageKind calibrationKind(String name, Path projDir) {
        if (name == null || name.isBlank() || projDir == null) return null;
        try {
            Path f = projDir.resolve("fiber-analysis").resolve("calibration_" + name + ".json");
            if (!Files.isRegularFile(f)) return null;
            JsonObject o = JsonParser.parseString(Files.readString(f)).getAsJsonObject();
            JsonObject cp = o.has("calibration_params") ? o.getAsJsonObject("calibration_params") : null;
            if (cp == null || !cp.has("image_kinds")) return null;
            JsonArray a = cp.getAsJsonArray("image_kinds");
            return a.isEmpty() ? null : kindFrom(a.get(0).getAsJsonObject());
        } catch (Exception ex) {
            logger.debug("Could not read the image kinds of calibration {}: {}", name, ex.getMessage());
            return null;
        }
    }

    /**
     * Remembers the image a Manual threshold was just set on.
     *
     * @param data   the image open in the dialog, or null
     * @param choice the source-channel choice
     */
    static void recordManualThresholdImage(ImageData<BufferedImage> data, String choice) {
        ImageKind k = kindOf(data, choice);
        if (k == null) return;
        Map<String, Object> m = kindRecord(k);
        m.put("name", FiberAnalysisWorkflow.imageNameOf(data));
        qupath.ext.fiberanalysis.preferences.FiberAnalysisPreferences.setManualThresholdImage(
                new com.google.gson.Gson().toJson(m));
    }

    private static JsonObject manualRecord() {
        String s = qupath.ext.fiberanalysis.preferences.FiberAnalysisPreferences.getManualThresholdImage();
        if (s == null || s.isBlank()) return null;
        try {
            return JsonParser.parseString(s).getAsJsonObject();
        } catch (Exception ex) {
            return null;
        }
    }

    /** @return the kind of image a Manual threshold was last set on, or null */
    static ImageKind manualThresholdKind() {
        return kindFrom(manualRecord());
    }

    /** @return the name of that image, for the message */
    static String manualThresholdImageName() {
        JsonObject o = manualRecord();
        return o != null && o.has("name") ? o.get("name").getAsString() : "an unrecorded image";
    }

    /**
     * The findings of one run, or of a batch of runs, and the one message about them.
     */
    static final class Collector {

        private final Settings settings;
        private final List<Finding> all = new ArrayList<>();
        private final List<Finding> shared = new ArrayList<>();

        Collector(Settings settings) {
            this.settings = settings;
        }

        Settings settings() {
            return settings;
        }

        /** @return true when the debris check is on, so a fitted cut's debris warning joins the run message */
        boolean takesFitDebris() {
            return settings.isOn(Guard.DEBRIS);
        }

        /**
         * A finding that belongs to every run of this collector, such as a pooled fit captured by
         * debris or a mixed batch.
         *
         * @param f the finding
         */
        synchronized void addShared(Finding f) {
            shared.add(f);
            all.add(f);
        }

        /**
         * The debris warning of a fitted threshold, as a G2 finding.
         *
         * @param warning the warning text
         */
        void addFitDebris(String warning) {
            addShared(new Finding(
                    Guard.DEBRIS, "the fitted threshold", Status.FIRED, Double.NaN, Double.NaN, "", warning));
        }

        /**
         * Records one run: {@code checks.json} in its folder and its message in {@code run_notes.txt}.
         *
         * @param outputRoot the run folder
         * @param findings   the run's own findings
         */
        synchronized void recordRun(Path outputRoot, List<Finding> findings) {
            all.addAll(findings);
            List<Finding> run = new ArrayList<>(shared);
            run.addAll(findings);
            Map<String, Object> rec = new LinkedHashMap<>();
            rec.put("enabled", settings.enabled());
            Map<String, Object> limits = new LinkedHashMap<>();
            limits.put("G1_area_change", settings.sensitivityLimit());
            limits.put("G2_p999_over_median", settings.debrisRatio());
            limits.put("G4_clipped_share", settings.clippedShare());
            limits.put("G5_empty_share", settings.emptyShare());
            limits.put("G6_random_window_share", settings.randomAlignedShare());
            rec.put("limits", limits);
            List<Map<String, Object>> list = new ArrayList<>();
            for (Finding f : run) list.add(f.toRecord());
            rec.put("checks", list);
            if (outputRoot == null) return;
            try {
                Files.createDirectories(outputRoot);
                Files.writeString(
                        outputRoot.resolve("checks.json"),
                        new GsonBuilder()
                                .setPrettyPrinting()
                                .serializeNulls()
                                .create()
                                .toJson(rec));
                String text = RunChecks.message(run, ADVICE);
                if (text != null) {
                    Files.writeString(
                            outputRoot.resolve("run_notes.txt"),
                            "Run checks:\n" + text + "\n",
                            StandardOpenOption.CREATE,
                            StandardOpenOption.APPEND);
                }
            } catch (IOException e) {
                logger.warn("Could not write the run checks: {}", e.getMessage());
            }
        }

        /** @return every finding so far */
        synchronized List<Finding> findings() {
            return List.copyOf(all);
        }

        /**
         * Logs the one message for everything collected and shows it, non-modal.
         *
         * @param title notification title
         * @return the message, or null when nothing fired
         */
        String announce(String title) {
            String text = RunChecks.message(findings(), ADVICE);
            if (text == null) {
                logger.info(settings.enabled() ? "Run checks: nothing to report" : "Run checks: switched off");
                return null;
            }
            logger.warn("Run checks:\n{}", text);
            if (HeadlessFx.isReady()) {
                HeadlessFx.runLater(() ->
                        Dialogs.showWarningNotification(title, "Check the results before trusting them:\n" + text));
            }
            return text;
        }
    }
}
