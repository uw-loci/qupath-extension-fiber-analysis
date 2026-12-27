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

import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Checks on a finished run that warn and record, and never change a result.
 *
 * <p>Each check takes numbers measured on the analyzed pixels (a histogram of the thresholded
 * values, pixel counts, per-window alignment) and returns a {@link Finding}: fired, passed, not
 * checked (with the reason) or switched off. Every finding is recorded, so "no warning" can be told
 * apart from "check off". {@link #message} turns the fired findings of a whole run into one text.
 *
 * <p>Plain Java: no JavaFX, no QuPath project. The same file is used by Fiber Analysis and Fiber
 * Tracing; only the package line differs.
 */
public final class RunChecks {

    /** The checks. {@link #BACKGROUND} is recorded and never fires. */
    public enum Guard {
        THRESHOLD_SENSITIVE("G1", "Threshold-sensitive"),
        DEBRIS("G2", "Debris"),
        WRONG_IMAGE("G3", "Wrong kind of image"),
        CLIPPED("G4", "Clipped collagen"),
        EMPTY_AREA("G5", "Empty area"),
        FEW_FIBERS("G6", "Too few fibers for alignment"),
        NO_FIBER("G7", "No fiber"),
        MIXED_BATCH("G8", "Mixed batch"),
        BACKGROUND("BG", "Background level");

        private final String code;
        private final String title;

        Guard(String code, String title) {
            this.code = code;
            this.title = title;
        }

        /** @return the short code, such as G1 */
        public String code() {
            return code;
        }

        /** @return the name shown to the user */
        public String title() {
            return title;
        }
    }

    /** What a check concluded. */
    public enum Status {
        FIRED,
        PASSED,
        NOT_CHECKED,
        OFF
    }

    /**
     * One check on one image or region.
     *
     * @param guard   the check
     * @param subject the image or region it was computed on
     * @param status  what it concluded
     * @param value   the measured number, NaN when not measured
     * @param limit   the limit it was compared with, NaN when there is none
     * @param unit    how value and limit read: "share", "ratio", "pixels" or "count"
     * @param note    why it was not checked, or what differs; may be empty
     */
    public record Finding(
            Guard guard, String subject, Status status, double value, double limit, String unit, String note) {

        /** @return true when the check fired */
        public boolean fired() {
            return status == Status.FIRED;
        }

        /** @return the finding as a map for a JSON run record */
        public Map<String, Object> toRecord() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("guard", guard.code());
            m.put("name", guard.title());
            m.put("subject", subject);
            m.put("on", status != Status.OFF);
            m.put("fired", status == Status.FIRED);
            m.put("status", status.name().toLowerCase(Locale.ROOT));
            m.put("value", Double.isFinite(value) ? value : null);
            m.put("limit", Double.isFinite(limit) ? limit : null);
            m.put("unit", unit);
            if (note != null && !note.isEmpty()) m.put("note", note);
            return m;
        }
    }

    /**
     * Which checks run, and their limits. Every limit is a preference the user can see.
     *
     * @param enabled            master switch; false switches every check off
     * @param on                 the checks switched on
     * @param sensitivityLimit   G1: change of the fiber area, as a share of itself, when the cut moves
     *                           from -10 % to +10 %
     * @param debrisRatio        G2: brightest 0.1 % of fiber pixels over the median fiber pixel
     * @param clippedShare       G4: share of fiber pixels at or above the white point
     * @param emptyShare         G5: share of the region in blocks that are entirely 0
     * @param randomAlignedShare G6: share of measured pieces whose alignment random directions reach
     *                           more than 1 time in 20
     * @param pixelSizeTolerance G8: relative pixel-size difference that still counts as the same
     */
    public record Settings(
            boolean enabled,
            Set<Guard> on,
            double sensitivityLimit,
            double debrisRatio,
            double clippedShare,
            double emptyShare,
            double randomAlignedShare,
            double pixelSizeTolerance) {

        public Settings {
            on = on == null || on.isEmpty() ? EnumSet.noneOf(Guard.class) : EnumSet.copyOf(on);
        }

        /** @return every check on, at the default limits */
        public static Settings defaults() {
            return new Settings(true, EnumSet.allOf(Guard.class), 0.50, 15.0, 0.01, 0.05, 0.50, 0.02);
        }

        /**
         * @param g a check
         * @return true when it runs
         */
        public boolean isOn(Guard g) {
            return enabled && on.contains(g);
        }
    }

    /**
     * Counts of analyzed values in equal bins. Bin {@code i} holds the values that round to
     * {@code i * binWidth}; for integer gray levels and a bin width of 1, bin {@code i} is gray
     * level {@code i}.
     *
     * @param counts   pixels per bin
     * @param binWidth width of a bin, in the unit of the values and the cut
     */
    public record Histogram(long[] counts, double binWidth) {

        public Histogram {
            Objects.requireNonNull(counts, "counts");
            if (!(binWidth > 0) || !Double.isFinite(binWidth)) {
                throw new IllegalArgumentException("bin width must be positive, not " + binWidth);
            }
            counts = counts.clone();
        }

        /**
         * Builds a histogram from (bin, count) pairs.
         *
         * @param pairs    each {@code {bin, count}}
         * @param binWidth width of a bin
         * @return the histogram
         */
        public static Histogram ofSparse(Collection<long[]> pairs, double binWidth) {
            int n = 0;
            for (long[] p : pairs) n = (int) Math.max(n, p[0] + 1);
            long[] c = new long[n];
            for (long[] p : pairs) {
                if (p[0] < 0) throw new IllegalArgumentException("negative bin " + p[0]);
                c[(int) p[0]] += p[1];
            }
            return new Histogram(c, binWidth);
        }

        /** @return the value bin {@code i} stands for */
        public double value(int i) {
            return i * binWidth;
        }

        /** @return pixels counted */
        public long total() {
            long t = 0;
            for (long c : counts) t += c;
            return t;
        }

        /** @return the first bin whose value is at or above {@code v} */
        int firstBinAtOrAbove(double v) {
            double k = Math.ceil(v / binWidth - 1e-9);
            if (k <= 0) return 0;
            return k >= counts.length ? counts.length : (int) k;
        }

        /**
         * @param v a value
         * @return pixels at or above it
         */
        public long countAtOrAbove(double v) {
            long t = 0;
            for (int i = firstBinAtOrAbove(v); i < counts.length; i++) t += counts[i];
            return t;
        }

        /**
         * Quantile of the values in bins {@code [from, to)}, interpolated between neighboring ranks
         * as numpy's default percentile is.
         *
         * @return the quantile, NaN when the range holds nothing
         */
        double quantile(int from, int to, double q) {
            long n = 0;
            for (int i = from; i < to; i++) n += counts[i];
            if (n == 0) return Double.NaN;
            double pos = q * (n - 1);
            long lo = (long) Math.floor(pos);
            long hi = (long) Math.ceil(pos);
            double vlo = Double.NaN;
            double vhi = Double.NaN;
            long seen = 0;
            for (int i = from; i < to && Double.isNaN(vhi); i++) {
                long c = counts[i];
                if (c == 0) continue;
                if (Double.isNaN(vlo) && lo < seen + c) vlo = value(i);
                if (hi < seen + c) vhi = value(i);
                seen += c;
            }
            return vlo + (pos - lo) * (vhi - vlo);
        }
    }

    /**
     * What kind of image a threshold applies to.
     *
     * @param channel   name of the analyzed channel
     * @param bitDepth  pixel type, such as UINT16
     * @param imageType image type, such as FLUORESCENCE; null or UNSET when not set
     */
    public record ImageKind(String channel, String bitDepth, String imageType) {

        /**
         * QuPath sets an image's type when the image is first opened, so an image never opened
         * reads UNSET; an unset type is not compared.
         *
         * @return the parts that differ from {@code other}, empty when none
         */
        List<String> differences(ImageKind other) {
            List<String> d = new ArrayList<>();
            if (!Objects.equals(channel, other.channel)) d.add("channel " + other.channel + " vs " + channel);
            if (!Objects.equals(bitDepth, other.bitDepth)) d.add("pixel type " + other.bitDepth + " vs " + bitDepth);
            if (isSet(imageType) && isSet(other.imageType) && !imageType.equals(other.imageType))
                d.add("image type " + other.imageType + " vs " + imageType);
            return d;
        }

        private static boolean isSet(String type) {
            return type != null && !type.isBlank() && !"UNSET".equals(type);
        }
    }

    /** Fewest fiber pixels for a 99.9th percentile to mean anything. */
    static final int MIN_DEBRIS_SAMPLES = 200;

    /** At most this many images are named per check in a message; the record names all. */
    static final int MESSAGE_SUBJECTS = 10;

    private RunChecks() {}

    private static Finding off(Guard g, String subject) {
        return new Finding(g, subject, Status.OFF, Double.NaN, Double.NaN, "", "check off");
    }

    private static Finding notChecked(Guard g, String subject, String why) {
        return new Finding(g, subject, Status.NOT_CHECKED, Double.NaN, Double.NaN, "", why);
    }

    private static Finding compare(Guard g, String subject, double value, double limit, String unit) {
        return new Finding(g, subject, value > limit ? Status.FIRED : Status.PASSED, value, limit, unit, "");
    }

    /**
     * G1, G2 and the background level of one region, from the histogram of its analyzed values.
     *
     * @param subject the image or region
     * @param h       histogram of the values the threshold was applied to, or null when none
     * @param cut     the threshold, in the histogram's unit; NaN when the mask came without one
     * @param s       settings
     * @return the findings for G1, G2 and the background level, in that order
     */
    public static List<Finding> intensity(String subject, Histogram h, double cut, Settings s) {
        List<Finding> out = new ArrayList<>(3);
        String none = h == null || !Double.isFinite(cut)
                ? "no threshold: the fiber mask was not cut from these pixels"
                : h.total() == 0 ? "no analyzed pixels" : cut <= 0 ? "the threshold is 0" : null;
        long fiber = none == null ? h.countAtOrAbove(cut) : 0;
        if (none == null && fiber == 0) none = "no pixel at or above the threshold";

        if (!s.isOn(Guard.THRESHOLD_SENSITIVE)) out.add(off(Guard.THRESHOLD_SENSITIVE, subject));
        else if (none != null) out.add(notChecked(Guard.THRESHOLD_SENSITIVE, subject, none));
        else {
            double change = (h.countAtOrAbove(0.9 * cut) - h.countAtOrAbove(1.1 * cut)) / (double) fiber;
            out.add(compare(Guard.THRESHOLD_SENSITIVE, subject, change, s.sensitivityLimit(), "share"));
        }

        if (!s.isOn(Guard.DEBRIS)) out.add(off(Guard.DEBRIS, subject));
        else if (none != null) out.add(notChecked(Guard.DEBRIS, subject, none));
        else if (fiber < MIN_DEBRIS_SAMPLES) {
            out.add(notChecked(
                    Guard.DEBRIS, subject, fiber + " fiber pixels, fewer than " + MIN_DEBRIS_SAMPLES + " needed"));
        } else {
            int from = h.firstBinAtOrAbove(cut);
            int to = h.counts().length;
            double median = h.quantile(from, to, 0.5);
            double top = h.quantile(from, to, 0.999);
            out.add(
                    median > 0
                            ? compare(Guard.DEBRIS, subject, top / median, s.debrisRatio(), "ratio")
                            : notChecked(Guard.DEBRIS, subject, "the median fiber value is 0"));
        }

        if (!s.isOn(Guard.BACKGROUND)) out.add(off(Guard.BACKGROUND, subject));
        else if (h == null || !Double.isFinite(cut) || cut <= 0 || h.total() == 0) {
            out.add(notChecked(Guard.BACKGROUND, subject, none == null ? "no analyzed pixels" : none));
        } else {
            double median = h.quantile(0, h.firstBinAtOrAbove(cut), 0.5);
            out.add(
                    Double.isNaN(median)
                            ? notChecked(Guard.BACKGROUND, subject, "no pixel below the threshold")
                            : new Finding(
                                    Guard.BACKGROUND,
                                    subject,
                                    Status.PASSED,
                                    median / cut,
                                    Double.NaN,
                                    "share",
                                    "median below the threshold, as a share of it; recorded only"));
        }
        return out;
    }

    /**
     * G4: fiber pixels at or above the white point or the data type's maximum.
     *
     * @param subject the image or region
     * @param clipped fiber pixels at or above it
     * @param fiber   fiber pixels
     * @param s       settings
     * @return the finding
     */
    public static Finding clipped(String subject, long clipped, long fiber, Settings s) {
        if (!s.isOn(Guard.CLIPPED)) return off(Guard.CLIPPED, subject);
        if (clipped < 0) return notChecked(Guard.CLIPPED, subject, "not measured");
        if (fiber <= 0) return notChecked(Guard.CLIPPED, subject, "no fiber pixels");
        return compare(Guard.CLIPPED, subject, clipped / (double) fiber, s.clippedShare(), "share");
    }

    /**
     * G5: area in blocks that are entirely 0, never imaged.
     *
     * @param subject the image or region
     * @param empty   region pixels in such blocks, negative when not measured
     * @param region  region pixels
     * @param s       settings
     * @return the finding
     */
    public static Finding emptyArea(String subject, long empty, long region, Settings s) {
        if (!s.isOn(Guard.EMPTY_AREA)) return off(Guard.EMPTY_AREA, subject);
        if (empty < 0) return notChecked(Guard.EMPTY_AREA, subject, "not measured");
        if (region <= 0) return notChecked(Guard.EMPTY_AREA, subject, "the region has no pixels");
        return compare(Guard.EMPTY_AREA, subject, empty / (double) region, s.emptyShare(), "share");
    }

    /**
     * Alignment that random directions reach 1 time in 20: {@code sqrt(ln 20 / n)}.
     *
     * @param n independent pieces (fibers), not pixels
     * @return the limit, NaN when n is below 1
     */
    public static double randomAlignment(double n) {
        return n >= 1 ? Math.sqrt(Math.log(20.0) / n) : Double.NaN;
    }

    /**
     * G6: pieces whose alignment cannot be told from random directions at their fiber count.
     *
     * @param subject   the image or region
     * @param alignment alignment of each piece (a window, or the whole image), 0 to 1
     * @param fibers    fibers in each piece
     * @param s         settings
     * @return the finding; its value is the share of measured pieces below the random limit
     */
    public static Finding fewFibers(String subject, double[] alignment, double[] fibers, Settings s) {
        if (!s.isOn(Guard.FEW_FIBERS)) return off(Guard.FEW_FIBERS, subject);
        if (alignment == null || fibers == null || alignment.length != fibers.length) {
            return notChecked(Guard.FEW_FIBERS, subject, "no alignment with a fiber count");
        }
        int measured = 0;
        int below = 0;
        double[] counts = new double[alignment.length];
        for (int i = 0; i < alignment.length; i++) {
            double limit = randomAlignment(fibers[i]);
            if (!Double.isFinite(alignment[i]) || Double.isNaN(limit)) continue;
            counts[measured++] = fibers[i];
            if (alignment[i] < limit) below++;
        }
        if (measured == 0) return notChecked(Guard.FEW_FIBERS, subject, "no piece with both an alignment and fibers");
        double[] used = java.util.Arrays.copyOf(counts, measured);
        java.util.Arrays.sort(used);
        double median = measured % 2 == 1 ? used[measured / 2] : (used[measured / 2 - 1] + used[measured / 2]) / 2;
        Finding f = compare(Guard.FEW_FIBERS, subject, below / (double) measured, s.randomAlignedShare(), "share");
        String note = String.format(
                Locale.ROOT,
                "%d of %d; usually %s fibers each, where random directions reach %.2f",
                below,
                measured,
                median == Math.rint(median) ? String.valueOf((long) median) : String.valueOf(median),
                Math.min(1.0, randomAlignment(median)));
        return new Finding(f.guard(), subject, f.status(), f.value(), f.limit(), f.unit(), note);
    }

    /**
     * G7: no fiber at the threshold.
     *
     * @param subject the image or region
     * @param fiber   fiber pixels in the region
     * @param region  region pixels
     * @param s       settings
     * @return the finding
     */
    public static Finding noFiber(String subject, long fiber, long region, Settings s) {
        if (!s.isOn(Guard.NO_FIBER)) return off(Guard.NO_FIBER, subject);
        if (region <= 0) return notChecked(Guard.NO_FIBER, subject, "the region has no pixels");
        return new Finding(Guard.NO_FIBER, subject, fiber <= 0 ? Status.FIRED : Status.PASSED, fiber, 0, "pixels", "");
    }

    /**
     * G3: images of another kind than the one the threshold was set on.
     *
     * @param reference     kind of the image the threshold was set on, or null when unknown
     * @param referenceName that image, for the message
     * @param images        kind of each analyzed image
     * @param s             settings
     * @return one finding per image
     */
    public static List<Finding> wrongImage(
            ImageKind reference, String referenceName, Map<String, ImageKind> images, Settings s) {
        List<Finding> out = new ArrayList<>();
        for (Map.Entry<String, ImageKind> e : images.entrySet()) {
            if (!s.isOn(Guard.WRONG_IMAGE)) out.add(off(Guard.WRONG_IMAGE, e.getKey()));
            else if (reference == null || e.getValue() == null) {
                out.add(notChecked(Guard.WRONG_IMAGE, e.getKey(), "the image the threshold was set on is not known"));
            } else {
                List<String> d = reference.differences(e.getValue());
                out.add(new Finding(
                        Guard.WRONG_IMAGE,
                        e.getKey(),
                        d.isEmpty() ? Status.PASSED : Status.FIRED,
                        d.size(),
                        0,
                        "count",
                        d.isEmpty() ? "" : String.join(", ", d) + " (threshold set on " + referenceName + ")"));
            }
        }
        return out;
    }

    /**
     * G8: images in one batch with different pixel sizes or recorded settings.
     *
     * @param pixelSizes analyzed pixel size of each image; NaN when unknown
     * @param settings   a key for each image's recorded settings
     * @param s          settings
     * @return the finding for the batch
     */
    public static Finding mixedBatch(Map<String, Double> pixelSizes, Map<String, String> settings, Settings s) {
        String subject = "batch of " + Math.max(pixelSizes.size(), settings.size()) + " image(s)";
        if (!s.isOn(Guard.MIXED_BATCH)) return off(Guard.MIXED_BATCH, subject);
        double lo = Double.POSITIVE_INFINITY;
        double hi = 0;
        List<String> unknown = new ArrayList<>();
        for (Map.Entry<String, Double> e : pixelSizes.entrySet()) {
            double v = e.getValue() == null ? Double.NaN : e.getValue();
            if (!(v > 0)) {
                unknown.add(e.getKey());
                continue;
            }
            lo = Math.min(lo, v);
            hi = Math.max(hi, v);
        }
        List<String> d = new ArrayList<>();
        if (hi > 0 && hi / lo > 1 + s.pixelSizeTolerance()) {
            d.add(String.format(Locale.ROOT, "pixel sizes %.4g to %.4g um/px", lo, hi));
        }
        if (settings.values().stream().distinct().count() > 1) d.add("recorded settings differ");
        if (!unknown.isEmpty()) d.add("pixel size unknown for " + String.join(", ", unknown));
        Status st = d.isEmpty() ? Status.PASSED : Status.FIRED;
        return new Finding(Guard.MIXED_BATCH, subject, st, d.size(), 0, "count", String.join("; ", d));
    }

    /** @return what the user should do when a check fires, worded for any fiber extension */
    public static Map<Guard, String> defaultAdvice() {
        Map<Guard, String> m = new EnumMap<>(Guard.class);
        m.put(
                Guard.THRESHOLD_SENSITIVE,
                "The fiber area depends strongly on the exact threshold: compare the result at a second"
                        + " threshold before comparing images.");
        m.put(Guard.DEBRIS, "Look for debris, dust or folds and leave them out before comparing.");
        m.put(Guard.WRONG_IMAGE, "Set or calibrate the threshold on images of this kind.");
        m.put(Guard.CLIPPED, "Raise the white point, or the image is saturated.");
        m.put(Guard.EMPTY_AREA, "The region includes area that was never imaged: redraw it to leave that out.");
        m.put(Guard.FEW_FIBERS, "Their alignment cannot be told from random directions at this fiber count.");
        m.put(Guard.NO_FIBER, "Nothing reached the threshold: check the image and the threshold.");
        m.put(Guard.MIXED_BATCH, "Results at different pixel sizes or settings do not compare.");
        return m;
    }

    private static String format(Finding f) {
        if (!Double.isFinite(f.value())) return "";
        return switch (f.unit()) {
            case "share" -> String.format(Locale.ROOT, "%.1f %%", 100 * f.value());
            case "ratio" -> String.format(Locale.ROOT, "%.1f x", f.value());
            default -> String.format(Locale.ROOT, "%.0f", f.value());
        };
    }

    private static String formatLimit(Finding f) {
        if (!Double.isFinite(f.limit()) || f.unit().equals("pixels") || f.unit().equals("count")) return "";
        return switch (f.unit()) {
            case "share" -> String.format(Locale.ROOT, " (limit %.1f %%)", 100 * f.limit());
            case "ratio" -> String.format(Locale.ROOT, " (limit %.1f x)", f.limit());
            default -> "";
        };
    }

    /**
     * One text for the run: per check that fired, the images, the measured numbers, the limit and
     * what to do.
     *
     * @param findings every finding of the run
     * @param advice   what to do per check; checks missing here use {@link #defaultAdvice()}
     * @return the text, or null when nothing fired
     */
    public static String message(List<Finding> findings, Map<Guard, String> advice) {
        Map<Guard, List<Finding>> fired = new EnumMap<>(Guard.class);
        for (Finding f : findings) {
            if (f.fired())
                fired.computeIfAbsent(f.guard(), g -> new ArrayList<>()).add(f);
        }
        if (fired.isEmpty()) return null;
        Map<Guard, String> say = defaultAdvice();
        if (advice != null) say.putAll(advice);
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<Guard, List<Finding>> e : fired.entrySet()) {
            List<Finding> list = e.getValue();
            if (sb.length() > 0) sb.append("\n\n");
            sb.append(e.getKey().title()).append(" (").append(e.getKey().code()).append("): ");
            List<String> items = new ArrayList<>();
            for (Finding f : list.subList(0, Math.min(MESSAGE_SUBJECTS, list.size()))) {
                String v = format(f);
                String note = f.note() == null || f.note().isEmpty() ? "" : " - " + f.note();
                boolean unitless = f.unit().equals("pixels") || f.unit().equals("count");
                items.add(f.subject() + (v.isEmpty() || unitless ? "" : " " + v) + note);
            }
            sb.append(String.join("; ", items));
            if (list.size() > MESSAGE_SUBJECTS)
                sb.append("; and ").append(list.size() - MESSAGE_SUBJECTS).append(" more");
            sb.append(formatLimit(list.get(0))).append(". ").append(say.getOrDefault(e.getKey(), ""));
        }
        return sb.toString().trim();
    }
}
