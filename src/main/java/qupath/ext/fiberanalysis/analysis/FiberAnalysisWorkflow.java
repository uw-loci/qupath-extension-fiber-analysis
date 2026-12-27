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

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.awt.AlphaComposite;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.Shape;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.Window;
import org.apposed.appose.Service.Task;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.prep.PreparedGeometry;
import org.locationtech.jts.geom.prep.PreparedGeometryFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import qupath.ext.fiberanalysis.FiberAnalysisExtension;
import qupath.ext.fiberanalysis.checks.RunChecks;
import qupath.ext.fiberanalysis.preferences.FiberAnalysisPreferences;
import qupath.ext.fiberanalysis.service.ApposeFiberService;
import qupath.fx.dialogs.Dialogs;
import qupath.lib.common.ColorTools;
import qupath.lib.common.GeneralTools;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ImageServer;
import qupath.lib.images.servers.PixelCalibration;
import qupath.lib.objects.PathObject;
import qupath.lib.objects.PathObjects;
import qupath.lib.objects.classes.PathClass;
import qupath.lib.objects.hierarchy.PathObjectHierarchy;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;
import qupath.lib.regions.ImagePlane;
import qupath.lib.regions.RegionRequest;
import qupath.lib.roi.ROIs;
import qupath.lib.roi.interfaces.ROI;
import qupath.lib.scripting.QP;

/**
 * Orchestrates one Fiber Analysis run: for each selected annotation, read the
 * dilated bounding box from the image server, dispatch an Appose task with
 * {@link FiberAnalysisParams} -> Python {@code run_fiber_analysis.py}, parse
 * the result, and append an {@link AnnotationResult} card to the UI panel.
 *
 * <p>Modelled on {@code qupath.ext.ppm.analysis.PPMPerpendicularityWorkflow}
 * (overall shape) and its {@code createWindowDetections} helper for the
 * optional per-window PathObject path.
 */
public class FiberAnalysisWorkflow {

    /**
     * Project directory captured when the run was launched.
     *
     * <p>Must be resolved on the CALLING thread. {@code QP.setBatchProject} is
     * thread-local and the analysis runs on its own worker thread, so a
     * project set by a script is invisible from inside the run -- which is how
     * a calibrated run silently fell back to per-region Otsu for a whole
     * project.
     */
    private volatile Path projectDirAtLaunch;

    /** One Otsu / triangle cut for every annotation of the run, or null to pool at the start of the run. */
    private volatile Double runThreshold;

    private volatile String runThresholdSource;

    /** The project at launch; the worker thread cannot ask QP for it. */
    private volatile Project<BufferedImage> projectAtLaunch;

    /** Where "Use existing fiber mask" reads its mask; null when segmenting within the extension. */
    private volatile ExistingMask existingMask;

    /** Notes recorded with the run. */
    private volatile List<String> runNotes = List.of();
    /** The GLCM range fitted for this run; null while the settings give it. */
    private volatile GlcmRange.Fit runGlcmRange;

    /** False when a batch compares thresholds across the project once, at its end. */
    private volatile boolean checkProjectThresholds = true;

    /** The run checks; a batch supplies one for all its images and announces it at its end. */
    private volatile AnalysisChecks.Collector runChecks;

    private volatile boolean announceChecks = true;

    /** The image a Manual or pooled threshold was set on, for G3; null to work it out. */
    private volatile RunChecks.ImageKind thresholdKind;

    private volatile String thresholdKindName;

    private static final Logger logger = LoggerFactory.getLogger(FiberAnalysisWorkflow.class);

    /**
     * Largest region handed to Python in one piece, in read-scale pixels.
     * Chosen to sit under BOTH limits that bite here: Java's
     * Integer.MAX_VALUE raster cap, and PIL's decompression-bomb warning at
     * roughly 89 MP. Anything larger is tiled, so tissue size stops being a
     * failure mode.
     */
    private static final long TILE_BUDGET_PX = resolveTileBudget();

    /** @return the largest read, in pixels, analyzed in one piece; larger regions are tiled */
    static long tileBudgetPx() {
        return TILE_BUDGET_PX;
    }

    /** Largest stitched fiber-mask overlay for a tiled annotation, in pixels. */
    private static final long STITCHED_OVERLAY_MAX_PX = 16_000_000L;

    /** One note per tiled annotation of this run, written at the end of the run. */
    private final List<String> tiledNotes = new ArrayList<>();

    /**
     * Tile budget, overridable with {@code -Dfiber.tileBudgetPx=<n>}.
     *
     * <p>The override exists so a harness can run the SAME annotation at the
     * SAME downsample both tiled and untiled and compare the two. Without it,
     * forcing a region across the threshold means changing the downsample,
     * which changes the numbers for legitimate reasons and so cannot show
     * whether the tiled path agrees with the untiled one. Out of range values
     * fall back to the default rather than producing a grid nothing can read.
     *
     * @return the budget in read-scale pixels
     */
    private static long resolveTileBudget() {
        long dflt = 64_000_000L;
        String raw = System.getProperty("fiber.tileBudgetPx");
        if (raw == null || raw.isBlank()) return dflt;
        try {
            long v = Long.parseLong(raw.trim());
            if (v < 1_000_000L || v > 2_000_000_000L) {
                logger.warn("fiber.tileBudgetPx={} is outside [1e6, 2e9] -- using the default {}", v, dflt);
                return dflt;
            }
            logger.warn("fiber.tileBudgetPx override in effect: {} (default {})", v, dflt);
            return v;
        } catch (NumberFormatException ex) {
            logger.warn("fiber.tileBudgetPx={} is not a number -- using the default {}", raw, dflt);
            return dflt;
        }
    }

    /** Windows reserved device names (case-insensitive) for the filename sanitiser. */
    private static final Set<String> WINDOWS_RESERVED = Set.of(
            "CON", "PRN", "AUX", "NUL", "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9", "LPT1",
            "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9");

    /**
     * The UI panel that consumes per-annotation results. Held as {@code Object}
     * for backward compatibility with the dialog constructor signature
     * {@code (QuPathGUI, Object)}; in practice this is a
     * {@link qupath.ext.fiberanalysis.analysis.FiberAnalysisPanel} created by
     * {@link FiberAnalysisExtension#getOrCreatePanel()}. The panel exposes
     * {@code public void appendResult(AnnotationResult result)} which is
     * called per annotation on the JavaFX thread.
     */
    private final Object panel;

    /**
     * Constructs a workflow that will append per-annotation results to the
     * given panel. {@code panel} may be {@code null} for headless runs.
     */
    /**
     * Use a threshold pooled by the caller, so a batch run cuts every image at one value.
     *
     * @param thresholdNorm the cut on [0, 1]
     * @param source        how it was obtained, for the run record
     * @return this workflow
     */
    public FiberAnalysisWorkflow withRunThreshold(double thresholdNorm, String source) {
        this.runThreshold = thresholdNorm;
        this.runThresholdSource = source;
        return this;
    }

    /**
     * Use a GLCM gray range fitted by the caller, so a batch shares one range.
     *
     * @param fit the range
     * @return this workflow
     */
    public FiberAnalysisWorkflow withRunGlcmRange(GlcmRange.Fit fit) {
        this.runGlcmRange = fit;
        return this;
    }

    /**
     * Notes to record with the run (written to {@code run_notes.txt} and logged), such as a batch's
     * pixel-size decision.
     *
     * @param notes the notes
     * @return this workflow
     */
    public FiberAnalysisWorkflow withRunNotes(List<String> notes) {
        this.runNotes = List.copyOf(notes);
        return this;
    }

    /**
     * Record this run's checks with a batch's collector, which shows one message for the batch.
     *
     * @param checks the batch's collector
     * @return this workflow
     */
    FiberAnalysisWorkflow withChecks(AnalysisChecks.Collector checks) {
        this.runChecks = checks;
        this.announceChecks = false;
        return this;
    }

    /**
     * The image the threshold was set on, for the wrong-kind-of-image check.
     *
     * @param kind its kind
     * @param name its name, for the message
     * @return this workflow
     */
    FiberAnalysisWorkflow withThresholdImage(RunChecks.ImageKind kind, String name) {
        this.thresholdKind = kind;
        this.thresholdKindName = name;
        return this;
    }

    /**
     * Skip the end-of-run comparison with other images' thresholds; a batch makes it once.
     *
     * @return this workflow
     */
    public FiberAnalysisWorkflow withoutProjectThresholdCheck() {
        this.checkProjectThresholds = false;
        return this;
    }

    /** @return true when the run's threshold method is fitted per region and must be pooled instead */
    static boolean poolsThreshold(FiberAnalysisParams p) {
        return !"existing".equalsIgnoreCase(p.segSource()) && PooledThreshold.needsPooling(p.thresholdMethod());
    }

    /**
     * The region read around an annotation: its bounds padded by the zone width.
     *
     * @return {@code {x, y, w, h}} in full-resolution pixels
     */
    static int[] readBox(ROI roi, ImageServer<BufferedImage> server, double dilationPx) {
        int x = (int) roi.getBoundsX();
        int y = (int) roi.getBoundsY();
        int w = (int) Math.ceil(roi.getBoundsWidth());
        int h = (int) Math.ceil(roi.getBoundsHeight());
        int pad = (int) Math.ceil(dilationPx) + 5;
        int rx = Math.max(0, x - pad);
        int ry = Math.max(0, y - pad);
        return new int[] {
            rx, ry, Math.min(server.getWidth() - rx, w + 2 * pad), Math.min(server.getHeight() - ry, h + 2 * pad)
        };
    }

    /**
     * Whether a tile's read box overlaps the analysis zone.
     *
     * @param zone zone geometry, full-image pixels
     * @param x    tile x, full-image pixels
     * @param y    tile y, full-image pixels
     * @param w    tile width, full-image pixels
     * @param h    tile height, full-image pixels
     * @return true if any part of the zone lies in the tile
     */
    static boolean tileTouchesZone(PreparedGeometry zone, int x, int y, int w, int h) {
        return zone.intersects(zone.getGeometry().getFactory().toGeometry(new Envelope(x, x + w, y, y + h)));
    }

    /**
     * A tile's box in full-resolution pixels. The last tile in a row or column can reach up to
     * {@code ds - 1} pixels past the read region.
     *
     * @param box tile in region-local read pixels
     * @param rx  region x, full-resolution pixels
     * @param ry  region y, full-resolution pixels
     * @param ds  read downsample
     * @return {@code {x, y, w, h}} in full-resolution pixels
     */
    static int[] tileFullBox(TileGrid.Box box, int rx, int ry, double ds) {
        return new int[] {
            rx + (int) Math.round(box.x() * ds),
            ry + (int) Math.round(box.y() * ds),
            (int) Math.round(box.w() * ds),
            (int) Math.round(box.h() * ds)
        };
    }

    /**
     * Moves a read box's origin down to the window grid laid from the image origin, keeping its
     * far edges.
     *
     * @param box  {@code {x, y, w, h}} in full-resolution pixels
     * @param step the window stride in full-resolution pixels
     * @param imgW image width
     * @param imgH image height
     * @return the aligned box, clipped to the image
     */
    static int[] alignToGrid(int[] box, int step, int imgW, int imgH) {
        if (step <= 1) return box;
        int x = Math.floorDiv(box[0], step) * step;
        int y = Math.floorDiv(box[1], step) * step;
        int right = Math.min(imgW, box[0] + box[2]);
        int bottom = Math.min(imgH, box[1] + box[3]);
        return new int[] {x, y, right - x, bottom - y};
    }

    /**
     * The analysis regions of some annotations on one image, for pooling a threshold.
     *
     * @param p           the run's parameters
     * @param imageData   the image
     * @param annotations its annotations in the run
     * @return one region per annotation with a ROI
     */
    public static List<PooledThreshold.ZoneRegion> zoneRegions(
            FiberAnalysisParams p, ImageData<BufferedImage> imageData, List<PathObject> annotations) {
        ImageServer<BufferedImage> server = imageData.getServer();
        double px = resolvePixelSizeUm(p, imageData);
        double ds = Math.max(1.0, p.analysisDownsample());
        List<PooledThreshold.ZoneRegion> out = new ArrayList<>();
        for (PathObject ann : annotations) {
            ROI roi = ann.getROI();
            if (roi == null) continue;
            out.add(new PooledThreshold.ZoneRegion(server, roi, readBox(roi, server, p.borderZoneUm() / px), ds, px));
        }
        return out;
    }

    /** Most sample boxes a run-wide threshold reads. */
    static final int RUN_POOL_SAMPLES = 64;

    /**
     * One threshold for every annotation of a run, fitted on their analysis zones.
     *
     * @param p        the run's parameters
     * @param regions  the annotations' regions, from one or more images
     * @param workDir  scratch directory
     * @param progress status sink; may be null
     * @return the pooled threshold
     * @throws IOException if nothing could be sampled or the task failed
     */
    public static PooledThreshold.Result poolForRun(
            FiberAnalysisParams p,
            List<PooledThreshold.ZoneRegion> regions,
            Path workDir,
            java.util.function.Consumer<String> progress)
            throws IOException {
        return PooledThreshold.poolZones(
                regions, p.zoneMode(), p.borderZoneUm(), segmentationSettings(p), workDir, RUN_POOL_SAMPLES, progress);
    }

    /** @return how a run-wide threshold was obtained, for the run record */
    static String describeRunThreshold(PooledThreshold.Result r, int annotations) {
        String text = String.format(
                Locale.ROOT,
                "%s pooled over %d annotation(s) on %d image(s): %d sample(s) of their analysis zones (%d px)",
                "triangle".equals(r.method()) ? "Triangle" : "Otsu",
                annotations,
                r.images(),
                r.regions(),
                r.pixels());
        String warning = PooledThreshold.brightOutlierWarning(r);
        return warning == null ? text : text + ". WARNING: " + warning;
    }

    /**
     * Logs a fitted threshold that was captured by a few very bright pixels and tells the user.
     *
     * @param r     the fitted threshold
     * @param title notification title
     * @return the warning, or null when the fit looks ordinary
     */
    public static String reportBrightOutliers(PooledThreshold.Result r, String title) {
        return reportBrightOutliers(r, title, null);
    }

    /**
     * As {@link #reportBrightOutliers(PooledThreshold.Result, String)}, but when the run's debris
     * check is on the warning joins the run's one checks message instead of showing now.
     *
     * @param r      the fitted threshold
     * @param title  notification title
     * @param checks the run's checks, or null
     * @return the warning, or null when the fit looks ordinary
     */
    static String reportBrightOutliers(PooledThreshold.Result r, String title, AnalysisChecks.Collector checks) {
        String warning = PooledThreshold.brightOutlierWarning(r);
        if (warning == null) return null;
        String text = "The fitted threshold may be wrong: " + warning;
        logger.warn("{}", text);
        if (checks != null && checks.takesFitDebris()) checks.addFitDebris(text);
        else if (HeadlessFx.isReady()) HeadlessFx.runLater(() -> Dialogs.showWarningNotification(title, text));
        return text;
    }

    public FiberAnalysisWorkflow(Object panel) {
        this.panel = panel;
    }

    /**
     * Runs analysis for the supplied annotations. The call returns immediately;
     * actual work happens on a background thread. Progress is shown in a small
     * modal-less stage with two progress bars (one for annotation index, one
     * for the per-annotation Appose step). The QPSC project's
     * {@code DualProgressDialog} is NOT reachable from this extension because
     * we deliberately do not depend on {@code qupath-extension-qpsc}; the local
     * minimal progress UI below stands in for it (see 02_design.md section 4
     * cross-cutting decision on DualProgressDialog reachability).
     */
    public Thread runForAnnotations(
            FiberAnalysisParams params,
            List<PathObject> annotations,
            ImageData<BufferedImage> imageData,
            QuPathGUI qupath) {
        if (annotations == null || annotations.isEmpty()) {
            if (HeadlessFx.isReady()) Dialogs.showWarningNotification("Fiber Analysis", "No annotations selected.");
            else logger.warn("Fiber Analysis: no annotations selected (headless).");
            return null;
        }
        if (imageData == null || imageData.getServer() == null) {
            if (HeadlessFx.isReady()) Dialogs.showErrorMessage("Fiber Analysis", "No image data available.");
            else logger.error("Fiber Analysis: no image data available (headless).");
            return null;
        }

        // Resolve the project HERE, on the calling thread. QP.setBatchProject
        // is thread-local, so anything the worker thread asks for later comes
        // back empty.
        projectDirAtLaunch = resolveProjectDir();
        projectAtLaunch = qupath != null && qupath.getProject() != null ? qupath.getProject() : QP.getProject();
        if (projectDirAtLaunch != null) {
            logger.info("Project directory for this run: {}", projectDirAtLaunch);
        }

        Window owner = qupath != null ? qupath.getStage() : null;
        ProgressUi progress = new ProgressUi(owner, annotations.size());

        // Surface the results panel up front (B2 fix). If the user invoked Run
        // with the panel hidden, we make sure it is reachable before the first
        // appendResult, so the run is never "where did the results go?".
        HeadlessFx.runLater(() -> {
            progress.show();
            FiberAnalysisExtension.ensureResultWindow(qupath);
            // Start the run counter on the panel so the status line counts down
            // correctly even if appendResult fires before any UI interaction.
            try {
                Object p = panel;
                if (p != null) {
                    p.getClass().getMethod("startRun", int.class).invoke(p, annotations.size());
                }
            } catch (Exception ex) {
                logger.debug("Could not call panel.startRun: {}", ex.getMessage());
            }
        });

        Thread worker = new Thread(
                () -> ApposeFiberService.getInstance()
                        .runAsJob("Fiber analysis", () -> runWorker(params, annotations, imageData, qupath, progress)),
                "FiberAnalysis-Worker");
        worker.setDaemon(true);
        worker.start();
        return worker;
    }

    private void runWorker(
            FiberAnalysisParams params,
            List<PathObject> annotations,
            ImageData<BufferedImage> imageData,
            QuPathGUI qupath,
            ProgressUi progress) {
        long t0 = System.currentTimeMillis();
        int total = annotations.size();
        int completed = 0;
        int failed = 0;
        try {
            // Lazy-init the Appose service. Heavy on first run.
            progress.setMain("Initializing Appose environment...", 0, total);
            try {
                ApposeFiberService.getInstance().initialize(progress::setSub);
            } catch (IOException e) {
                logger.error("Failed to initialize Appose service", e);
                HeadlessFx.runLater(() -> {
                    progress.close();
                    Dialogs.showErrorMessage(
                            "Fiber Analysis", "Failed to set up Python environment: " + e.getMessage());
                });
                return;
            }

            final double pixelSizeUm;
            try {
                pixelSizeUm = resolvePixelSizeUm(params, imageData);
            } catch (MissingPixelSizeException e) {
                logger.error("Fiber analysis not run: {}", e.getMessage());
                HeadlessFx.runLater(() -> {
                    progress.close();
                    Dialogs.showErrorMessage("Fiber Analysis - Error", e.getMessage());
                });
                return;
            }

            // An existing-mask source that cannot work fails the run here, once,
            // instead of failing every annotation in Python.
            try {
                existingMask = ExistingMask.open(params, projectAtLaunch);
                if (existingMask != null) {
                    existingMask.checkImage(imageData);
                    logger.info("Fiber mask from {}", existingMask.describe());
                }
            } catch (IOException e) {
                logger.error("Fiber Analysis: {}", e.getMessage());
                HeadlessFx.runLater(() -> {
                    progress.close();
                    Dialogs.showErrorMessage("Fiber Analysis", e.getMessage());
                });
                return;
            }

            if (runChecks == null)
                runChecks = new AnalysisChecks.Collector(FiberAnalysisPreferences.runCheckSettings());
            List<RunChecks.Finding> checkFindings = new ArrayList<>();
            String imageName = imageNameOf(imageData);
            checkFindings.addAll(wrongImageCheck(params, imageData, imageName));

            // Compute the parameter fingerprint once -- same hash for every
            // annotation in the run (PI M3). Stable hex prefix of SHA-256 over
            // a sorted-key JSON serialisation of the input parameters.
            String paramsHash = computeParamsHash(params);

            // Per-run output dir: <baseRoot>/<timestamp>_<paramsHash[:8]>/. The
            // base root prefers an explicit user setting, falls back to
            // <projectDir>/fiber-analysis/, and finally to ~/QuPath/fiber-out/.
            Path baseRoot = resolveBaseOutputRoot(params, projectDirAtLaunch);
            String runStamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
            String runFolder = runStamp + "_" + paramsHash.substring(0, Math.min(8, paramsHash.length()));
            Path outputRoot = baseRoot.resolve(runFolder);
            try {
                Files.createDirectories(outputRoot);
            } catch (IOException e) {
                logger.warn("Could not create output dir: {}", e.getMessage());
            }

            // Otsu / triangle fitted once for the whole run, so every
            // annotation (and, in a batch, every image) is cut at one value.
            boolean pooledHere = false;
            if (runThreshold == null && poolsThreshold(params)) {
                progress.setMain("Fitting one threshold for the run...", 0, total);
                try {
                    PooledThreshold.Result pooled = poolForRun(
                            params,
                            zoneRegions(params, imageData, annotations),
                            outputRoot.resolve("threshold_samples"),
                            progress::setSub);
                    runThreshold = pooled.thresholdNorm();
                    runThresholdSource = describeRunThreshold(pooled, annotations.size());
                    pooledHere = true;
                    String outliers = reportBrightOutliers(pooled, "Fiber Analysis", runChecks);
                    if (outliers != null) {
                        List<String> notes = new ArrayList<>(runNotes);
                        notes.add(outliers);
                        runNotes = List.copyOf(notes);
                    }
                } catch (IOException e) {
                    logger.error("Could not fit a run-wide threshold", e);
                    HeadlessFx.runLater(() -> {
                        progress.close();
                        Dialogs.showErrorMessage(
                                "Fiber Analysis",
                                "Could not fit one threshold for the run: " + e.getMessage()
                                        + "\nChoose Manual or a project calibration to run without it.");
                    });
                    return;
                }
            }
            if (runThreshold != null && poolsThreshold(params)) {
                logger.info(
                        "Every annotation cuts at {} ({})",
                        String.format(Locale.ROOT, "%.5f", runThreshold),
                        runThresholdSource);
            }
            if (params.textureEnabled() && GlcmRange.isAuto(params.glcmRangeMethod())) {
                try {
                    if (runGlcmRange == null) {
                        progress.setMain("Fitting the GLCM gray range...", 0, total);
                        Double cut = runThreshold;
                        if (cut == null && "Project Otsu (calibrated)".equals(params.thresholdMethod())) {
                            cut = loadCalibratedThreshold(params.projectCalibrationName(), projectDirAtLaunch);
                        }
                        runGlcmRange = GlcmRange.fit(
                                params,
                                zoneRegions(params, imageData, annotations),
                                cut,
                                outputRoot.resolve("glcm_range_samples"),
                                progress::setSub);
                    }
                    logger.info("{}", runGlcmRange.source());
                    List<String> notes = new ArrayList<>(runNotes);
                    notes.add(runGlcmRange.source());
                    runNotes = List.copyOf(notes);
                } catch (IOException e) {
                    logger.error("Could not fit a GLCM gray range", e);
                    HeadlessFx.runLater(() -> {
                        progress.close();
                        Dialogs.showErrorMessage(
                                "Fiber Analysis",
                                "Could not fit a gray range for the run: " + e.getMessage()
                                        + "\nSet the range by hand to run without it.");
                    });
                    return;
                }
            }
            if (!runNotes.isEmpty()) {
                for (String note : runNotes) logger.info("Run note: {}", note);
                try {
                    Files.writeString(outputRoot.resolve("run_notes.txt"), String.join("\n\n", runNotes) + "\n");
                } catch (IOException e) {
                    logger.warn("Could not write run_notes.txt: {}", e.getMessage());
                }
            }
            ThresholdIdentity identity = runIdentity(
                    params,
                    pooledHere ? ", run " + runFolder : "",
                    pixelSizeUm * Math.max(1.0, params.analysisDownsample()));
            if (identity != null) {
                logger.info("Threshold: {}", identity.label());
                writeThresholdRecord(outputRoot, params, identity);
            }
            try {
                // The project the run started from: the GUI's, or a script's batch project
                // (a headless run, including a rerun), captured on the launching thread.
                writeParamsFiles(outputRoot, params, paramsHash, runStamp, imageData, projectAtLaunch, annotations);
            } catch (IOException e) {
                logger.warn("Could not write params: {}", e.getMessage());
            }
            if (existingMask != null) {
                try {
                    Files.writeString(
                            outputRoot.resolve("existing_mask.json"),
                            new com.google.gson.GsonBuilder()
                                    .setPrettyPrinting()
                                    .create()
                                    .toJson(existingMask.provenance()));
                } catch (IOException e) {
                    logger.warn("Could not write existing_mask.json: {}", e.getMessage());
                }
            }

            List<PathObject> allWindowDetections = new ArrayList<>();
            List<PathObject> allCollagenDetections = new ArrayList<>();
            List<Map<String, Double>> annotationSummaries = new ArrayList<>();

            ProgressEstimator annEstimator = new ProgressEstimator(total);
            for (int i = 0; i < total; i++) {
                if (progress.isCancelled()) {
                    logger.info("Fiber Analysis canceled by user after {} of {} annotations", i, total);
                    break;
                }
                PathObject ann = annotations.get(i);
                String annName = displayName(ann, i);
                progress.setMain("Annotation " + (i + 1) + " of " + total + ": " + annName, i, total);
                progress.setEstimate(annEstimator, "annotations");

                try {
                    OneShotResult shot =
                            runOne(params, ann, i, imageData, pixelSizeUm, outputRoot, paramsHash, progress);
                    AnnotationResult res = shot.result;
                    annotationSummaries.add(res.summaryMetrics());
                    checkFindings.addAll(AnalysisChecks.evaluate(
                            imageName + " / " + annName,
                            shot.measured,
                            res.outputDir().resolve("windows.json"),
                            params.windowEnabled(),
                            runChecks.settings()));
                    completed++;
                    annEstimator.unitCompleted();
                    progress.setEstimate(annEstimator, "annotations");
                    appendResult(res);

                    // Collagen detections from the fiber mask: one detection per
                    // connected component, classed CollagenAnalysis, parented
                    // under the source annotation by hierarchy containment.
                    if (params.collagenObjects()) {
                        allCollagenDetections.addAll(shot.collagen);
                        logger.info(
                                "Built {} CollagenAnalysis detections for annotation '{}'",
                                shot.collagen.size(),
                                annName);
                    }

                    // Optional: per-window detection objects from windows.json.
                    // Mirrors PPMPerpendicularityWorkflow.java:1243-1258 +
                    // createWindowDetections at PPMPerpendicularityWorkflow.java:2019-2054.
                    if (params.windowObjects()) {
                        Path windowsJson = res.outputDir().resolve("windows.json");
                        if (Files.exists(windowsJson)) {
                            List<PathObject> windowDetections = createWindowDetections(
                                    windowsJson,
                                    res.regionOffsetX(),
                                    res.regionOffsetY(),
                                    i,
                                    shot.runId,
                                    paramsHash,
                                    params.minWindowCoveragePercent(),
                                    res.downsample(),
                                    pixelSizeUm * res.downsample());
                            allWindowDetections.addAll(windowDetections);
                            logger.info(
                                    "Created {} window detection objects for annotation '{}'",
                                    windowDetections.size(),
                                    annName);
                        } else {
                            logger.info(
                                    "Window-create requested but windows.json missing for annotation '{}'", annName);
                        }
                    }
                } catch (Exception e) {
                    failed++;
                    logger.error("Annotation {} failed", annName, e);
                    HeadlessFx.runLater(() -> Dialogs.showErrorNotification(
                            "Fiber Analysis", "Annotation \"" + annName + "\" failed: " + e.getMessage()));
                }
            }

            if (!tiledNotes.isEmpty()) {
                String tiled = String.join("\n\n", tiledNotes);
                logger.warn("{}", tiled);
                try {
                    Files.writeString(
                            outputRoot.resolve("run_notes.txt"),
                            tiled + "\n",
                            java.nio.file.StandardOpenOption.CREATE,
                            java.nio.file.StandardOpenOption.APPEND);
                } catch (IOException e) {
                    logger.warn("Could not write run_notes.txt: {}", e.getMessage());
                }
                String shown = tiledNotes.size() == 1
                        ? tiledNotes.get(0)
                        : tiledNotes.get(0) + "\n\n" + (tiledNotes.size() - 1)
                                + " more annotation(s) were tiled; run_notes.txt in the run folder lists each.";
                HeadlessFx.runLater(() -> Dialogs.showWarningNotification("Fiber Analysis", shown));
            }

            String levelNote = textureLevelNote(annotationSummaries, params.quantLevels());
            if (levelNote != null) {
                logger.warn("{}", levelNote);
                try {
                    Files.writeString(
                            outputRoot.resolve("run_notes.txt"),
                            levelNote + "\n",
                            java.nio.file.StandardOpenOption.CREATE,
                            java.nio.file.StandardOpenOption.APPEND);
                } catch (IOException e) {
                    logger.warn("Could not write run_notes.txt: {}", e.getMessage());
                }
                HeadlessFx.runLater(() -> Dialogs.showWarningNotification("Fiber Analysis", levelNote));
            }

            if (identity != null) {
                for (PathObject d : allWindowDetections)
                    d.getMetadata().put(ThresholdIdentity.META_OBJECT, identity.label());
                for (PathObject d : allCollagenDetections)
                    d.getMetadata().put(ThresholdIdentity.META_OBJECT, identity.label());
            }

            // Window and collagen detections, each list in one shot. addObjects
            // resolves the parent annotation by containment.
            addToHierarchy(imageData.getHierarchy(), allWindowDetections, "window detection");
            addToHierarchy(imageData.getHierarchy(), allCollagenDetections, "CollagenAnalysis detection");

            long ms = System.currentTimeMillis() - t0;
            logger.info("Fiber Analysis run complete: {} ok, {} failed, {} ms", completed, failed, ms);

            runChecks.recordRun(outputRoot, checkFindings);
            if (announceChecks) runChecks.announce("Fiber Analysis");

            ProjectImageEntry<BufferedImage> entry = ProjectThresholds.entryOf(projectAtLaunch, imageData);
            // An existing mask replaces the threshold, so it is what the entry records; a
            // threshold left from an earlier run would no longer describe these detections.
            String maskLabel = existingMask == null ? null : "Existing fiber mask: " + existingMask.describe();
            if ((identity != null || maskLabel != null) && entry != null && completed > 0) {
                ProjectThresholds.record(
                        projectAtLaunch,
                        List.of(entry),
                        ThresholdIdentity.META_ANNOTATIONS,
                        maskLabel != null ? maskLabel : identity.label());
                if (checkProjectThresholds)
                    ProjectThresholds.warnIfDiffers(
                            projectAtLaunch, List.of(entry), ThresholdIdentity.META_ANNOTATIONS, "Fiber Analysis");
            }

            // Tell the panel we are done (status line flips to "complete in X s").
            try {
                final Object p = panel;
                if (p != null) {
                    HeadlessFx.runLater(() -> {
                        try {
                            p.getClass().getMethod("finishRun").invoke(p);
                        } catch (Exception ex) {
                            logger.debug("Could not call panel.finishRun: {}", ex.getMessage());
                        }
                    });
                }
            } catch (Exception ex) {
                logger.debug("finishRun dispatch failed: {}", ex.getMessage());
            }
        } finally {
            HeadlessFx.runLater(progress::close);
        }
    }

    /**
     * @param summaries   each annotation's scalars
     * @param quantLevels the run's GLCM levels
     * @return a warning when fibers filled too few levels for texture to mean much, naming a
     *     range to set, or null
     */
    static String textureLevelNote(List<Map<String, Double>> summaries, int quantLevels) {
        int floor = Math.min(8, quantLevels / 2);
        int low = 0;
        int measured = 0;
        double fewest = Double.MAX_VALUE;
        double lowest = Double.MAX_VALUE;
        double highest = 0;
        for (Map<String, Double> s : summaries) {
            Double used = s.get("texture.levels_holding_99pct");
            if (used == null) continue;
            measured++;
            lowest = Math.min(lowest, s.getOrDefault("texture.fiber_gray_p1", lowest));
            highest = Math.max(highest, s.getOrDefault("texture.fiber_gray_p99", 0.0));
            if (used < floor) {
                low++;
                fewest = Math.min(fewest, used);
            }
        }
        if (low == 0) return null;
        return String.format(
                Locale.ROOT,
                "GLCM texture is coarse: in %d of %d annotations, 99%% of fiber pixels fell in %.0f or fewer of %d"
                        + " gray levels. Set the texture gray range to fit the fibers, for example %.0f to %.0f"
                        + " (their 1st to 99th percentile here), and use the same range for every image you"
                        + " compare.",
                low,
                measured,
                Math.ceil(fewest),
                quantLevels,
                lowest,
                highest);
    }

    /** Per-annotation analysis output: the panel-facing record, provenance and collagen objects. */
    private static final class OneShotResult {
        final AnnotationResult result;
        final String runId;
        final List<PathObject> collagen;
        final AnalysisChecks.Measured measured;

        OneShotResult(
                AnnotationResult result, String runId, List<PathObject> collagen, AnalysisChecks.Measured measured) {
            this.result = result;
            this.runId = runId;
            this.collagen = collagen;
            this.measured = measured;
        }
    }

    /** @return the image's name for messages */
    static String imageNameOf(ImageData<BufferedImage> imageData) {
        try {
            String n = imageData.getServer().getMetadata().getName();
            if (n != null && !n.isBlank()) return n;
        } catch (Exception ex) {
            logger.debug("No image name: {}", ex.getMessage());
        }
        return "image";
    }

    /**
     * G3 for one image: compares it with the image the threshold was set on.
     *
     * <p>Manual: the image the dialog's threshold was last set on (recorded when it changes).
     * Calibrated: the images the calibration was fitted on. Otsu or Triangle: the first image of the
     * run or batch.
     */
    private List<RunChecks.Finding> wrongImageCheck(
            FiberAnalysisParams params, ImageData<BufferedImage> imageData, String imageName) {
        var settings = runChecks.settings();
        var kind = AnalysisChecks.kindOf(imageData, params.internalChannel());
        var ref = thresholdKind;
        String refName = thresholdKindName;
        boolean internal = !"existing".equalsIgnoreCase(params.segSource());
        if (!internal) {
            return List.of(new RunChecks.Finding(
                    RunChecks.Guard.WRONG_IMAGE,
                    imageName,
                    settings.isOn(RunChecks.Guard.WRONG_IMAGE) ? RunChecks.Status.NOT_CHECKED : RunChecks.Status.OFF,
                    Double.NaN,
                    Double.NaN,
                    "",
                    "the fiber mask is an existing mask, not a threshold"));
        }
        if (ref == null) {
            String m = params.thresholdMethod() == null ? "" : params.thresholdMethod();
            if (m.startsWith("Project")) {
                ref = AnalysisChecks.calibrationKind(params.projectCalibrationName(), projectDirAtLaunch);
                refName = "the images of calibration '" + params.projectCalibrationName() + "'";
            } else if ("Manual".equalsIgnoreCase(m)) {
                ref = AnalysisChecks.manualThresholdKind();
                refName = AnalysisChecks.manualThresholdImageName();
            } else {
                ref = kind;
                refName = imageName;
            }
        }
        Map<String, RunChecks.ImageKind> one = new LinkedHashMap<>();
        one.put(imageName, kind);
        return RunChecks.wrongImage(ref, refName, one, settings);
    }

    /**
     * Runs analysis for a single annotation. Returns an {@link AnnotationResult}
     * (for the panel) plus the Python-generated run-id (for PathObject
     * provenance). Throws on Python failure so the worker loop can record and
     * continue.
     */
    private OneShotResult runOne(
            FiberAnalysisParams params,
            PathObject annotation,
            int index,
            ImageData<BufferedImage> imageData,
            double pixelSizeUm,
            Path outputRoot,
            String paramsHash,
            ProgressUi progress)
            throws Exception {

        ROI roi = annotation.getROI();
        if (roi == null) {
            throw new IllegalArgumentException("Annotation has no ROI");
        }
        ImageServer<BufferedImage> server = imageData.getServer();

        int x = (int) roi.getBoundsX();
        int y = (int) roi.getBoundsY();
        int w = (int) Math.ceil(roi.getBoundsWidth());
        int h = (int) Math.ceil(roi.getBoundsHeight());

        // Dilated bbox: pad by the border-zone width (converted to pixels) plus a slop.
        double dilationPx = params.borderZoneUm() / pixelSizeUm;
        double ds = Math.max(1.0, params.analysisDownsample());
        double pixelSizeEffUm = pixelSizeUm * ds;
        int windowPx = TileGrid.windowPx(params.windowSizeUm(), pixelSizeEffUm);
        int stridePx = TileGrid.stridePx(windowPx, params.windowOverlapPercent());
        // Windows sit on one grid from the image origin, so annotations, and a density map with a
        // window that divides this one, line up.
        int[] box = alignToGrid(
                readBox(roi, server, dilationPx),
                (int) Math.round(stridePx * ds),
                server.getWidth(),
                server.getHeight());
        int rx = box[0];
        int ry = box[1];
        int rw = box[2];
        int rh = box[3];

        logger.info(
                "Annotation {}: roi=({},{}) {}x{}, dilated=({},{}) {}x{}, dilation_px={}",
                index,
                x,
                y,
                w,
                h,
                rx,
                ry,
                rw,
                rh,
                dilationPx);

        // Written to disk rather than passed as an NDArray through Appose to keep
        // the contract simple. A future iteration can switch to NDArray IPC for
        // speed (pattern in PPMPerpendicularityWorkflow.bufferedImageToRGBNDArray).
        long readW = (long) Math.ceil(rw / ds);
        long readH = (long) Math.ceil(rh / ds);
        long samples = readW * readH;
        logger.info(
                "Annotation {}: pixel size {} um/px (effective {} at downsample {}), reading {}x{} = {} MP",
                index,
                String.format(Locale.ROOT, "%.5f", pixelSizeUm),
                String.format(Locale.ROOT, "%.5f", pixelSizeEffUm),
                String.format(Locale.ROOT, "%.1f", ds),
                readW,
                readH,
                String.format(Locale.ROOT, "%.1f", samples / 1e6));
        Path annDir = outputRoot.resolve(
                String.format(Locale.ROOT, "annotation_%03d_%s", index, sanitizeAnnotationName(annotation.getName())));
        Files.createDirectories(annDir);

        // Tile whenever the read would exceed one tile's budget. PIL warns above
        // ~89 MP and Java caps a raster well below this region, so the budget is
        // what keeps BOTH sides inside their limits regardless of tissue size.
        TileGrid grid = TileGrid.create((int) readW, (int) readH, windowPx, stridePx, TILE_BUDGET_PX);
        int marginPx = 0;
        if (grid.count() > 1) {
            // Each tile is read with a margin so filters and small-object removal decide as on the
            // whole region; the tiles shrink so tile plus margin stays inside the budget.
            marginPx = TileGrid.margin(
                    TileHalo.minObjectPx(params.minFiberAreaUm2(), pixelSizeEffUm),
                    TileHalo.px(
                            pixelSizeEffUm, params.rollingBallRadiusUm(), params.ridgeFilter(), params.sigmaMaxUm()),
                    stridePx);
            long side = (long) Math.floor(Math.sqrt((double) TILE_BUDGET_PX)) - 2L * marginPx;
            long inner = Math.max((long) windowPx * windowPx, side * side);
            if (side < 2L * windowPx) {
                logger.warn(
                        "Annotation {}: a {} px tile margin (minimum fiber area {} um2) leaves little room in the"
                                + " {} MP tile budget; each tile reads up to {} MP",
                        index,
                        marginPx,
                        params.minFiberAreaUm2(),
                        TILE_BUDGET_PX / 1_000_000,
                        String.format(
                                Locale.ROOT, "%.1f", Math.pow(Math.sqrt((double) inner) + 2.0 * marginPx, 2) / 1e6));
            }
            grid = TileGrid.create((int) readW, (int) readH, windowPx, stridePx, inner);
        }
        if (grid.count() > 1) {
            logger.info(
                    "Annotation {}: {} MP exceeds the {} MP tile budget -- tiling into {} tiles"
                            + " ({} px windows, {} px stride, each read with a {} px margin)",
                    index,
                    String.format(Locale.ROOT, "%.1f", samples / 1e6),
                    TILE_BUDGET_PX / 1_000_000,
                    grid.count(),
                    windowPx,
                    stridePx,
                    marginPx);
            return runTiled(
                    params,
                    annotation,
                    index,
                    imageData,
                    pixelSizeEffUm,
                    ds,
                    rx,
                    ry,
                    x,
                    y,
                    w,
                    h,
                    grid,
                    marginPx,
                    annDir,
                    paramsHash,
                    progress);
        }

        progress.setSub("Reading image region...");
        RegionRequest request = RegionRequest.createInstance(server.getPath(), ds, rx, ry, rw, rh);

        Path regionPng = annDir.resolve("region.png");
        // Size the rest of this run from what the server actually returned.
        // readW/readH above are a ceil, QuPath's tileable servers round, and a
        // transformed server truncates -- so at any downsample that does not
        // divide evenly the two disagree by a pixel and Python rejects the
        // boundary mask as the wrong shape for the region.
        SourceChannel.WrittenSize written =
                SourceChannel.writeRegionPng(server, request, params.internalChannel(), regionPng);
        int regionW = written.width();
        int regionH = written.height();
        if (regionW != (int) readW || regionH != (int) readH) {
            logger.debug(
                    "Region read back as {}x{} where the estimate was {}x{}; using the actual size",
                    regionW,
                    regionH,
                    readW,
                    readH);
        }

        // Polygon boundary mask: rasterise the annotation's actual shape into a
        // binary PNG sized to the dilated region. v1 sent only the axis-aligned
        // bbox; the polygon raster gives the dilation step a tight footprint for
        // concave / curved annotations and matches PPM's rasterize_geojson_to_mask
        // semantics without dragging in a separate Python rasteriser.
        Path boundaryPng = annDir.resolve("boundary_mask.png");
        rasterisePolygonMask(roi, rx, ry, regionW, regionH, ds, boundaryPng);
        // The analysis zone from the whole outline, the same one a tiled run uses.
        Path zonePng = annDir.resolve("zone_mask.png");
        rasterisePolygonMask(
                AnalysisZone.roi(roi, params.zoneMode(), dilationPx), rx, ry, regionW, regionH, ds, zonePng);

        // Python works entirely in READ-scale pixels, so every geometry handed
        // over is divided by the downsample and the pixel size multiplied by it.
        // Region OFFSETS stay in full-image coords -- they are only echoed back
        // for provenance, never added to a read-scale coordinate.
        Map<String, Object> inputs = buildScriptInputs(
                params,
                pixelSizeEffUm,
                regionPng,
                boundaryPng,
                annDir,
                rx,
                ry,
                regionW,
                regionH,
                (int) Math.round((x - rx) / ds),
                (int) Math.round((y - ry) / ds),
                (int) Math.round(w / ds),
                (int) Math.round(h / ds));
        inputs.put("zone_mask_path", zonePng.toString());
        Path existingPng = annDir.resolve("existing_fiber_mask.png");
        if (existingMask != null && existingMask.writesMask()) progress.setSub(existingMask.progressText());
        putExistingMask(inputs, imageData, rx, ry, ds, regionW, regionH, existingPng);

        progress.setSub("Running fiber analysis (Python)...");
        Task task = ApposeFiberService.getInstance().runTask("run_fiber_analysis", inputs);
        Object json = task.outputs.get("result_json");
        if (json == null) {
            throw new IOException("Python returned no result_json");
        }
        JsonObject result = new Gson().fromJson(String.valueOf(json), JsonObject.class);
        if (result.has("error") && !result.get("error").isJsonNull()) {
            throw new RuntimeException("Python error: " + result.get("error").getAsString());
        }
        deleteRegionImage(regionPng);
        deleteRegionImage(existingPng);

        Map<String, Path> overlays = new LinkedHashMap<>();
        registerIfExists(overlays, "fiber_mask", annDir.resolve("fiber_mask_overlay.png"));
        registerIfExists(overlays, "straightness", annDir.resolve("straightness_overlay.png"));
        // GLCM: one overlay per enabled property; same ComboBox pattern in
        // the panel. "Show GLCM" alone was ambiguous because GLCM is a
        // family of 6 properties.
        for (String prop :
                new String[] {"contrast", "correlation", "energy", "homogeneity", "entropy", "dissimilarity"}) {
            registerIfExists(overlays, "glcm:" + prop, annDir.resolve("texture_" + prop + "_overlay.png"));
        }
        // Morphometrics: each enabled metric in the family now has a
        // per-window heatmap (the user picks window size + overlap, so we
        // emit per-window everything that can be expressed per window and
        // let them decide what is meaningful at their chosen scale). The
        // panel surfaces them through a ComboBox the same way as GLCM.
        // Per-box lacunarity overlays are NOT registered to keep the
        // ComboBox tidy -- "lacunarity_mean" is the headline, and the
        // per-box numbers are still emitted to windows.json + the
        // measurement table for downstream pandas users.
        for (String prop : new String[] {
            "fiber_coverage_percent",
            "hdm",
            "ridge_count",
            "total_length_px",
            "total_length_um",
            "branch_points",
            "endpoints",
            "mean_curvature_per_px",
            "mean_curvature_per_um",
            "fractal_dimension",
            "lacunarity_mean",
            "gap_mean_px",
            "gap_mean_um",
            "gap_max_px",
            "gap_max_um"
        }) {
            registerIfExists(overlays, "morph:" + prop, annDir.resolve("morph_" + prop + "_overlay.png"));
        }

        Map<String, Double> summary = flattenScalars(result);

        // Extract the Python-generated run-id (UUID) for PathObject provenance.
        // Always present in the new schema (PI M1/M2); legacy / failure paths
        // fall back to a blank string so caller code can treat it as optional.
        String runId = "";
        if (result.has("run") && result.get("run").isJsonObject()) {
            JsonObject runBlock = result.getAsJsonObject("run");
            if (runBlock.has("run_id") && !runBlock.get("run_id").isJsonNull()) {
                runId = runBlock.get("run_id").getAsString();
            }
        }

        List<PathObject> collagen = List.of();
        Path maskPng = annDir.resolve("fiber_mask_overlay.png");
        if (params.collagenObjects() && Files.isRegularFile(maskPng)) {
            collagen = CollagenObjectBuilder.build(
                    server.getPath(),
                    maskPng,
                    rx,
                    ry,
                    null,
                    index,
                    runId,
                    paramsHash,
                    pixelSizeUm,
                    params.minFiberAreaUm2(),
                    ds);
        } else if (params.collagenObjects()) {
            logger.info("Collagen-objects requested but fiber_mask_overlay.png missing for annotation {}", index);
        }

        AnnotationResult annRes = new AnnotationResult(
                index, displayName(annotation, index), annDir, overlays, summary, rx, ry, rw, rh, ds, server.getPath());
        return new OneShotResult(
                annRes, runId, collagen, AnalysisChecks.Measured.parse(task.outputs.get("check_inputs_json")));
    }

    /**
     * Runs one annotation as a grid of tiles and merges the per-window results.
     *
     * <p>Only per-window quantities merge exactly, which is why the merge is
     * built on them: every window position is produced by exactly one tile (see
     * {@link TileGrid}) at coordinates identical to an untiled run, so the
     * merged window list is the one the untiled run would have produced.
     *
     * <p>Per-FIBRE quantities do not compose the same way. A fibre crossing a
     * tile seam is truncated in both tiles, so tortuosity and fibre counts are
     * aggregated across tiles as an approximation and flagged in the log. Full
     * per-fibre fidelity needs seam-crossing fibre stitching, which is not done
     * here.
     *
     * @param pixelSizeEffUm pixel size at the read scale (already includes ds)
     * @param ds             read downsample
     * @param rx             region origin X in full-image pixels
     * @param ry             region origin Y in full-image pixels
     * @param annX           annotation bbox X in full-image pixels
     * @param annY           annotation bbox Y in full-image pixels
     * @param annW           annotation bbox width in full-image pixels
     * @param annH           annotation bbox height in full-image pixels
     * @return the merged result for the annotation
     * @throws IOException if a tile cannot be read or the merge cannot be written
     */
    private OneShotResult runTiled(
            FiberAnalysisParams params,
            PathObject annotation,
            int index,
            ImageData<BufferedImage> imageData,
            double pixelSizeEffUm,
            double ds,
            int rx,
            int ry,
            int annX,
            int annY,
            int annW,
            int annH,
            TileGrid grid,
            int marginPx,
            Path annDir,
            String paramsHash,
            ProgressUi progress)
            throws IOException {

        ImageServer<BufferedImage> server = imageData.getServer();
        ROI roi = annotation.getROI();
        // Each tile sees only part of the outline, so the zone (a band measured
        // from the whole outline) is computed here once and rasterised per tile.
        ROI zoneRoi = AnalysisZone.roi(roi, params.zoneMode(), params.borderZoneUm() / (pixelSizeEffUm / ds));
        PreparedGeometry zoneGeom = PreparedGeometryFactory.prepare(zoneRoi.getGeometry());
        if (params.radonOn()) {
            logger.info(
                    "Annotation {}: Radon is not computed on a tiled run (its tiles' values do not combine)", index);
        }
        Path tilesDir = annDir.resolve("tiles");
        Files.createDirectories(tilesDir);

        // Windows are deduped by their GLOBAL position: tiles overlap by a
        // window, so a seam window is offered by two tiles. Keyed by position
        // so the tile that OWNS the window's core can override one from a
        // tile that merely overlaps it.
        Map<Long, JsonObject> mergedByPos = new LinkedHashMap<>();
        Set<Long> coreOwned = new HashSet<>();
        List<Map<String, Double>> tileScalars = new ArrayList<>();
        AnalysisChecks.Measured tiledMeasured = null;
        List<Integer> tileWindowCounts = new ArrayList<>();
        // Grid index each successful tile came from: a failed tile adds nothing
        // to the three lists, so their index stops matching the grid's.
        List<Integer> tileIndices = new ArrayList<>();
        // Disjoint rectangle each tile alone counts, so the additive scalars
        // from overlapping tiles sum to the region instead of overshooting it.
        List<TileGrid.Box> ownedBoxes = grid.ownedBoxes();

        // One coarse fiber-mask overlay for the whole annotation, and collagen
        // objects traced per tile inside the rectangle each tile owns.
        int regionReadW =
                grid.tiles().stream().mapToInt(b -> b.x() + b.w()).max().orElse(0);
        int regionReadH =
                grid.tiles().stream().mapToInt(b -> b.y() + b.h()).max().orElse(0);
        StitchedMaskOverlay stitched = params.fiberMaskOverlay()
                ? new StitchedMaskOverlay(regionReadW, regionReadH, Math.min(TILE_BUDGET_PX, STITCHED_OVERLAY_MAX_PX))
                : null;
        List<PathObject> collagen = new ArrayList<>();

        ProgressEstimator est = new ProgressEstimator(grid.count());
        String runId = "";
        int failed = 0;
        int skipped = 0;

        for (int t = 0; t < grid.count(); t++) {
            if (progress.isCancelled()) {
                logger.info("Annotation {}: canceled after {} of {} tiles", index, t, grid.count());
                break;
            }
            TileGrid.Box box = grid.tiles().get(t);
            progress.setSub(
                    String.format(Locale.ROOT, "Tile %d of %d at (%d,%d)", t + 1, grid.count(), box.x(), box.y()));
            progress.setEstimate(est, "tiles");

            Path tileDir = tilesDir.resolve(String.format(Locale.ROOT, "tile_%05d", t));
            Files.createDirectories(tileDir);

            int[] own = tileFullBox(box, rx, ry, ds);
            // A tile clear of the zone holds no window that counts; reading and
            // analyzing it would cost time for nothing.
            if (!tileTouchesZone(zoneGeom, own[0], own[1], own[2], own[3])) {
                skipped++;
                est.unitCompleted();
                progress.setEstimate(est, "tiles");
                continue;
            }

            // The tile is read with its margin; everything kept is cut back to the tile itself.
            TileGrid.Box read = grid.readBox(box, marginPx);
            int ox = box.x() - read.x();
            int oy = box.y() - read.y();
            TileGrid.Box owned = ownedBoxes.get(t);
            TileGrid.Box ownedInRead = new TileGrid.Box(owned.x() + ox, owned.y() + oy, owned.w(), owned.h());
            TileGrid.Box tileInRead = new TileGrid.Box(ox, oy, box.w(), box.h());
            int[] full = tileFullBox(read, rx, ry, ds);
            int tileFullX = full[0];
            int tileFullY = full[1];
            int tileFullW = full[2];
            int tileFullH = full[3];

            try {
                Path tilePng = tileDir.resolve("region.png");
                RegionRequest req =
                        RegionRequest.createInstance(server.getPath(), ds, tileFullX, tileFullY, tileFullW, tileFullH);
                // Same rounding trap as the untiled path: take the tile's size
                // from the file the server produced, not from box.w()/h().
                SourceChannel.WrittenSize tileSize =
                        SourceChannel.writeRegionPng(server, req, params.internalChannel(), tilePng);

                Path tileMask = tileDir.resolve("boundary_mask.png");
                rasterisePolygonMask(roi, tileFullX, tileFullY, tileSize.width(), tileSize.height(), ds, tileMask);
                Path tileZone = tileDir.resolve("zone_mask.png");
                rasterisePolygonMask(zoneRoi, tileFullX, tileFullY, tileSize.width(), tileSize.height(), ds, tileZone);

                Map<String, Object> in = buildScriptInputs(
                        params,
                        pixelSizeEffUm,
                        tilePng,
                        tileMask,
                        tileDir,
                        tileFullX,
                        tileFullY,
                        tileSize.width(),
                        tileSize.height(),
                        (int) Math.round((annX - tileFullX) / ds),
                        (int) Math.round((annY - tileFullY) / ds),
                        (int) Math.round(annW / ds),
                        (int) Math.round(annH / ds),
                        ownedInRead);
                in.put("zone_mask_path", tileZone.toString());
                in.put("radon_on", false);
                Path tileExisting = tileDir.resolve("existing_fiber_mask.png");
                putExistingMask(
                        in, imageData, tileFullX, tileFullY, ds, tileSize.width(), tileSize.height(), tileExisting);

                Task task = ApposeFiberService.getInstance().runTask("run_fiber_analysis", in);
                Object json = task.outputs.get("result_json");
                if (json == null) {
                    throw new IOException("Python returned no result_json");
                }
                JsonObject result = new Gson().fromJson(String.valueOf(json), JsonObject.class);
                if (result.has("error") && !result.get("error").isJsonNull()) {
                    throw new IOException("Python error: " + result.get("error").getAsString());
                }
                if (runId.isEmpty() && result.has("run") && result.get("run").isJsonObject()) {
                    JsonObject runBlock = result.getAsJsonObject("run");
                    if (runBlock.has("run_id") && !runBlock.get("run_id").isJsonNull()) {
                        runId = runBlock.get("run_id").getAsString();
                    }
                }

                int kept = mergeTileWindows(
                        tileDir.resolve("windows.json"), read, tileInRead, ownedInRead, mergedByPos, coreOwned);
                Path tileMaskPng = tileDir.resolve("fiber_mask_overlay.png");
                if (Files.isRegularFile(tileMaskPng)) {
                    if (stitched != null) stitched.add(tileMaskPng, read.x(), read.y(), ownedInRead);
                    if (params.collagenObjects()) {
                        collagen.addAll(CollagenObjectBuilder.build(
                                server.getPath(),
                                tileMaskPng,
                                tileFullX,
                                tileFullY,
                                ownedInRead,
                                index,
                                runId,
                                paramsHash,
                                pixelSizeEffUm / ds,
                                params.minFiberAreaUm2(),
                                ds));
                    }
                }
                deleteRegionImage(tilePng);
                deleteRegionImage(tileExisting);
                tileWindowCounts.add(kept);
                tileScalars.add(flattenScalars(result));
                AnalysisChecks.Measured tm = AnalysisChecks.Measured.parse(task.outputs.get("check_inputs_json"));
                if (tm != null) tiledMeasured = tm.plus(tiledMeasured);
                tileIndices.add(t);
            } catch (Exception ex) {
                failed++;
                logger.warn("Annotation {} tile {} of {} failed: {}", index, t + 1, grid.count(), ex.getMessage());
            }
            est.unitCompleted();
            progress.setEstimate(est, "tiles");
        }

        if (failed > 0) {
            logger.warn(
                    "Annotation {}: {} of {} tiles failed; merged results cover the rest", index, failed, grid.count());
        }
        if (skipped > 0) {
            logger.info(
                    "Annotation {}: {} of {} tiles skipped, clear of the analysis zone", index, skipped, grid.count());
        }

        int windowPx = TileGrid.windowPx(params.windowSizeUm(), pixelSizeEffUm);
        int stridePx = TileGrid.stridePx(windowPx, params.windowOverlapPercent());
        Path mergedJson = annDir.resolve("windows.json");
        JsonArray mergedWindows = new JsonArray();
        for (JsonObject w : mergedByPos.values()) mergedWindows.add(w);
        writeMergedWindows(mergedJson, mergedWindows, windowPx, stridePx, grid, params, pixelSizeEffUm);
        logger.info(
                "Annotation {}: merged {} windows from {} tiles into {}",
                index,
                mergedWindows.size(),
                grid.count() - failed - skipped,
                mergedJson.getFileName());

        Map<String, Double> summary = aggregateTileScalars(tileScalars, tileWindowCounts);

        // Python writes results.json into the directory it is handed, which on
        // this path is the per-tile directory -- so without this the annotation
        // level has no scalar file at all and the merged numbers live only in
        // the results panel. Write the aggregate the panel shows, plus enough
        // provenance to tell a tiled aggregate from a single-shot result.
        if (params.jsonSidecar()) {
            writeTiledSummaryJson(
                    annDir.resolve("results.json"),
                    summary,
                    tileScalars,
                    grid,
                    failed,
                    skipped,
                    mergedWindows.size(),
                    runId,
                    params.radonOn(),
                    marginPx);
        }
        // A full-resolution annotation-level PNG cannot be allocated at this
        // size, so the fiber mask is shown stitched at a coarser scale. Heatmaps
        // are left per tile under tiles/: each tile colors its own value range,
        // so stitching them would put unrelated colors side by side.
        Map<String, Path> overlays = new LinkedHashMap<>();
        int coveredW = regionReadW;
        int coveredH = regionReadH;
        if (stitched != null) {
            Path stitchedPng = annDir.resolve("fiber_mask_overlay_stitched.png");
            stitched.write(stitchedPng);
            overlays.put("fiber_mask", stitchedPng);
            coveredW = stitched.width() * stitched.factor();
            coveredH = stitched.height() * stitched.factor();
        }
        if (params.collagenObjects()) {
            logger.info(
                    "Annotation {}: {} collagen objects from {} tiles; a blob crossing a tile seam is one object"
                            + " per tile",
                    index,
                    collagen.size(),
                    grid.count() - failed - skipped);
        }
        tiledNotes.add(tiledRunNote(
                displayName(annotation, index),
                grid.count(),
                TILE_BUDGET_PX,
                params,
                droppedTileScalarKeys(tileScalars),
                stitched == null ? 0 : stitched.factor()));
        AnnotationResult annRes = new AnnotationResult(
                index,
                displayName(annotation, index),
                annDir,
                overlays,
                summary,
                rx,
                ry,
                (int) Math.round(coveredW * ds),
                (int) Math.round(coveredH * ds),
                ds,
                server.getPath());
        return new OneShotResult(annRes, runId, collagen, tiledMeasured);
    }

    /**
     * Says what a tiled annotation does not produce, for the run notes and the
     * end-of-run notification.
     *
     * @param annotation    the annotation's display name
     * @param tiles         tiles it was split into
     * @param budgetPx      the tile budget, pixels
     * @param p             the run's settings; only what they asked for is listed
     * @param omitted       annotation scalars left out because tiles cannot combine them
     * @param overlayFactor read pixels per pixel of the stitched mask overlay, or 0 when none
     * @return the note
     */
    static String tiledRunNote(
            String annotation,
            int tiles,
            long budgetPx,
            FiberAnalysisParams p,
            Set<String> omitted,
            int overlayFactor) {
        List<String> missing = new ArrayList<>();
        boolean heatmaps = (p.straightnessEnabled() && p.tortuosityOn() && p.straightnessHeatmap())
                || (p.textureEnabled() && p.glcmHeatmap())
                || p.morphEnabled();
        if (heatmaps && p.windowEnabled()) {
            missing.add("no heatmap overlays in the results panel (each tile's heatmaps are under tiles/,"
                    + " each colored on its own value range, so colors do not compare between tiles)");
        }
        if (overlayFactor > 1) {
            missing.add("the fiber-mask overlay is shown at 1/" + overlayFactor + " of the analyzed resolution");
        }
        if (p.straightnessEnabled() && p.radonOn()) missing.add("no Radon scalars");
        if (p.morphEnabled() && p.morphSummary()) {
            missing.add("no annotation-level morphometrics_summary.txt (one per tile under tiles/)");
        }
        if (p.emitNpz()) missing.add("no annotation-level window_metrics.npz (one per tile under tiles/)");
        if (!omitted.isEmpty()) {
            missing.add("these scalars, which cannot be combined across tiles: " + String.join(", ", omitted));
        }
        if (p.collagenObjects()) {
            missing.add("collagen objects are traced per tile: a fiber blob that crosses a tile seam becomes"
                    + " one object on each side, and a piece smaller than the minimum fiber area is dropped");
        }
        StringBuilder sb = new StringBuilder(String.format(
                Locale.ROOT,
                "Annotation \"%s\" was larger than %d MP at the analysis downsample and was analyzed in %d tiles.",
                annotation,
                budgetPx / 1_000_000,
                tiles));
        if (missing.isEmpty()) return sb.toString();
        sb.append(" For a tiled annotation:");
        for (String m : missing) sb.append("\n- ").append(m);
        return sb.toString();
    }

    /**
     * Reads one tile's windows.json and merges its windows into the
     * region-global map.
     *
     * <p>Tiles overlap by one window, so a position is offered by more than
     * one tile and the duplicates have to be resolved. The tile whose OWNED
     * rectangle ({@link TileGrid#ownedBoxes}) contains the window's centre
     * wins; any other tile's copy is only used when no owner has supplied one.
     *
     * <p>This used to be first-tile-wins, which is not the same thing and is
     * worse: a window near a tile edge sits partly outside that tile, so it
     * was measured against a boundary mask truncated at the tile edge. The
     * owning tile has the window comfortably inside it and measured the whole
     * thing. The owned boxes partition the region exactly, so every position
     * has exactly one owner.
     *
     * @param tileWindowsJson the tile's windows.json
     * @param box             tile box in region-local coordinates
     * @param ownedBox        the tile's owned rectangle, in TILE-LOCAL coordinates
     * @param out             region-global position to window, mutated
     * @param coreOwned       positions already supplied by their owning tile, mutated
     * @return number of windows this tile contributed or replaced
     */
    private static int mergeTileWindows(
            Path tileWindowsJson,
            TileGrid.Box box,
            TileGrid.Box tileInRead,
            TileGrid.Box ownedBox,
            Map<Long, JsonObject> out,
            Set<Long> coreOwned)
            throws IOException {
        if (!Files.isRegularFile(tileWindowsJson)) return 0;
        int kept = 0;
        try (Reader reader = Files.newBufferedReader(tileWindowsJson)) {
            JsonObject root = new Gson().fromJson(reader, JsonObject.class);
            if (root == null || !root.has("windows")) return 0;
            for (JsonElement el : root.getAsJsonArray("windows")) {
                if (!el.isJsonObject()) continue;
                JsonObject wObj = el.getAsJsonObject().deepCopy();
                int lx = wObj.get("x").getAsInt();
                int ly = wObj.get("y").getAsInt();
                // Windows in the read margin belong to other tiles: keep this tile's own, as before.
                int ww = wObj.has("w") ? wObj.get("w").getAsInt() : 0;
                int wh = wObj.has("h") ? wObj.get("h").getAsInt() : 0;
                if (lx < tileInRead.x()
                        || ly < tileInRead.y()
                        || lx + ww > tileInRead.x() + tileInRead.w()
                        || ly + wh > tileInRead.y() + tileInRead.h()) continue;
                int gx = lx + box.x();
                int gy = ly + box.y();
                long key = ((long) gx << 32) | (gy & 0xFFFFFFFFL);

                boolean owns = ownsWindowCentre(ownedBox, wObj, lx, ly);
                if (coreOwned.contains(key)) continue; // owner already supplied it
                if (!owns && out.containsKey(key)) continue; // keep what we have

                wObj.addProperty("x", gx);
                wObj.addProperty("y", gy);
                out.put(key, wObj);
                if (owns) coreOwned.add(key);
                kept++;
            }
        }
        return kept;
    }

    /**
     * @param ownedBox tile-local owned rectangle, or null when the grid is untiled
     * @param wObj     the window entry, for its width and height
     * @param lx       window left edge, tile-local
     * @param ly       window top edge, tile-local
     * @return true when the window's centre falls inside this tile's owned rectangle
     */
    private static boolean ownsWindowCentre(TileGrid.Box ownedBox, JsonObject wObj, int lx, int ly) {
        if (ownedBox == null) return true;
        int w = wObj.has("w") ? wObj.get("w").getAsInt() : 0;
        int h = wObj.has("h") ? wObj.get("h").getAsInt() : 0;
        int cx = lx + w / 2;
        int cy = ly + h / 2;
        return cx >= ownedBox.x()
                && cy >= ownedBox.y()
                && cx < ownedBox.x() + ownedBox.w()
                && cy < ownedBox.y() + ownedBox.h();
    }

    /** Writes the merged window list in the same schema a single-shot run produces. */
    private static void writeMergedWindows(
            Path outFile,
            JsonArray windows,
            int windowPx,
            int stridePx,
            TileGrid grid,
            FiberAnalysisParams params,
            double pixelSizeEffUm)
            throws IOException {
        JsonObject root = new JsonObject();
        JsonObject meta = new JsonObject();
        meta.addProperty("tiled", true);
        meta.addProperty("n_tiles", grid.count());
        meta.addProperty("pixel_size_um", pixelSizeEffUm);
        meta.addProperty("window_size_um", params.windowSizeUm());
        meta.addProperty("window_overlap_percent", params.windowOverlapPercent());
        meta.addProperty("angle_convention", ProjectThresholds.ANGLES_COUNTERCLOCKWISE);
        root.add("meta", meta);
        root.addProperty("window_px", windowPx);
        root.addProperty("stride_px", stridePx);
        root.addProperty("window_um", params.windowSizeUm());
        root.add("windows", windows);
        Files.writeString(
                outFile, new GsonBuilder().setPrettyPrinting().create().toJson(root));
    }

    /**
     * Annotation-level scalars that are ADDITIVE over area, so tiles must be
     * summed. Averaging these reports roughly 1/N of the truth on an N-tile
     * run -- a 112-tile slide would return a total skeleton length of about
     * 1/112 of the real one. Emitters: pipeline.py:491-501 (pixel counts and
     * areas) and :533-539 (length, branch points, endpoints).
     */
    private static final Set<String> ADDITIVE_TILE_SCALARS = Set.of(
            "fiber_pixels",
            "zone_pixels",
            "fiber_in_zone_pixels",
            "region_pixels",
            "zone_area_um2",
            "fiber_in_zone_area_um2",
            "morphometrics.total_length_px",
            "morphometrics.total_length_um",
            "morphometrics.gap_count",
            "ignored_above.zone_pixels");

    /** Gap means, combined weighted by each tile's {@code morphometrics.gap_count}. */
    private static final String GAP_MEAN = "morphometrics.gap_mean_um";

    /** Gap maxima, combined as the largest. */
    private static final String GAP_MAX = "morphometrics.gap_max_um";

    /**
     * Scalars that cannot be combined across tiles from the tile summaries
     * alone, and are therefore OMITTED from a tiled run rather than
     * approximated.
     *
     * <p>Angles here are axial (0-180), so an arithmetic mean crosses the wrap:
     * 179 deg and 1 deg average to 90 deg when the answer is 0 deg. Combining
     * them needs the per-tile vector sums on 2*theta, which the scalar summary
     * does not carry. Fractal dimension is not an average either -- D of the
     * union is not the mean of per-tile D.
     */
    private static final Set<String> UNCOMBINABLE_TILE_SCALARS = Set.of(
            "morphometrics.fractal_dimension",
            "straightness.radon.theta_star_deg",
            // Skeleton topology is not additive across a seam. Cutting a fiber
            // at a tile edge creates an endpoint on each side that the whole
            // annotation does not have, and can destroy a branch point. Summing
            // them inflates endpoints and deflates branches by an amount that
            // grows with the tile count -- measured at +70% and -100% on a
            // 9-tile run. A per-window count is still reported and is unaffected.
            "morphometrics.branch_points",
            "morphometrics.endpoints",
            // Order statistics do not combine: the mean of per-tile medians
            // is not the median of the whole annotation, and neither is the
            // mean of per-tile 10th percentiles the 10th percentile. The
            // per-window arrays carry the distribution if it is wanted.
            "straightness.straightness_p10",
            "straightness.straightness_median",
            "straightness.straightness_sd",
            "straightness.median_fiber_len_px");

    /**
     * Combines per-tile scalar summaries.
     *
     * <p>Additive keys are summed over every tile, including a tile that owns
     * no window centre: its owned pixels still count.
     * Coverage and HDM are then recomputed from the summed pixel counts rather
     * than averaged; gap widths combine by gap count (mean) and maximum;
     * angular, non-linear and seam-sensitive keys are dropped; the rest are
     * averaged weighted by the windows each tile contributed, so a sliver
     * tile does not count as much as a full one.
     *
     * <p>A plain sum is correct here ONLY because each tile was told to count
     * just the rectangle it owns ({@link TileGrid#ownedBoxes}, forwarded to the
     * segmenter as {@code core_x/y/w/h}). Tiles overlap by one window so the
     * window lattice survives a split; without that restriction every seam
     * strip lands in the total twice.
     *
     * <p>Dropping beats approximating here. These numbers end up in papers, and
     * a silently wrong total is worse than an absent one -- the caller can see
     * a missing key, but cannot see a total that is 1/N of the truth.
     *
     * @param tileScalars per-tile flattened scalar summaries, successful tiles only
     * @param weights     windows contributed by each tile, index-aligned
     * @return the merged summary; omitted keys are listed at INFO
     */
    private static Map<String, Double> aggregateTileScalars(
            List<Map<String, Double>> tileScalars, List<Integer> weights) {
        Map<String, Double> sums = new LinkedHashMap<>();
        Map<String, Double> weightedSums = new LinkedHashMap<>();
        Map<String, Double> totalWeight = new LinkedHashMap<>();
        Set<String> dropped = new java.util.TreeSet<>();
        double gapSum = 0;
        double gapCount = 0;
        Double gapMax = null;

        for (int i = 0; i < tileScalars.size(); i++) {
            double wgt = i < weights.size() ? Math.max(0, weights.get(i)) : 0;
            Map<String, Double> tile = tileScalars.get(i);
            for (Map.Entry<String, Double> e : tile.entrySet()) {
                String key = e.getKey();
                Double v = e.getValue();
                if (v == null || v.isNaN() || v.isInfinite()) continue;
                if (UNCOMBINABLE_TILE_SCALARS.contains(key) || key.endsWith("_deg")) {
                    dropped.add(key);
                } else if (ADDITIVE_TILE_SCALARS.contains(key)) {
                    sums.merge(key, v, Double::sum);
                } else if (key.equals(GAP_MEAN)) {
                    double n = tile.getOrDefault("morphometrics.gap_count", 0.0);
                    gapSum += v * n;
                    gapCount += n;
                } else if (key.equals(GAP_MAX)) {
                    gapMax = gapMax == null ? v : Math.max(gapMax, v);
                } else if (wgt > 0) {
                    weightedSums.merge(key, v * wgt, Double::sum);
                    totalWeight.merge(key, wgt, Double::sum);
                }
            }
        }

        Map<String, Double> out = new LinkedHashMap<>(sums);
        for (Map.Entry<String, Double> e : weightedSums.entrySet()) {
            double tw = totalWeight.getOrDefault(e.getKey(), 0.0);
            if (tw > 0) out.put(e.getKey(), e.getValue() / tw);
        }
        if (gapCount > 0) out.put(GAP_MEAN, gapSum / gapCount);
        if (gapMax != null) out.put(GAP_MAX, gapMax);
        // Ratios of totals, from the totals: averaging per-tile ratios weights
        // a tile by its windows, not by its pixels.
        double zone = sums.getOrDefault("zone_pixels", 0.0);
        double fiberInZone = sums.getOrDefault("fiber_in_zone_pixels", 0.0);
        double region = sums.getOrDefault("region_pixels", 0.0);
        if (zone > 0) {
            out.put("fiber_coverage_zone_percent", 100.0 * fiberInZone / zone);
            if (out.containsKey("morphometrics.hdm_coverage"))
                out.put("morphometrics.hdm_coverage", fiberInZone / zone);
        }
        if (region > 0 && sums.containsKey("fiber_pixels")) {
            out.put("fiber_coverage_region_percent", 100.0 * sums.get("fiber_pixels") / region);
        }
        if (!dropped.isEmpty()) {
            logger.info(
                    "Tiled run: omitted {} scalar(s) that cannot be combined across tiles: {}",
                    dropped.size(),
                    String.join(", ", dropped));
        }
        return out;
    }

    /**
     * Keys a tiled run cannot combine, as they appear across the given tiles.
     *
     * <p>Mirrors the drop rule in {@link #aggregateTileScalars} so the sidecar
     * can name what is missing instead of leaving the reader to notice an
     * absent line.
     *
     * @param tileScalars per-tile flattened scalar summaries
     * @return the dropped keys, sorted
     */
    static Set<String> droppedTileScalarKeys(List<Map<String, Double>> tileScalars) {
        Set<String> dropped = new java.util.TreeSet<>();
        for (Map<String, Double> tile : tileScalars) {
            for (Map.Entry<String, Double> e : tile.entrySet()) {
                Double v = e.getValue();
                if (v == null || v.isNaN() || v.isInfinite()) continue;
                if (UNCOMBINABLE_TILE_SCALARS.contains(e.getKey()) || e.getKey().endsWith("_deg")) {
                    dropped.add(e.getKey());
                }
            }
        }
        return dropped;
    }

    /**
     * Writes the annotation-level {@code results.json} for a tiled run.
     *
     * <p>Shaped so a reader can tell at a glance that this is an aggregate and
     * not a single-shot result: the scalars sit under {@code summary}, and
     * {@code tiling} records how they were produced and what could not be
     * combined. Per-tile {@code results.json} files remain under {@code tiles/}
     * with their own tile-local values.
     *
     * @param path         destination file
     * @param summary      merged scalar summary
     * @param tileScalars  the per-tile summaries it was merged from; the dropped
     *                     keys can only be named from these, as {@code summary}
     *                     has already had them removed
     * @param grid         the tile geometry used
     * @param tilesFailed  tiles that threw
     * @param windowCount  windows in the merged lattice
     * @param runId        Python run id of the first tile, or empty
     * @throws IOException if the file cannot be written
     */
    private static void writeTiledSummaryJson(
            Path path,
            Map<String, Double> summary,
            List<Map<String, Double>> tileScalars,
            TileGrid grid,
            int tilesFailed,
            int tilesSkipped,
            int windowCount,
            String runId,
            boolean radonRequested,
            int marginPx)
            throws IOException {
        JsonObject root = new JsonObject();
        root.addProperty("result_kind", "tiled_aggregate");
        root.addProperty("angle_convention", ProjectThresholds.ANGLES_COUNTERCLOCKWISE);
        if (!runId.isEmpty()) root.addProperty("run_id", runId);

        JsonObject tiling = new JsonObject();
        tiling.addProperty("tiles_total", grid.count());
        tiling.addProperty("tiles_succeeded", tileScalars.size());
        tiling.addProperty("tiles_failed", tilesFailed);
        tiling.addProperty("tiles_skipped_outside_zone", tilesSkipped);
        tiling.addProperty("window_px", grid.windowPx());
        tiling.addProperty("stride_px", grid.stride());
        tiling.addProperty("tile_step_px", grid.step());
        // Read margin around each tile; absent in runs from before tiles had one.
        tiling.addProperty("read_margin_px", marginPx);
        tiling.addProperty("merged_windows", windowCount);
        tiling.addProperty(
                "additive_scalars",
                "summed over the rectangle each tile alone owns, so the"
                        + " one-window tile overlap is not counted twice");
        tiling.addProperty(
                "averaged_scalars",
                "weighted by the windows each tile contributed; coverage and HDM are recomputed from the"
                        + " summed pixel counts, and gap widths combine by gap count (mean) and maximum");
        JsonArray droppedArr = new JsonArray();
        for (String k : droppedTileScalarKeys(tileScalars)) droppedArr.add(k);
        tiling.add("omitted_scalars", droppedArr);
        if (radonRequested) {
            tiling.addProperty(
                    "radon",
                    "not computed: the Radon profile of an annotation is not the average of its tiles' profiles");
        }
        root.add("tiling", tiling);

        JsonObject summaryObj = new JsonObject();
        for (Map.Entry<String, Double> e : summary.entrySet()) {
            summaryObj.addProperty(e.getKey(), e.getValue());
        }
        root.add("summary", summaryObj);

        Files.writeString(path, new Gson().toJson(root));
        logger.info("Annotation-level tiled summary written to {}", path.getFileName());
    }

    /**
     * Builds the input map handed to {@code run_fiber_analysis.py}. The names
     * here ARE the script's contract -- changing one means updating both sides.
     */
    private Map<String, Object> buildScriptInputs(
            FiberAnalysisParams p,
            double pixelSizeUm,
            Path regionPng,
            Path boundaryMaskPng,
            Path outputDir,
            int regionX,
            int regionY,
            int regionW,
            int regionH,
            int bboxXInRegion,
            int bboxYInRegion,
            int bboxW,
            int bboxH)
            throws IOException {
        return buildScriptInputs(
                p,
                pixelSizeUm,
                regionPng,
                boundaryMaskPng,
                outputDir,
                regionX,
                regionY,
                regionW,
                regionH,
                bboxXInRegion,
                bboxYInRegion,
                bboxW,
                bboxH,
                null);
    }

    /**
     * As above, restricting the additive scalars to {@code coreBox}.
     *
     * @param coreBox tile-local rectangle this call alone owns, or null for
     *                the whole region
     * @return the Appose input map
     */
    private Map<String, Object> buildScriptInputs(
            FiberAnalysisParams p,
            double pixelSizeUm,
            Path regionPng,
            Path boundaryMaskPng,
            Path outputDir,
            int regionX,
            int regionY,
            int regionW,
            int regionH,
            int bboxXInRegion,
            int bboxYInRegion,
            int bboxW,
            int bboxH,
            TileGrid.Box coreBox)
            throws IOException {
        Map<String, Object> in = new HashMap<>();

        // Region image (read by Python via PIL)
        in.put("region_image_path", regionPng.toString());
        in.put("region_w", regionW);
        in.put("region_h", regionH);
        in.put("region_offset_x", regionX);
        in.put("region_offset_y", regionY);

        // Polygon-rasterised boundary mask (Java-side). Python prefers this over
        // the bbox when the file exists; the bbox fields remain as a fallback so
        // the script still works if the mask write fails or is omitted.
        in.put("boundary_mask_path", boundaryMaskPng.toString());

        // Annotation bbox in region-local coords (fallback boundary mask source).
        in.put("bbox_x", bboxXInRegion);
        in.put("bbox_y", bboxYInRegion);
        in.put("bbox_w", bboxW);
        in.put("bbox_h", bboxH);

        // Search area
        in.put("pixel_size_um", pixelSizeUm);
        in.put("border_zone_width_um", p.borderZoneUm());
        in.put("zone_mode", p.zoneMode());

        // Segmentation
        in.put("seg_source", p.segSource());
        in.put("seg_channel", p.internalChannel());
        in.put("threshold_method", p.thresholdMethod().toLowerCase(Locale.ROOT));
        in.put("manual_threshold", p.manualThreshold());
        in.put("manual_response_threshold", p.manualResponseThreshold());
        in.put("ridge_filter", p.ridgeFilter().toLowerCase(Locale.ROOT));
        // All spatial inputs are exposed to the user in microns. Convert to
        // pixels here using this image's measured pixel size so the Python
        // side (which fundamentally operates in pixel-domain arrays) can stay
        // unchanged. Each image's pixel size is resolved per-annotation in
        // pixelSizeUm above, so cross-image runs convert correctly.
        in.put("sigma_min", p.sigmaMinUm() / pixelSizeUm);
        in.put("sigma_max", p.sigmaMaxUm() / pixelSizeUm);
        in.put("sigma_step", p.sigmaStepUm() / pixelSizeUm);
        // Min fiber area was supplied as um^2; pixels^2 = um^2 / (um/px)^2.
        in.put("min_fiber_area_px", (int) Math.max(0, Math.round(p.minFiberAreaUm2() / (pixelSizeUm * pixelSizeUm))));
        in.put("existing_mask_path", p.maskFile());
        // Project-calibrated threshold + brightfield handling. The Python
        // side reads project_threshold_norm only when threshold_method ==
        // 'project_otsu'; the others ignore it.
        in.put("invert_intensity", p.invertIntensity());
        in.put("rolling_ball_radius", (int) Math.max(0, Math.round(p.rollingBallRadiusUm() / pixelSizeUm)));
        in.put("ignore_above", Math.max(0, p.ignoreAboveGray()));
        if ("Project Otsu (calibrated)".equals(p.thresholdMethod())
                && p.projectCalibrationName() != null
                && !p.projectCalibrationName().isBlank()) {
            Path calProjDir = projectDirAtLaunch != null ? projectDirAtLaunch : resolveProjectDir();
            Double thr = loadCalibratedThreshold(p.projectCalibrationName(), calProjDir);
            if (thr == null) {
                // Refuse rather than let Python fall back to per-region Otsu.
                // The fallback is silent in everything a user looks at: the run
                // succeeds, every file is written, and only a line buried in
                // the log says the threshold was not the calibrated one. A
                // whole 26-image project was analysed that way, each region
                // cutting at its own threshold, which is precisely what
                // choosing a project calibration asks the tool not to do.
                Path projDir = calProjDir;
                throw new IOException("Project Otsu (calibrated) is selected with calibration '"
                        + p.projectCalibrationName() + "', but its threshold could not be loaded"
                        + (projDir == null
                                ? ". No project could be resolved -- a calibrated run needs an open project."
                                : " from " + projDir.resolve("fiber-analysis")
                                        + ". Run the project calibration first, or pick another threshold method.")
                        + " Refusing to fall back to per-region Otsu, which would make the images"
                        + " incomparable without saying so.");
            }
            String mismatch = CalibrationCheck.mismatch(
                    p.projectCalibrationName(), calProjDir, CalibrationCheck.Target.of(p, pixelSizeUm));
            if (mismatch != null) throw new IOException(mismatch);
            in.put("project_threshold_norm", thr);
            // Also normalise the threshold_method string into the snake_case
            // value the Python segmentation module recognises.
            in.put("threshold_method", "project_otsu");
        }
        if (runThreshold != null && poolsThreshold(p)) {
            in.put("threshold_method", "project_otsu");
            in.put("project_threshold_norm", runThreshold);
        }

        // Owned core: when a tiled run sets this, the segmenter counts additive
        // scalars only inside it, so overlapping tiles do not double-count the
        // seam. Absent on an untiled run, where the whole region is owned.
        if (coreBox != null) {
            in.put("core_x", coreBox.x());
            in.put("core_y", coreBox.y());
            in.put("core_w", coreBox.w());
            in.put("core_h", coreBox.h());
        }

        // Window analysis
        in.put("window_enabled", p.windowEnabled());
        in.put("window_size_um", p.windowSizeUm());
        in.put("window_overlap_percent", p.windowOverlapPercent());
        in.put("window_create_objects", p.windowObjects());
        in.put("min_window_coverage_percent", p.minWindowCoveragePercent());

        // Straightness
        in.put("straightness_enabled", p.straightnessEnabled());
        in.put("tortuosity_on", p.tortuosityOn());
        in.put("radon_on", p.radonOn());
        in.put("min_branch_um", p.minBranchUm());

        // Morphometrics
        in.put("morph_enabled", p.morphEnabled());
        in.put("morph_branch", p.branchpoints());
        in.put("morph_endpoints", p.endpoints());
        in.put("morph_length", p.length());
        in.put("morph_curvature", p.curvature());
        in.put("morph_hdm", p.hdm());
        in.put("morph_lac", p.lacunarity());
        in.put("morph_fd", p.fractal());
        in.put("morph_gaps", p.gapAnalysis());
        // Box-size lists are in microns; convert each element to integer px,
        // floor at 1 to keep the histograms / box-count meaningful at small
        // pixel-size images, and drop duplicates that collide after rounding.
        in.put("lac_box_sizes_px", umListToPxCsv(p.lacBoxSizesUm(), pixelSizeUm, "Lacunarity box sizes"));
        in.put("fractal_box_sizes_px", umListToPxCsv(p.fractalBoxSizesUm(), pixelSizeUm, "Fractal box sizes"));

        // Texture
        in.put("texture_enabled", p.textureEnabled());
        in.put("quant_levels", p.quantLevels());
        in.put("glcm_gray_min", runGlcmRange != null ? runGlcmRange.min() : p.glcmGrayMin());
        in.put("glcm_gray_max", runGlcmRange != null ? runGlcmRange.max() : p.glcmGrayMax());
        in.put("glcm_distances_px", umListToPxCsv(p.glcmDistancesUm(), pixelSizeUm, "GLCM distances"));
        in.put("texture_contrast", p.contrast());
        in.put("texture_correlation", p.correlation());
        in.put("texture_energy", p.energy());
        in.put("texture_homogeneity", p.homogeneity());
        in.put("texture_entropy", p.entropy());
        in.put("texture_dissimilarity", p.dissimilarity());
        in.put("glcm_per_distance", p.glcmPerDistance());

        // Output
        in.put("output_dir", outputDir.toString());
        // Collagen object creation reads back the mask PNG alpha channel, so
        // force the emission whenever objects are wanted even if the user
        // turned the viewer overlay off.
        in.put("emit_fiber_mask_png", p.fiberMaskOverlay() || p.collagenObjects());
        in.put("emit_straightness_png", p.straightnessHeatmap());
        in.put("emit_glcm_png", p.glcmHeatmap());
        in.put("emit_morph_summary", p.morphSummary());
        in.put("emit_json_sidecar", p.jsonSidecar());
        in.put("emit_npz", p.emitNpz());

        // Provenance -- echoed back by the Python script into results.json /
        // windows.json so a sidecar can be matched to the build that produced
        // it (PI M1 / M2 fix).
        String extVersion = GeneralTools.getPackageVersion(FiberAnalysisWorkflow.class);
        in.put("extension_version", extVersion != null ? extVersion : "0.1.0-SNAPSHOT");

        return in;
    }

    private void appendResult(AnnotationResult res) {
        if (panel == null) {
            logger.info(
                    "No results panel registered; result for {} written to {}", res.annotationName(), res.outputDir());
            return;
        }
        HeadlessFx.runLater(() -> {
            try {
                panel.getClass()
                        .getMethod("appendResult", AnnotationResult.class)
                        .invoke(panel, res);
            } catch (Exception e) {
                logger.warn("Could not append result to panel: {}", e.getMessage());
            }
        });
    }

    private static Map<String, Double> flattenScalars(JsonObject obj) {
        Map<String, Double> out = new LinkedHashMap<>();
        flatten(obj, "", out);
        return out;
    }

    private static void flatten(JsonElement el, String prefix, Map<String, Double> out) {
        if (el == null || el.isJsonNull()) return;
        if (el.isJsonPrimitive()) {
            if (el.getAsJsonPrimitive().isNumber()) {
                out.put(prefix, el.getAsDouble());
            }
            return;
        }
        if (el.isJsonObject()) {
            JsonObject o = el.getAsJsonObject();
            for (Map.Entry<String, JsonElement> e : o.entrySet()) {
                String key = prefix.isEmpty() ? e.getKey() : prefix + "." + e.getKey();
                flatten(e.getValue(), key, out);
            }
        }
        // arrays intentionally skipped for the flat-scalar summary
    }

    /**
     * Deletes a region's input image once Python has finished with it: it is re-readable from the
     * image, and at full resolution it was most of a run folder (112 MB for one tile).
     *
     * @param png the region image
     */
    private static void deleteRegionImage(Path png) {
        try {
            Files.deleteIfExists(png);
        } catch (IOException e) {
            logger.debug("Could not delete {}: {}", png, e.getMessage());
        }
    }

    private static void registerIfExists(Map<String, Path> out, String key, Path candidate) {
        if (Files.isRegularFile(candidate)) {
            out.put(key, candidate);
        }
    }

    /**
     * The pixel size a run analyzes an image at.
     *
     * @param p         the run's parameters
     * @param imageData the image
     * @return the image's own pixel size in um, or the override when the user chose to override
     * @throws MissingPixelSizeException if the image's pixel size is asked for and it has none
     */
    static double resolvePixelSizeUm(FiberAnalysisParams p, ImageData<BufferedImage> imageData) {
        if (!p.useImagePixelSize()) {
            return p.pixelSizeOverrideUm();
        }
        PixelCalibration cal = imageData.getServer().getPixelCalibration();
        if (cal != null && cal.hasPixelSizeMicrons()) {
            return cal.getAveragedPixelSizeMicrons();
        }
        throw new MissingPixelSizeException("'"
                + imageData.getServer().getMetadata().getName()
                + "' has no pixel size, so lengths in um cannot be converted. " + MissingPixelSizeException.REMEDY);
    }

    /**
     * Converts a comma-separated list of micron values into a comma-separated
     * list of integer pixel values for the Python side. Each element is
     * rounded to the nearest int and floored at 1 px so the histograms /
     * GLCM offsets remain meaningful. Duplicates that collide after rounding
     * are de-duped while preserving order.
     */
    static String umListToPxCsv(String umList, double pixelSizeUm) {
        return umListToPxCsv(umList, pixelSizeUm, null);
    }

    /**
     * As {@link #umListToPxCsv(String, double)}, naming the setting so a
     * collapse can be reported usefully.
     *
     * <p>Rounding microns to whole pixels can map several requested scales onto
     * one offset -- the default GLCM distances {@code 0.1,0.2,0.3} um all land
     * on 1 px at 0.25 um/px, so a user asking for three scales silently gets
     * one. That is worth a WARN: the setting looks honoured in the dialog and
     * in the params record either way.
     *
     * @param umList      comma-separated microns
     * @param pixelSizeUm effective pixel size
     * @param settingName label for the log line, or null to stay quiet
     * @return comma-separated distinct pixel values
     */
    static String umListToPxCsv(String umList, double pixelSizeUm, String settingName) {
        if (umList == null || umList.isBlank() || pixelSizeUm <= 0) return "";
        java.util.LinkedHashSet<Integer> seen = new java.util.LinkedHashSet<>();
        int requested = 0;
        for (String tok : umList.split(",")) {
            String t = tok.trim();
            if (t.isEmpty()) continue;
            try {
                double v = Double.parseDouble(t);
                if (v <= 0) continue;
                requested++;
                int px = (int) Math.max(1, Math.round(v / pixelSizeUm));
                seen.add(px);
            } catch (NumberFormatException ignored) {
                // skip malformed tokens; validation in the dialog already gated this
            }
        }
        if (settingName != null && requested > seen.size()) {
            logger.warn(
                    "{}: {} requested scale(s) [{}] um collapse to {} distinct pixel offset(s) [{}]"
                            + " at {} um/px -- the finer scales cannot be resolved at this resolution",
                    settingName,
                    requested,
                    umList.replace(" ", ""),
                    seen.size(),
                    seen.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(",")),
                    String.format(Locale.ROOT, "%.4f", pixelSizeUm));
        }
        return seen.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(","));
    }

    /**
     * Reads {@code <project>/fiber-analysis/calibration_<name>.json} and
     * returns the calibrated {@code threshold_normalised} value. Returns
     * {@code null} if the file is missing or malformed -- the Python side
     * then falls back to per-region Otsu and logs a warning.
     */
    /**
     * Directory holding the open project, or null when there is none.
     *
     * <p>Checks the GUI singleton first, then {@code QP.getProject()}. The
     * second matters because the GUI singleton is null in every non-GUI
     * context -- a Groovy script under {@code QuPath script}, a batch run, a
     * harness scenario -- and without it the calibrated threshold silently
     * could not be found, so a project_otsu run quietly degraded to
     * per-region Otsu. That is the exact behaviour calibration exists to
     * prevent, and it looked like a successful run.
     *
     * @return the project directory, or null
     */
    static Path resolveProjectDir() {
        try {
            QuPathGUI gui = QuPathGUI.getInstance();
            if (gui != null && gui.getProject() != null && gui.getProject().getPath() != null) {
                return gui.getProject().getPath().getParent();
            }
        } catch (Exception ex) {
            logger.debug("No GUI project: {}", ex.getMessage());
        }
        try {
            Project<BufferedImage> proj = QP.getProject();
            if (proj != null && proj.getPath() != null) {
                return proj.getPath().getParent();
            }
        } catch (Exception ex) {
            logger.debug("No scripting project: {}", ex.getMessage());
        }
        return null;
    }

    public static Double loadCalibratedThreshold(String calibrationName) {
        return loadCalibratedThreshold(calibrationName, resolveProjectDir());
    }

    /**
     * @param calibrationName calibration to load
     * @param projDir         project directory, or null to give up
     * @return the calibrated threshold on [0,1], or null
     */
    static Double loadCalibratedThreshold(String calibrationName, Path projDir) {
        if (calibrationName == null || calibrationName.isBlank()) return null;
        try {
            if (projDir == null) return null;
            Path calFile = projDir.resolve("fiber-analysis").resolve("calibration_" + calibrationName + ".json");
            if (!Files.isRegularFile(calFile)) return null;
            JsonObject obj = new Gson().fromJson(Files.readString(calFile), JsonObject.class);
            if (obj == null || !obj.has("threshold_normalised")) return null;
            return obj.get("threshold_normalised").getAsDouble();
        } catch (Exception ex) {
            logger.warn("Could not read calibration '{}': {}", calibrationName, ex.getMessage());
            return null;
        }
    }

    /**
     * Resolves the base directory under which the per-run subdirectory is
     * created. Priority:
     * <ol>
     *   <li>The user-set {@code outputDir} from the dialog, if non-blank.</li>
     *   <li>{@code <project>/fiber-analysis/} when a QuPath project is open.</li>
     *   <li>{@code ~/QuPath/fiber-out/} as the last-resort fallback.</li>
     * </ol>
     * The returned path is the *base* -- the workflow appends a per-run
     * timestamped subdirectory under it.
     *
     * @param p       the run's parameters
     * @param projDir the project folder, resolved on the thread that started the run (a script's
     *                batch project is per thread), or null
     * @return the base folder
     */
    static Path resolveBaseOutputRoot(FiberAnalysisParams p, Path projDir) {
        String configured = p.outputDir();
        if (configured != null && !configured.isBlank()) {
            return Paths.get(configured);
        }
        if (projDir != null) {
            return projDir.resolve("fiber-analysis");
        }
        return Paths.get(System.getProperty("user.home"), "QuPath", "fiber-out");
    }

    /**
     * The threshold an annotation run cuts at.
     *
     * @param p         the run's parameters
     * @param runSuffix appended to a pooled source (the run folder when this run pooled it)
     * @param pixelUm   the image's analysed pixel size
     * @return the identity, or null for an existing mask
     */
    ThresholdIdentity runIdentity(FiberAnalysisParams p, String runSuffix, double pixelUm) {
        if ("existing".equalsIgnoreCase(p.segSource())) return null;
        if (poolsThreshold(p)) {
            return ThresholdIdentity.of(
                    p, runThreshold, (runThresholdSource == null ? "" : runThresholdSource) + runSuffix, pixelUm);
        }
        if ("Project Otsu (calibrated)".equals(p.thresholdMethod())) {
            Path projDir = projectDirAtLaunch != null ? projectDirAtLaunch : resolveProjectDir();
            return ThresholdIdentity.of(
                    p,
                    loadCalibratedThreshold(p.projectCalibrationName(), projDir),
                    "calibration '" + p.projectCalibrationName() + "'",
                    pixelUm);
        }
        return ThresholdIdentity.of(p, null, null, pixelUm);
    }

    /** Records the run's threshold beside params.json, so the cut a run used is on disk. */
    private static void writeThresholdRecord(Path runDir, FiberAnalysisParams p, ThresholdIdentity id) {
        JsonObject o = new JsonObject();
        o.addProperty("identity", id.label());
        o.addProperty("threshold_method", p.thresholdMethod());
        o.addProperty("cut", id.cut());
        if (!Double.isNaN(id.value())) o.addProperty("value", id.value());
        o.addProperty("unit", id.unit().isEmpty() ? "fraction of full scale" : id.unit());
        o.addProperty("source", id.source());
        o.addProperty("settings_fingerprint", id.settings());
        if (id.pixelUm() > 0) o.addProperty("analysed_pixel_um", id.pixelUm());
        JsonObject settings = new JsonObject();
        settings.addProperty("channel", p.internalChannel());
        settings.addProperty("ridge_filter", p.ridgeFilter());
        settings.addProperty("sigma_min_um", p.sigmaMinUm());
        settings.addProperty("sigma_max_um", p.sigmaMaxUm());
        settings.addProperty("sigma_step_um", p.sigmaStepUm());
        settings.addProperty("invert_intensity", p.invertIntensity());
        settings.addProperty("rolling_ball_radius_um", p.rollingBallRadiusUm());
        settings.addProperty("ignore_above", p.ignoreAboveGray());
        settings.addProperty("min_fiber_area_um2", p.minFiberAreaUm2());
        settings.addProperty("analysis_downsample", Math.max(1.0, p.analysisDownsample()));
        o.add("settings", settings);
        try {
            Files.writeString(
                    runDir.resolve("threshold.json"),
                    new com.google.gson.GsonBuilder()
                            .setPrettyPrinting()
                            .create()
                            .toJson(o));
        } catch (IOException e) {
            logger.warn("Could not write threshold.json: {}", e.getMessage());
        }
    }

    /**
     * Writes the per-run {@code params.json} (machine-readable, suitable as
     * input to a batch run), {@code params.txt} (human-readable echo of every
     * dialog control), and {@code rerun.groovy} (headless re-run script).
     * All three land in the per-run subdir alongside the per-annotation
     * output folders. Delegates to {@link RunProvenance}.
     *
     * @param project     the project the run started from; null leaves the rerun script's project
     *                    path empty
     * @param annotations the input annotations -- their names and bounds are baked
     *                    into rerun.groovy so a re-run picks the same set.
     */
    static void writeParamsFiles(
            Path runDir,
            FiberAnalysisParams p,
            String paramsHash,
            String runStamp,
            ImageData<BufferedImage> imageData,
            Project<BufferedImage> project,
            List<PathObject> annotations)
            throws IOException {
        Map<String, Object> params = paramsAsOrderedMap(p);

        String imageName = null;
        if (imageData != null && imageData.getServer() != null) {
            try {
                imageName = imageData.getServer().getMetadata().getName();
            } catch (Exception ignored) {
                // best effort
            }
        }

        String projectPath = "";
        String entryId = "";
        if (project != null && project.getPath() != null) {
            projectPath = project.getPath().toAbsolutePath().toString();
            // The entry ID finds the image even after its entry is renamed.
            var entry = imageData == null ? null : project.getEntry(imageData);
            if (entry != null) entryId = entry.getID();
        }

        Map<String, String> placeholders = new LinkedHashMap<>();
        placeholders.put("PROJECT_PATH", projectPath);
        placeholders.put("PROJECT_PATH_LITERAL", RunProvenance.groovyString(projectPath));
        placeholders.put("IMAGE_NAME", imageName == null ? "" : imageName);
        placeholders.put("IMAGE_NAME_LITERAL", RunProvenance.groovyString(imageName == null ? "" : imageName));
        placeholders.put("ENTRY_ID_LITERAL", RunProvenance.groovyString(entryId));
        placeholders.put(
                "ANNOTATIONS_JSON_LITERAL", RunProvenance.groovyString(RerunAnnotations.describe(annotations)));

        List<String> txtHeader = List.of(
                "fiber-analysis run parameters",
                "Reload this run's settings by pointing the batch dialog at params.json in this folder,",
                "or re-run headlessly via:  QuPath script rerun.groovy");

        RunProvenance.writeAll(
                runDir,
                "params",
                RunProvenance.KIND_FIBER_ANALYSIS,
                params,
                txtHeader,
                imageName,
                runStamp,
                paramsHash,
                placeholders);
    }

    /**
     * Mirrors {@link #computeParamsHash}'s key ordering (TreeMap there, explicit
     * insertion order here) so a human reading params.txt sees fields grouped
     * by dialog section rather than alphabetically.
     */
    private static Map<String, Object> paramsAsOrderedMap(FiberAnalysisParams p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("searchArea", p.searchArea());
        m.put("classFilter", p.classFilter());
        m.put("borderZoneUm", p.borderZoneUm());
        m.put("zoneMode", p.zoneMode());
        m.put("useImagePixelSize", p.useImagePixelSize());
        m.put("pixelSizeOverrideUm", p.pixelSizeOverrideUm());
        m.put("analysisDownsample", p.analysisDownsample());
        m.put("segSource", p.segSource());
        m.put("internalChannel", p.internalChannel());
        m.put("thresholdMethod", p.thresholdMethod());
        m.put("projectCalibrationName", p.projectCalibrationName());
        m.put("manualThreshold", p.manualThreshold());
        m.put("manualResponseThreshold", p.manualResponseThreshold());
        m.put("ridgeFilter", p.ridgeFilter());
        m.put("sigmaMinUm", p.sigmaMinUm());
        m.put("sigmaMaxUm", p.sigmaMaxUm());
        m.put("sigmaStepUm", p.sigmaStepUm());
        m.put("minFiberAreaUm2", p.minFiberAreaUm2());
        m.put("invertIntensity", p.invertIntensity());
        m.put("rollingBallRadiusUm", p.rollingBallRadiusUm());
        m.put("ignoreAboveGray", p.ignoreAboveGray());
        m.put("maskSource", p.maskSource());
        m.put("classifierName", p.classifierName());
        m.put("objectClass", p.objectClass());
        m.put("maskFile", p.maskFile());
        m.put("windowEnabled", p.windowEnabled());
        m.put("windowSizeUm", p.windowSizeUm());
        m.put("windowOverlapPercent", p.windowOverlapPercent());
        m.put("windowObjects", p.windowObjects());
        m.put("minWindowCoveragePercent", p.minWindowCoveragePercent());
        m.put("straightnessEnabled", p.straightnessEnabled());
        m.put("tortuosityOn", p.tortuosityOn());
        m.put("radonOn", p.radonOn());
        m.put("minBranchUm", p.minBranchUm());
        m.put("morphEnabled", p.morphEnabled());
        m.put("branchpoints", p.branchpoints());
        m.put("endpoints", p.endpoints());
        m.put("length", p.length());
        m.put("curvature", p.curvature());
        m.put("hdm", p.hdm());
        m.put("lacunarity", p.lacunarity());
        m.put("fractal", p.fractal());
        m.put("gapAnalysis", p.gapAnalysis());
        m.put("lacBoxSizesUm", p.lacBoxSizesUm());
        m.put("fractalBoxSizesUm", p.fractalBoxSizesUm());
        m.put("textureEnabled", p.textureEnabled());
        m.put("quantLevels", p.quantLevels());
        m.put("glcmGrayMin", p.glcmGrayMin());
        m.put("glcmGrayMax", p.glcmGrayMax());
        m.put("glcmRangeMethod", p.glcmRangeMethod());
        m.put("glcmDistancesUm", p.glcmDistancesUm());
        m.put("contrast", p.contrast());
        m.put("correlation", p.correlation());
        m.put("energy", p.energy());
        m.put("homogeneity", p.homogeneity());
        m.put("entropy", p.entropy());
        m.put("dissimilarity", p.dissimilarity());
        m.put("outputDir", p.outputDir());
        m.put("fiberMaskOverlay", p.fiberMaskOverlay());
        m.put("straightnessHeatmap", p.straightnessHeatmap());
        m.put("glcmHeatmap", p.glcmHeatmap());
        m.put("morphSummary", p.morphSummary());
        m.put("jsonSidecar", p.jsonSidecar());
        m.put("emitNpz", p.emitNpz());
        m.put("collagenObjects", p.collagenObjects());
        m.put("glcmPerDistance", p.glcmPerDistance());
        return m;
    }

    private static String displayName(PathObject ann, int idx) {
        String n = ann.getName();
        if (n != null && !n.isBlank()) return n;
        String cls = ann.getPathClass() != null ? ann.getPathClass().toString() : "Annotation";
        return cls + " [" + idx + "]";
    }

    /**
     * Sanitises a user-supplied annotation name for use as a filesystem path
     * component. Hardened against Windows-specific failure modes that the
     * v0.1.0 sanitiser missed (Clinical-tester M3):
     *
     * <ul>
     *   <li>Strips invalid filename characters via QuPath's
     *       {@link GeneralTools#stripInvalidFilenameChars(String)}.</li>
     *   <li>Trims trailing dots and spaces (Windows silently folds both, so a
     *       sibling folder differing only in trailing punctuation would collide
     *       silently).</li>
     *   <li>Prepends an underscore when the result equals a Windows reserved
     *       device name ({@code CON}, {@code PRN}, {@code COM1}, etc.).</li>
     *   <li>Caps the component length at 80 characters so a deeply-nested
     *       project folder still fits under the legacy 260-char Windows MAX_PATH
     *       once the {@code annotation_NNN_} prefix and child filenames are
     *       added.</li>
     *   <li>Falls back to {@code "annotation"} on null/blank/all-stripped
     *       input, replacing the old "unnamed" placeholder.</li>
     * </ul>
     *
     * <p>Precedent: {@code claude-reports/2025-01-22_background-dialog-fix-filename-sanitization.md}.
     */
    private static String sanitizeAnnotationName(String raw) {
        if (raw == null) return "annotation";
        String stripped = GeneralTools.stripInvalidFilenameChars(raw);
        if (stripped == null) return "annotation";
        // Replace any remaining whitespace/path separators with underscores so
        // the component is shell-safe in the unsanitised cwd cases too.
        stripped = stripped.replaceAll("[\\s/\\\\:]+", "_");
        // Trim trailing dots and spaces (Windows refuses both at the OS layer).
        stripped = stripped.replaceAll("[. ]+$", "");
        if (stripped.isBlank()) return "annotation";
        // Path-component length cap. 80 chars leaves headroom for the
        // annotation_NNN_ prefix (~16 chars), the per-user output root, and
        // the child filenames (region.png, windows.json, etc.) under the
        // historic 260-char Windows MAX_PATH.
        if (stripped.length() > 80) {
            stripped = stripped.substring(0, 80);
        }
        // Windows reserved device names (case-insensitive), with or without
        // an extension. Prepend an underscore to dodge the collision.
        String upper = stripped.toUpperCase(Locale.ROOT);
        int dot = upper.indexOf('.');
        String stem = dot >= 0 ? upper.substring(0, dot) : upper;
        if (WINDOWS_RESERVED.contains(stem)) {
            stripped = "_" + stripped;
        }
        return stripped;
    }

    /**
     * Computes a stable hash of a {@link FiberAnalysisParams} for run-to-run
     * comparison. Serialises the record to a JSON string with sorted keys
     * (TreeMap), takes SHA-256, returns the first 12 hex chars (~48 bits ->
     * birthday collision at 16.8M runs, well beyond v1 testbed scale).
     */
    /**
     * Adds objects to a hierarchy and returns once they are in it: on the JavaFX thread when it
     * runs (the hierarchy may be on screen), directly when there is no display. A batch saves
     * the image right after a run, so the objects must be there by then.
     *
     * @param hierarchy the image's hierarchy; nothing happens when null
     * @param objects   the objects; nothing happens when empty
     * @param what      log label
     */
    static void addToHierarchy(PathObjectHierarchy hierarchy, List<PathObject> objects, String what) {
        if (hierarchy == null || objects.isEmpty()) return;
        List<PathObject> toAdd = new ArrayList<>(objects);
        Runnable add = () -> {
            hierarchy.addObjects(toAdd);
            logger.info("Added {} {} objects to hierarchy", toAdd.size(), what);
        };
        if (!HeadlessFx.isReady() || javafx.application.Platform.isFxApplicationThread()) {
            add.run();
            return;
        }
        java.util.concurrent.FutureTask<Void> task = new java.util.concurrent.FutureTask<>(add, null);
        javafx.application.Platform.runLater(task);
        try {
            task.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (java.util.concurrent.ExecutionException e) {
            logger.error("Could not add {} objects", what, e.getCause());
        }
    }

    static String computeParamsHash(FiberAnalysisParams p) {
        Map<String, Object> ordered = new TreeMap<>();
        ordered.put("borderZoneUm", p.borderZoneUm());
        ordered.put("zoneMode", p.zoneMode());
        ordered.put("useImagePixelSize", p.useImagePixelSize());
        ordered.put("pixelSizeOverrideUm", p.pixelSizeOverrideUm());
        ordered.put("segSource", p.segSource());
        ordered.put("internalChannel", p.internalChannel());
        ordered.put("thresholdMethod", p.thresholdMethod());
        ordered.put("manualThreshold", p.manualThreshold());
        ordered.put("manualResponseThreshold", p.manualResponseThreshold());
        ordered.put("ridgeFilter", p.ridgeFilter());
        ordered.put("sigmaMinUm", p.sigmaMinUm());
        ordered.put("sigmaMaxUm", p.sigmaMaxUm());
        ordered.put("sigmaStepUm", p.sigmaStepUm());
        ordered.put("minFiberAreaUm2", p.minFiberAreaUm2());
        // Only when set, so the hash of every run without a ceiling stays what it was.
        if (p.ignoreAboveGray() > 0) ordered.put("ignoreAboveGray", p.ignoreAboveGray());
        ordered.put("maskSource", p.maskSource());
        ordered.put("classifierName", p.classifierName());
        ordered.put("objectClass", p.objectClass());
        ordered.put("maskFile", p.maskFile());
        ordered.put("windowEnabled", p.windowEnabled());
        ordered.put("windowSizeUm", p.windowSizeUm());
        ordered.put("windowOverlapPercent", p.windowOverlapPercent());
        ordered.put("windowObjects", p.windowObjects());
        ordered.put("minWindowCoveragePercent", p.minWindowCoveragePercent());
        ordered.put("straightnessEnabled", p.straightnessEnabled());
        ordered.put("tortuosityOn", p.tortuosityOn());
        ordered.put("radonOn", p.radonOn());
        ordered.put("minBranchUm", p.minBranchUm());
        ordered.put("morphEnabled", p.morphEnabled());
        ordered.put("branchpoints", p.branchpoints());
        ordered.put("endpoints", p.endpoints());
        ordered.put("length", p.length());
        ordered.put("curvature", p.curvature());
        ordered.put("hdm", p.hdm());
        ordered.put("lacunarity", p.lacunarity());
        ordered.put("fractal", p.fractal());
        ordered.put("gapAnalysis", p.gapAnalysis());
        ordered.put("lacBoxSizesUm", p.lacBoxSizesUm());
        ordered.put("fractalBoxSizesUm", p.fractalBoxSizesUm());
        ordered.put("textureEnabled", p.textureEnabled());
        ordered.put("quantLevels", p.quantLevels());
        // Only when set, so a full-scale run keeps its hash.
        if (GlcmRange.isAuto(p.glcmRangeMethod())) {
            ordered.put("glcmRangeMethod", p.glcmRangeMethod());
        } else if (p.glcmGrayMax() > 0) {
            ordered.put("glcmGrayMin", p.glcmGrayMin());
            ordered.put("glcmGrayMax", p.glcmGrayMax());
        }
        ordered.put("glcmDistancesUm", p.glcmDistancesUm());
        ordered.put("contrast", p.contrast());
        ordered.put("correlation", p.correlation());
        ordered.put("energy", p.energy());
        ordered.put("homogeneity", p.homogeneity());
        ordered.put("entropy", p.entropy());
        ordered.put("dissimilarity", p.dissimilarity());
        // Output toggles are excluded -- they affect what is written, not the
        // numbers computed. Same params with different output toggles still
        // produces the same windows.json measurements.

        String canonical = new Gson().toJson(ordered);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(canonical.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(String.format("%02x", b & 0xff));
            }
            return sb.substring(0, 12);
        } catch (Exception ex) {
            logger.warn("SHA-256 not available; using fallback hash: {}", ex.getMessage());
            return String.format("%012x", canonical.hashCode() & 0xffffffffL);
        }
    }

    /**
     * Rasterises the annotation's polygon into a binary mask sized to the dilated
     * region. Output PNG is 8-bit grayscale (0 = outside, 255 = inside). The Python
     * side loads it via PIL and casts to bool.
     *
     * <p>Implementation uses {@link ROI#getShape()} (a {@link java.awt.Shape} in
     * full-image pixel coordinates) and renders into a {@link BufferedImage} with
     * a translating AffineTransform so the shape lands in the region-local frame.
     * This sidesteps GeoJSON serialisation entirely while still respecting concave,
     * curved, and multi-part annotations.
     */
    /** The settings {@link PooledThreshold} pools under, from a run's parameters. */
    static PooledThreshold.Settings segmentationSettings(FiberAnalysisParams p) {
        return new PooledThreshold.Settings() {
            @Override
            public String thresholdMethod() {
                return p.thresholdMethod();
            }

            @Override
            public String segChannel() {
                return p.internalChannel();
            }

            @Override
            public String ridgeFilter() {
                return p.ridgeFilter();
            }

            @Override
            public double sigmaMinUm() {
                return p.sigmaMinUm();
            }

            @Override
            public double sigmaMaxUm() {
                return p.sigmaMaxUm();
            }

            @Override
            public double sigmaStepUm() {
                return p.sigmaStepUm();
            }

            @Override
            public boolean invertIntensity() {
                return p.invertIntensity();
            }

            @Override
            public double rollingBallRadiusUm() {
                return p.rollingBallRadiusUm();
            }

            @Override
            public int ignoreAboveGray() {
                return p.ignoreAboveGray();
            }
        };
    }

    /**
     * Points the Python run at the existing fiber mask of one region: a PNG written here for a pixel
     * classifier or object class, or the user's whole-image mask file, which Python cuts to the region.
     */
    private void putExistingMask(
            Map<String, Object> in,
            ImageData<BufferedImage> imageData,
            int regionX,
            int regionY,
            double ds,
            int width,
            int height,
            Path png)
            throws IOException {
        ExistingMask m = existingMask;
        if (m == null) return;
        if (m.writesMask()) {
            long fiber = m.write(imageData, regionX, regionY, ds, width, height, png);
            logger.debug("Existing fiber mask at ({},{}): {} fiber pixels", regionX, regionY, fiber);
            in.put("existing_mask_path", png.toString());
        } else {
            in.put("existing_mask_path", m.maskFile().toString());
            in.put("existing_mask_full_w", imageData.getServer().getWidth());
            in.put("existing_mask_full_h", imageData.getServer().getHeight());
            in.put("analysis_downsample", ds);
        }
    }

    static void rasterisePolygonMask(
            ROI roi, int regionX, int regionY, int maskW, int maskH, double downsample, Path outputPng)
            throws IOException {
        BufferedImage mask = new BufferedImage(maskW, maskH, BufferedImage.TYPE_BYTE_GRAY);
        Graphics2D g = mask.createGraphics();
        try {
            // Clear to zero (BYTE_GRAY initialises to zero already, but be explicit).
            g.setComposite(AlphaComposite.Src);
            g.setColor(Color.BLACK);
            g.fillRect(0, 0, maskW, maskH);

            // Full-image coords -> region-local, then down to the read scale.
            // Order matters: scale AFTER translating, or the origin shifts too.
            AffineTransform at = AffineTransform.getScaleInstance(1.0 / downsample, 1.0 / downsample);
            at.translate(-regionX, -regionY);
            g.setTransform(at);

            // Anti-alias OFF for a crisp binary mask (no anti-aliased grey edges).
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_OFF);
            g.setColor(Color.WHITE);
            Shape shape = roi.getShape();
            if (shape != null) {
                g.fill(shape);
            }
        } finally {
            g.dispose();
        }
        javax.imageio.ImageIO.write(mask, "PNG", outputPng.toFile());
    }

    /**
     * Build one rectangular detection per non-empty window described in the given
     * {@code windows.json}. Each detection's ROI is anchored at the window's pixel
     * coordinates (translated by the region offset), and the window's measurements
     * (mean angle, order parameter, valid-pixel count, tortuosity, per-texture
     * props) are attached to the measurement list so they show up in QuPath's
     * measurement table.
     *
     * <p>Mirrors {@code PPMPerpendicularityWorkflow.createWindowDetections} at
     * {@code qupath-extension-ppm/src/main/java/qupath/ext/ppm/analysis/PPMPerpendicularityWorkflow.java:2019-2054},
     * extended to handle the richer fiber-analysis window schema (see
     * {@code fiberlib/io.py} {@code save_windows_json}).
     */
    /**
     * Measurement name for one GLCM property at one distance.
     *
     * @param prop  property name as Python writes it, e.g. "contrast"
     * @param distUm distance in micrometres
     * @return e.g. "Contrast (GLCM, 10.05 um)"
     */
    static String glcmDistanceName(String prop, double distUm) {
        String cap = prop.isEmpty() ? prop : Character.toUpperCase(prop.charAt(0)) + prop.substring(1);
        return String.format(Locale.ROOT, "%s (GLCM, %.2f um)", cap, distUm);
    }

    private static List<PathObject> createWindowDetections(
            Path windowsJsonPath,
            int offsetX,
            int offsetY,
            int annotationIndex,
            String runId,
            String paramsHash,
            double minWindowCoveragePercent,
            double downsample,
            double pixelSizeEffUm) {
        List<PathObject> out = new ArrayList<>();
        try (Reader reader = Files.newBufferedReader(windowsJsonPath)) {
            JsonObject root = new Gson().fromJson(reader, JsonObject.class);
            if (root == null || !root.has("windows")) {
                return out;
            }
            JsonArray windows = root.getAsJsonArray("windows");
            int outlineColor = ColorTools.packRGB(140, 140, 200);
            PathClass windowClass = PathClass.fromString("FiberAnalysis-Window", outlineColor);
            windowClass.setColor(outlineColor);
            int skippedLowCoverage = 0;
            for (JsonElement el : windows) {
                if (!el.isJsonObject()) continue;
                JsonObject w = el.getAsJsonObject();
                // Coverage gate: drop windows whose fiber coverage falls
                // below the user's threshold. Python also marks these as
                // `included: false` and writes NaN metrics, so this is a
                // belt-and-braces check that costs nothing.
                if (w.has("included")
                        && !w.get("included").isJsonNull()
                        && !w.get("included").getAsBoolean()) {
                    skippedLowCoverage++;
                    continue;
                }
                if (minWindowCoveragePercent > 0
                        && w.has("fiber_coverage_percent")
                        && !w.get("fiber_coverage_percent").isJsonNull()) {
                    double cov = w.get("fiber_coverage_percent").getAsDouble();
                    if (cov < minWindowCoveragePercent) {
                        skippedLowCoverage++;
                        continue;
                    }
                }
                // windows.json is in READ-scale pixels; the offset is in full-image
                // pixels. Scale before adding, or every window collapses toward
                // the region origin at anything but downsample 1.
                int wx = (int) Math.round(w.get("x").getAsInt() * downsample) + offsetX;
                int wy = (int) Math.round(w.get("y").getAsInt() * downsample) + offsetY;
                int ww = (int) Math.round(w.get("w").getAsInt() * downsample);
                int wh = (int) Math.round(w.get("h").getAsInt() * downsample);

                ROI rect = ROIs.createRectangleROI(wx, wy, ww, wh, ImagePlane.getDefaultPlane());
                PathObject det = PathObjects.createDetectionObject(rect, windowClass);
                det.getMeasurementList().put("Parent annotation index", annotationIndex);

                // Dropped the "Window " prefix from every measurement name:
                // each detection IS a window, so the prefix was redundant in
                // the QuPath measurement table (Tortuosity, HDM, etc. are
                // the natural column headers for downstream density-map work).
                // Phase 5 reconciled schema: new keys are `n_fiber_px` and
                // `tortuosity_median`. Fall back to the v0.1.0 legacy keys
                // (`n_pixels` / `tortuosity`) so a windows.json written by an
                // older build still loads cleanly.
                addOptionalNumericPreferFirst(det, w, "Fiber pixels", "n_fiber_px", "n_pixels");
                addOptionalNumeric(det, w, "fiber_coverage_percent", "Fiber coverage (%)");
                addOptionalNumeric(det, w, "mean_angle_deg", "Mean angle (deg)");
                addOptionalNumeric(det, w, "order_parameter", "Order parameter");
                addOptionalNumericPreferFirst(det, w, "Tortuosity", "tortuosity_median", "tortuosity");
                addOptionalNumeric(det, w, "n_fibers", "Ridge count");
                addOptionalNumeric(det, w, "hdm", "HDM");
                // Per-window morphometric measurements. Names match the
                // annotation-level scalars where the underlying quantity is
                // the same. Units use um where the user-facing measurement
                // is naturally length-like; the matching _px columns are
                // also written so a downstream pandas analyst can stay in
                // pixel-domain if they want.
                addOptionalNumeric(det, w, "total_length_um", "Skeleton length (um)");
                addOptionalNumeric(det, w, "total_length_px", "Skeleton length (px)");
                addOptionalNumeric(det, w, "branch_points", "Branch points");
                addOptionalNumeric(det, w, "endpoints", "Endpoints");
                addOptionalNumeric(det, w, "mean_curvature_per_um", "Mean curvature (rad/um)");
                addOptionalNumeric(det, w, "mean_curvature_per_px", "Mean curvature (rad/px)");
                addOptionalNumeric(det, w, "fractal_dimension", "Fractal dimension");
                addOptionalNumeric(det, w, "lacunarity_mean", "Lacunarity (mean)");
                addOptionalNumeric(det, w, "gap_mean_um", "Mean gap width (um)");
                addOptionalNumeric(det, w, "gap_mean_px", "Mean gap width (px)");
                addOptionalNumeric(det, w, "gap_max_um", "Max gap width (um)");
                addOptionalNumeric(det, w, "gap_max_px", "Max gap width (px)");
                // Per-box lacunarity columns -- key shape "lacunarity_box_<N>".
                // Number of columns matches the user's configured box-size list,
                // so we discover them dynamically rather than hard-coding.
                for (Map.Entry<String, JsonElement> le : w.entrySet()) {
                    if (!le.getKey().startsWith("lacunarity_box_")) continue;
                    JsonElement lv = le.getValue();
                    if (lv == null || lv.isJsonNull() || !lv.isJsonPrimitive()) continue;
                    if (!lv.getAsJsonPrimitive().isNumber()) continue;
                    String num = le.getKey().substring("lacunarity_box_".length());
                    det.getMeasurementList().put("Lacunarity (box " + num + ")", lv.getAsDouble());
                }

                if (w.has("texture") && w.get("texture").isJsonObject()) {
                    JsonObject tex = w.getAsJsonObject("texture");
                    for (Map.Entry<String, JsonElement> e : tex.entrySet()) {
                        // Capitalised GLCM property name -- "Contrast (GLCM)",
                        // "Correlation (GLCM)", etc. Suffix disambiguates if
                        // future families (e.g. LBP) also produce a "Contrast".
                        String prop = e.getKey();
                        String capitalised =
                                prop.isEmpty() ? prop : Character.toUpperCase(prop.charAt(0)) + prop.substring(1);
                        String key = capitalised + " (GLCM)";
                        JsonElement v = e.getValue();
                        if (v != null
                                && !v.isJsonNull()
                                && v.isJsonPrimitive()
                                && v.getAsJsonPrimitive().isNumber()) {
                            det.getMeasurementList().put(key, v.getAsDouble());
                        }
                    }
                }
                // One value per GLCM distance, next to the average above; only
                // written when more than one distance was asked for.
                if (w.has("texture_by_distance") && w.get("texture_by_distance").isJsonObject()) {
                    for (Map.Entry<String, JsonElement> de :
                            w.getAsJsonObject("texture_by_distance").entrySet()) {
                        if (!de.getValue().isJsonObject()) continue;
                        double dUm;
                        try {
                            dUm = Integer.parseInt(de.getKey()) * pixelSizeEffUm;
                        } catch (NumberFormatException ex) {
                            continue;
                        }
                        for (Map.Entry<String, JsonElement> e :
                                de.getValue().getAsJsonObject().entrySet()) {
                            JsonElement v = e.getValue();
                            if (v == null || v.isJsonNull() || !v.isJsonPrimitive()) continue;
                            if (!v.getAsJsonPrimitive().isNumber()) continue;
                            det.getMeasurementList().put(glcmDistanceName(e.getKey(), dUm), v.getAsDouble());
                        }
                    }
                }

                // PI M3 fix: stamp every per-window detection with the run-id
                // (UUID from the Python script's output) and a parameter
                // fingerprint, so a measurement table that mixes runs can be
                // filtered post-hoc. Run-id goes through `putString` so it
                // appears as a categorical column, params-hash as a numeric
                // would be misleading (use string semantics; see
                // measurement-list contract).
                //
                // QuPath's MeasurementList API is numeric-only. We attach the
                // identifiers as string-keyed metadata on the PathObject so
                // they survive GeoJSON round-trips, and additionally store a
                // numeric hash-prefix on the measurement list for table-side
                // filtering by hash equality.
                if (runId != null && !runId.isEmpty()) {
                    det.getMetadata().put("fiber_analysis.run_id", runId);
                }
                if (paramsHash != null && !paramsHash.isEmpty()) {
                    det.getMetadata().put("fiber_analysis.params_hash", paramsHash);
                    // Numeric companion: prefix as long for measurement-table
                    // filtering. 12 hex chars = 48 bits, fits comfortably in
                    // a double's 53-bit mantissa.
                    try {
                        long asLong = Long.parseLong(paramsHash.substring(0, Math.min(12, paramsHash.length())), 16);
                        det.getMeasurementList().put("FiberAnalysis params hash (num)", (double) asLong);
                    } catch (NumberFormatException ignore) {
                        // Hash should always be hex; skip if it ever is not.
                    }
                }
                out.add(det);
            }
            if (skippedLowCoverage > 0) {
                logger.info(
                        "createWindowDetections: skipped {} windows below {}% coverage",
                        skippedLowCoverage, minWindowCoveragePercent);
            }
        } catch (Exception ex) {
            logger.warn("Failed to parse windows.json {}: {}", windowsJsonPath, ex.getMessage());
        }
        return out;
    }

    private static void addOptionalNumeric(PathObject det, JsonObject w, String jsonKey, String measurementName) {
        if (!w.has(jsonKey)) return;
        JsonElement v = w.get(jsonKey);
        if (v == null || v.isJsonNull() || !v.isJsonPrimitive()) return;
        if (!v.getAsJsonPrimitive().isNumber()) return;
        det.getMeasurementList().put(measurementName, v.getAsDouble());
    }

    /**
     * Variant of {@link #addOptionalNumeric} that tries multiple JSON keys in
     * priority order. First-found-wins. Used for the schema-rename fallback
     * (e.g. {@code n_fiber_px} preferred; {@code n_pixels} accepted for
     * back-compat with v0.1.0 windows.json).
     */
    private static void addOptionalNumericPreferFirst(
            PathObject det, JsonObject w, String measurementName, String... jsonKeys) {
        for (String key : jsonKeys) {
            if (!w.has(key)) continue;
            JsonElement v = w.get(key);
            if (v == null || v.isJsonNull() || !v.isJsonPrimitive()) continue;
            if (!v.getAsJsonPrimitive().isNumber()) continue;
            det.getMeasurementList().put(measurementName, v.getAsDouble());
            return;
        }
    }

    // ===================== Progress UI =====================

    /**
     * Small two-bar progress dialog. Stand-in for QPSC's
     * {@code DualProgressDialog} which is intentionally not available here.
     */
    private static final class ProgressUi {
        // Headless mode (JavaFX toolkit not started -- e.g. `QuPath script`)
        // logs progress instead of building a Stage. Eager Control field
        // initializers are gated for the same reason: instantiating
        // `new Label(...)` would trip Control.<clinit> with ISE.
        private final boolean headless;
        private Stage stage;
        private Label mainLabel;
        private ProgressBar mainBar;
        private Label subLabel;
        private ProgressBar subBar;
        private Label etaLabel;
        // Set on the FX thread by the Cancel button, polled by the worker.
        private final java.util.concurrent.atomic.AtomicBoolean cancelled =
                new java.util.concurrent.atomic.AtomicBoolean(false);

        ProgressUi(Window owner, int totalAnnotations) {
            this.headless = !HeadlessFx.isReady();
            if (headless) {
                logger.info("Fiber Analysis (headless mode -- progress logged below).");
                return;
            }
            // A Stage can only be built on the FX thread; a batch calls in from its own.
            if (javafx.application.Platform.isFxApplicationThread()) {
                build(owner);
            } else {
                java.util.concurrent.FutureTask<Void> task = new java.util.concurrent.FutureTask<>(() -> {
                    build(owner);
                    return null;
                });
                javafx.application.Platform.runLater(task);
                try {
                    task.get();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while opening the progress window", e);
                } catch (java.util.concurrent.ExecutionException e) {
                    throw new IllegalStateException("Could not open the progress window", e.getCause());
                }
            }
        }

        private void build(Window owner) {
            this.mainLabel = new Label("Starting...");
            this.mainBar = new ProgressBar(0);
            this.subLabel = new Label("");
            this.subBar = new ProgressBar();
            this.etaLabel = new Label("");
            etaLabel.setStyle("-fx-font-size: 11px; -fx-text-fill: #555;");

            this.stage = new Stage();
            stage.setTitle("Fiber Analysis - Progress");
            stage.initModality(Modality.NONE);
            if (owner != null) {
                stage.initOwner(owner);
            }
            stage.setResizable(false);

            mainBar.setPrefWidth(420);
            subBar.setPrefWidth(420);
            subBar.setProgress(-1); // indeterminate by default

            Button cancelBtn = new Button("Cancel");
            cancelBtn.setOnAction(e -> {
                cancelled.set(true);
                cancelBtn.setDisable(true);
                mainLabel.setText("Cancelling after the current step...");
            });
            HBox cancelRow = new HBox(cancelBtn);
            cancelRow.setAlignment(Pos.CENTER_RIGHT);

            VBox root = new VBox(8, mainLabel, mainBar, subLabel, subBar, etaLabel, cancelRow);
            root.setPadding(new Insets(12));
            stage.setScene(new Scene(root));
            // Closing the window is a cancel, not a detach -- otherwise the run
            // keeps going with no way left to stop it.
            stage.setOnCloseRequest(e -> cancelled.set(true));
        }

        /** True once the user asked to stop; workers poll this between units. */
        boolean isCancelled() {
            return cancelled.get();
        }

        /**
         * Shows unit counts and time left under the sub-bar, and makes the
         * sub-bar determinate so a long single annotation stops looking hung.
         *
         * @param est   estimator driving the numbers
         * @param units plural noun for the unit, e.g. "tiles"
         */
        void setEstimate(ProgressEstimator est, String units) {
            String text = est.statusText(units);
            double frac = est.fraction();
            if (headless) {
                logger.info("  {}", text);
                return;
            }
            HeadlessFx.runLater(() -> {
                etaLabel.setText(text);
                subBar.setProgress(frac);
            });
        }

        void show() {
            if (headless) return;
            stage.show();
        }

        void close() {
            if (headless) return;
            stage.close();
        }

        void setMain(String message, int done, int total) {
            if (headless) {
                if (total > 0) logger.info("[{}/{}] {}", done, total, message);
                else logger.info("{}", message);
                return;
            }
            HeadlessFx.runLater(() -> {
                mainLabel.setText(message);
                if (total > 0) {
                    mainBar.setProgress((double) done / (double) total);
                } else {
                    mainBar.setProgress(-1);
                }
            });
        }

        void setSub(String message) {
            if (headless) {
                if (message != null && !message.isBlank()) logger.info("  {}", message);
                return;
            }
            HeadlessFx.runLater(() -> {
                subLabel.setText(message != null ? message : "");
                subBar.setProgress(-1);
            });
        }
    }
}
