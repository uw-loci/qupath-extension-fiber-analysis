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
import com.google.gson.JsonObject;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.Separator;
import javafx.scene.control.TextField;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import javafx.stage.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import qupath.ext.fiberanalysis.preferences.FiberAnalysisPreferences;
import qupath.ext.fiberanalysis.service.ApposeFiberService;
import qupath.ext.fiberanalysis.ui.SetupEnvironmentDialog;
import qupath.fx.dialogs.Dialogs;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.ImageData;
import qupath.lib.objects.PathObject;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;

/**
 * Project-wide batch runner for the fiber-analysis extension.
 *
 * <p>The dialog lets the user (1) load a {@code params.json} produced by a
 * single-image run, (2) filter project images by name, (3) check the entries
 * to run, and (4) iterate -- for each selected entry the workflow reads the
 * stored {@link ImageData}, resolves the annotation set with the same Search
 * Area logic the single-image dialog uses, and dispatches a
 * {@link FiberAnalysisWorkflow#runForAnnotations} call.
 *
 * <p>This is the "apply across a selection of images within a project"
 * convenience requested in v0.2. Pattern reference: QuIET's
 * {@code ImageSelectionPane} (name filter + checkbox list) and PPM's
 * {@code PPMBatchAnalysisWorkflow} (per-entry read/save loop).
 */
public final class FiberAnalysisBatchDialog {

    private static final Logger logger = LoggerFactory.getLogger(FiberAnalysisBatchDialog.class);

    private final QuPathGUI gui;
    private final FiberAnalysisPanel resultPanel;
    private FiberAnalysisParams loadedParams; // null until user loads a params.json
    private Label paramsStatusLabel;
    private Label rangeWarning;
    private Label searchAreaNote;

    private TextField nameFilterField;
    private TextField classFilterField;
    private ListView<EntryRow> imageList;
    private ObservableList<EntryRow> allRows;
    private Label countLabel;

    public FiberAnalysisBatchDialog(QuPathGUI gui, FiberAnalysisPanel panel) {
        this.gui = gui;
        this.resultPanel = panel;
    }

    public void show() {
        Stage dialog = new Stage();
        dialog.setTitle("Fiber Analysis -- Batch (research use only)");
        if (gui != null && gui.getStage() != null) {
            dialog.initOwner(gui.getStage());
        }

        Project<BufferedImage> project = getProject();
        if (project == null) {
            UserMessage.error(
                    "Fiber Analysis Batch", "A QuPath project must be open. Open or create a project and try again.");
            return;
        }

        VBox root = new VBox(10);
        root.setPadding(new Insets(12));

        Label header = new Label("Apply a saved params.json across multiple project images. The Search area"
                + " and class filter saved in params.json (or overridden below) drive which"
                + " annotations are analyzed per image. A batch has no viewer selection, so a saved"
                + " Search area of 'Selected annotations' analyzes every annotation on each image.");
        header.setWrapText(true);
        header.setMinHeight(Region.USE_PREF_SIZE);
        header.setStyle("-fx-font-size: 11px; -fx-text-fill: #555;");
        root.getChildren().add(header);

        // Project calibration banner: put this at the TOP so it's the first
        // thing users see -- per-region Otsu is the default but is NOT
        // comparable across images, and that fact is easy to miss without a
        // prominent banner. The button opens a dedicated calibration dialog
        // with full explanation + image-type guidance (DAB / chromogenic
        // warnings).
        root.getChildren().add(buildCalibrationBanner());
        root.getChildren().add(new Separator());

        root.getChildren().add(buildParamsLoaderRow(dialog));
        searchAreaNote = new Label();
        searchAreaNote.setWrapText(true);
        searchAreaNote.setMinHeight(Region.USE_PREF_SIZE);
        searchAreaNote.setStyle("-fx-font-size: 11px; -fx-font-weight: bold;");
        searchAreaNote.setVisible(false);
        searchAreaNote.managedProperty().bind(searchAreaNote.visibleProperty());
        root.getChildren().add(searchAreaNote);
        rangeWarning = buildRangeWarning();
        root.getChildren().add(rangeWarning);
        root.getChildren().add(new Separator());

        Label filterHdr = new Label("Filter project images");
        filterHdr.setStyle("-fx-font-weight: bold;");
        root.getChildren().add(filterHdr);
        root.getChildren().add(buildFilterRow());

        countLabel = new Label("");
        countLabel.setStyle("-fx-font-size: 11px; -fx-text-fill: #555;");
        root.getChildren().add(countLabel);

        imageList = new ListView<>();
        imageList.setPrefHeight(280);
        imageList.setCellFactory(lv -> new EntryRowCell());
        VBox.setVgrow(imageList, Priority.ALWAYS);
        allRows = FXCollections.observableArrayList();
        for (ProjectImageEntry<BufferedImage> entry : project.getImageList()) {
            allRows.add(new EntryRow(entry));
        }
        refreshList();
        root.getChildren().add(imageList);

        HBox selectButtons = new HBox(
                8,
                buildButton("Select all", () -> setAllChecked(true)),
                buildButton("Select none", () -> setAllChecked(false)));
        root.getChildren().add(selectButtons);

        root.getChildren().add(new Separator());

        Button cancelBtn = new Button("Cancel");
        cancelBtn.setCancelButton(true);
        cancelBtn.setOnAction(e -> dialog.close());

        Button runBtn = new Button("Run on selected images");
        runBtn.setDefaultButton(true);
        runBtn.setTooltip(new Tooltip(
                "Read each selected image, resolve annotations using the loaded Search area + class filter,\n"
                        + "then dispatch the fiber-analysis workflow. Each image runs sequentially so the\n"
                        + "Appose pixi env is reused."));
        runBtn.setOnAction(e -> {
            List<ProjectImageEntry<BufferedImage>> chosen = checkedEntries();
            if (chosen.isEmpty()) {
                Dialogs.showWarningNotification("Fiber Analysis Batch", "No images selected.");
                return;
            }
            if (loadedParams == null) {
                UserMessage.error(
                        "Fiber Analysis Batch",
                        "Load a params.json first (Browse...). Every run of 'Run analysis...' writes one"
                                + " in its output folder.");
                return;
            }
            FiberAnalysisParams paramsForRun = mergeOverrides(loadedParams);
            if (chosen.size() > 1
                    && "existing".equalsIgnoreCase(paramsForRun.segSource())
                    && ExistingMask.FILE.equals(paramsForRun.maskSource())) {
                UserMessage.error(
                        "Fiber Analysis Batch",
                        "These settings read the fiber mask from one file, which belongs to one image."
                                + " Select a single image, or use a pixel classifier or an object class as the"
                                + " mask source.");
                return;
            }
            if (!SetupEnvironmentDialog.confirmFirstBuild(dialog, "Set up and run")) {
                return;
            }
            dialog.close();
            runBatch(paramsForRun, chosen);
        });

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox footer = new HBox(8, spacer, cancelBtn, runBtn);
        footer.setAlignment(Pos.CENTER_RIGHT);
        root.getChildren().add(footer);

        Scene scene = new Scene(root, 640, 640);
        dialog.setScene(scene);
        dialog.setMinWidth(520);
        dialog.setMinHeight(420);
        dialog.show();
    }

    /** @return the red warning for an automatic gray range, hidden until the loaded params use one */
    public static Label buildRangeWarning() {
        Label warning = new Label(GlcmRange.MULTI_IMAGE_WARNING);
        warning.setWrapText(true);
        warning.setMaxWidth(Double.MAX_VALUE);
        warning.setMinHeight(javafx.scene.layout.Region.USE_PREF_SIZE);
        // White on a red fill, so it reads the same in light and dark themes.
        warning.setStyle("-fx-background-color: #b3261e; -fx-text-fill: white; -fx-font-weight: bold;"
                + " -fx-padding: 8; -fx-background-radius: 4;");
        warning.setVisible(false);
        warning.managedProperty().bind(warning.visibleProperty());
        return warning;
    }

    private javafx.scene.layout.VBox buildCalibrationBanner() {
        javafx.scene.layout.VBox box = new javafx.scene.layout.VBox(6);
        box.setStyle("-fx-background-color: #fff5d6; -fx-border-color: #d4a82a; -fx-border-radius: 4;"
                + " -fx-background-radius: 4; -fx-padding: 8;");
        Label title = new Label("Calibrate threshold across this project (recommended)");
        title.setStyle("-fx-font-weight: bold;");
        Label body = new Label("With Otsu or Triangle, a batch fits one threshold for every annotation on every"
                + " selected image, so this batch is comparable within itself. Another batch, on"
                + " other images, fits its own. Calibrate once to save a project-wide threshold"
                + " that every run and density map can reuse, so results from different runs"
                + " compare.");
        body.setWrapText(true);
        body.setMinHeight(Region.USE_PREF_SIZE);
        body.setStyle("-fx-font-size: 11px;");

        Button calBtn = new Button("Calibrate threshold...");
        calBtn.setTooltip(new javafx.scene.control.Tooltip(
                "Open the calibration dialog: explanation, image-type guidance (including DAB /"
                        + " brightfield warnings), settings, and a Run calibration button."));
        calBtn.setOnAction(e -> {
            if (loadedParams == null) {
                UserMessage.error(
                        "Fiber Analysis Batch",
                        "Load the params.json the batch will run with first (Browse...). The calibration"
                                + " fits the zone, downsample and filter settings in it.");
                return;
            }
            new FiberCalibrationDialog(gui, mergeOverrides(loadedParams)).show();
        });
        javafx.scene.layout.HBox btnRow = new javafx.scene.layout.HBox(calBtn);
        btnRow.setAlignment(javafx.geometry.Pos.CENTER_LEFT);

        box.getChildren().addAll(title, body, btnRow);
        return box;
    }

    private HBox buildParamsLoaderRow(Stage owner) {
        Label l = new Label("Params:");
        paramsStatusLabel = new Label("(none loaded -- click Browse...)");
        paramsStatusLabel.setStyle("-fx-font-size: 11px; -fx-text-fill: #555;");
        Button browse = new Button("Browse...");
        browse.setMinWidth(Region.USE_PREF_SIZE);
        browse.setOnAction(e -> {
            FileChooser chooser = new FileChooser();
            chooser.setTitle("Select fiber-analysis params.json");
            chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("JSON params", "*.json"));
            // Suggest the project's fiber-analysis folder as the initial dir.
            Project<BufferedImage> project = getProject();
            if (project != null && project.getPath() != null) {
                Path projDir = project.getPath().getParent();
                if (projDir != null) {
                    Path fa = projDir.resolve("fiber-analysis");
                    if (Files.isDirectory(fa)) {
                        chooser.setInitialDirectory(fa.toFile());
                    }
                }
            }
            File f = chooser.showOpenDialog(owner);
            if (f != null) {
                try {
                    loadedParams = loadParamsFromJson(f.toPath());
                    paramsStatusLabel.setText(f.getName() + "  (loaded)");
                    paramsStatusLabel.setStyle("-fx-font-size: 11px; -fx-text-fill: #060;");
                    rangeWarning.setVisible(GlcmRange.isAuto(loadedParams.glcmRangeMethod()));
                    refreshSearchAreaNote();
                } catch (Exception ex) {
                    logger.warn("Could not load params from {}", f, ex);
                    paramsStatusLabel.setText("Load failed: " + ex.getMessage());
                    paramsStatusLabel.setStyle("-fx-font-size: 11px; -fx-text-fill: #c33;");
                }
            }
        });
        HBox row = new HBox(8, l, browse, paramsStatusLabel);
        row.setAlignment(Pos.CENTER_LEFT);
        return row;
    }

    private HBox buildFilterRow() {
        nameFilterField = new TextField();
        nameFilterField.setPromptText("Image name contains (case-insensitive)");
        nameFilterField.setTooltip(new Tooltip("Filter project images by substring match on image name."));
        nameFilterField.textProperty().addListener((o, a, b) -> refreshList());

        classFilterField = new TextField();
        classFilterField.setPromptText("Override class filter (optional, comma-separated)");
        classFilterField.setTooltip(
                new Tooltip("If non-empty, overrides the class filter from the loaded params.json for this batch run."
                        + " Format: 'Tumor, Stroma' (case-sensitive)."));
        classFilterField.textProperty().addListener((o, a, b) -> refreshSearchAreaNote());

        Label nameLbl = new Label("Name:");
        Label classLbl = new Label("Class override:");
        HBox row = new HBox(6, nameLbl, nameFilterField, classLbl, classFilterField);
        HBox.setHgrow(nameFilterField, Priority.ALWAYS);
        HBox.setHgrow(classFilterField, Priority.ALWAYS);
        row.setAlignment(Pos.CENTER_LEFT);
        return row;
    }

    private void refreshSearchAreaNote() {
        if (searchAreaNote == null) return;
        String note = loadedParams == null ? null : searchAreaNote(mergeOverrides(loadedParams));
        searchAreaNote.setText(note == null ? "" : note);
        searchAreaNote.setVisible(note != null);
    }

    /**
     * @param params the settings the batch will run with
     * @return what a batch analyzes when they say "Selected annotations", or null otherwise
     */
    static String searchAreaNote(FiberAnalysisParams params) {
        String mode = params.searchArea() == null ? "selected" : params.searchArea();
        if (!"selected".equals(mode)) return null;
        return "This params.json was saved with Search area 'Selected annotations'. A batch has no"
                + " selection, so it analyzes every annotation on each image. To analyze some of them,"
                + " enter their class in Class override.";
    }

    private void refreshList() {
        String needle = nameFilterField == null || nameFilterField.getText() == null
                ? ""
                : nameFilterField.getText().toLowerCase(Locale.ROOT).trim();
        ObservableList<EntryRow> filtered = FXCollections.observableArrayList();
        for (EntryRow row : allRows) {
            if (needle.isEmpty()
                    || row.entry.getImageName().toLowerCase(Locale.ROOT).contains(needle)) {
                filtered.add(row);
            }
        }
        imageList.setItems(filtered);
        if (countLabel != null) {
            int checked = (int) filtered.stream().filter(r -> r.checked.get()).count();
            countLabel.setText(filtered.size() + " image(s) shown, " + checked + " checked");
        }
    }

    private void setAllChecked(boolean v) {
        for (EntryRow r : imageList.getItems()) {
            r.checked.set(v);
        }
        refreshList();
    }

    private List<ProjectImageEntry<BufferedImage>> checkedEntries() {
        List<ProjectImageEntry<BufferedImage>> out = new ArrayList<>();
        for (EntryRow r : allRows) {
            if (r.checked.get()) out.add(r.entry);
        }
        return out;
    }

    private FiberAnalysisParams mergeOverrides(FiberAnalysisParams base) {
        String override = classFilterField == null ? "" : classFilterField.getText();
        if (override == null || override.isBlank()) {
            return base;
        }
        // Force search area to "class" when an explicit override is supplied --
        // otherwise the override would be silently ignored if the loaded params
        // had searchArea="selected" or "all".
        return new FiberAnalysisParams(
                "class",
                override,
                base.borderZoneUm(),
                base.zoneMode(),
                base.useImagePixelSize(),
                base.pixelSizeOverrideUm(),
                base.analysisDownsample(),
                base.segSource(),
                base.internalChannel(),
                base.thresholdMethod(),
                base.manualThreshold(),
                base.manualResponseThreshold(),
                base.ridgeFilter(),
                base.sigmaMinUm(),
                base.sigmaMaxUm(),
                base.sigmaStepUm(),
                base.minFiberAreaUm2(),
                base.projectCalibrationName(),
                base.invertIntensity(),
                base.rollingBallRadiusUm(),
                base.ignoreAboveGray(),
                base.maskSource(),
                base.classifierName(),
                base.objectClass(),
                base.maskFile(),
                base.windowEnabled(),
                base.windowSizeUm(),
                base.windowOverlapPercent(),
                base.windowObjects(),
                base.minWindowCoveragePercent(),
                base.straightnessEnabled(),
                base.tortuosityOn(),
                base.radonOn(),
                base.minBranchUm(),
                base.morphEnabled(),
                base.branchpoints(),
                base.endpoints(),
                base.length(),
                base.curvature(),
                base.hdm(),
                base.lacunarity(),
                base.fractal(),
                base.gapAnalysis(),
                base.lacBoxSizesUm(),
                base.fractalBoxSizesUm(),
                base.textureEnabled(),
                base.quantLevels(),
                base.glcmDistancesUm(),
                base.contrast(),
                base.correlation(),
                base.energy(),
                base.homogeneity(),
                base.entropy(),
                base.dissimilarity(),
                base.outputDir(),
                base.fiberMaskOverlay(),
                base.straightnessHeatmap(),
                base.glcmHeatmap(),
                base.morphSummary(),
                base.jsonSidecar(),
                base.emitNpz(),
                base.collagenObjects(),
                base.glcmPerDistance(),
                base.glcmGrayMin(),
                base.glcmGrayMax(),
                base.glcmRangeMethod());
    }

    private void runBatch(FiberAnalysisParams params, List<ProjectImageEntry<BufferedImage>> entries) {
        javafx.stage.Window owner = gui == null ? null : gui.getStage();
        runBatch(
                gui,
                resultPanel,
                params,
                entries,
                (check, ownNote) -> PixelSizePrompt.ask(owner, "Fiber Analysis Batch", check, true, ownNote));
    }

    /**
     * Runs one parameter set over several images, one after another, with one threshold and, when the
     * images' pixel sizes differ, the user's choice of a common analysed pixel size.
     *
     * @param gui      the QuPath window, or null
     * @param panel    results panel, or null
     * @param params   the run's parameters
     * @param entries  the images
     * @param chooser  asked when the pixel sizes differ: the check and what "own size" would also
     *                 change (or null); returns the choice
     * @return the batch thread
     */
    public static Thread runBatch(
            QuPathGUI gui,
            FiberAnalysisPanel panel,
            FiberAnalysisParams params,
            List<ProjectImageEntry<BufferedImage>> entries,
            java.util.function.BiFunction<PixelSizeCheck, String, PixelSizePrompt.Choice> chooser) {
        Runnable tWork = () -> {
            int ok = 0;
            int skipped = 0;
            int failed = 0;
            String batchStamp = java.time.LocalDateTime.now()
                    .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));

            // Pixel sizes first: they decide each image's downsample, and so
            // the regions the threshold is pooled over.
            java.util.Map<ProjectImageEntry<BufferedImage>, Double> ownPx = new java.util.HashMap<>();
            List<PixelSizeCheck.Image> scales = scanPixelSizes(gui, params, entries, ownPx);
            PixelSizeCheck check = PixelSizeCheck.of(scales, params.analysisDownsample());
            String refusal = missingPixelSizeRefusal(params, check);
            if (refusal != null) {
                logger.error("Batch not run: {}", refusal);
                HeadlessFx.runLater(() -> Dialogs.showErrorMessage("Fiber Analysis Batch - Error", refusal));
                return;
            }
            FiberAnalysisParams runParams = params;
            AnalysisChecks.Collector checks = new AnalysisChecks.Collector(
                    qupath.ext.fiberanalysis.preferences.FiberAnalysisPreferences.runCheckSettings());
            List<String> notes = new ArrayList<>();
            String areaNote = searchAreaNote(params);
            if (areaNote != null) notes.add(areaNote);
            boolean common = false;
            if (check.mixed()) {
                String textureProblem = params.textureEnabled()
                        ? PixelSizeCheck.offsetProblem(
                                params.glcmDistancesUm(), check.analysedPixelSizes(false), "GLCM distances")
                        : null;
                String ownNote = textureProblem == null
                        ? null
                        : "Each at its own size leaves texture out: " + textureProblem
                                + " Texture measured at different pixel offsets is not comparable.";
                PixelSizePrompt.Choice choice = chooser.apply(check, ownNote);
                logger.info("Batch: images have different pixel sizes; chose {}\n{}", choice, check.describe());
                if (choice == PixelSizePrompt.Choice.CANCEL) {
                    HeadlessFx.runLater(() -> Dialogs.showInfoNotification(
                            "Fiber Analysis Batch", "Batch canceled: the images have different pixel sizes."));
                    return;
                }
                common = choice == PixelSizePrompt.Choice.COMMON;
                if (!common) {
                    notes.add("The images of batch " + batchStamp + " were analyzed at their own pixel sizes,"
                            + " so their results are not comparable across sizes:\n" + check.describe());
                    if (textureProblem != null) {
                        runParams = params.withTextureEnabled(false);
                        notes.add("Texture was left out: " + textureProblem
                                + " Texture measured at different pixel offsets is not comparable.");
                    }
                }
            }
            final boolean commonF = common;
            final FiberAnalysisParams baseF = runParams;
            java.util.function.Function<ProjectImageEntry<BufferedImage>, FiberAnalysisParams> paramsFor = e -> commonF
                    ? baseF.withAnalysisDownsample(check.downsampleFor(ownPx.getOrDefault(e, Double.NaN)))
                    : baseF;

            // Otsu / triangle: one cut for every annotation on every image.
            Double batchThreshold = null;
            String batchThresholdSource = null;
            if (FiberAnalysisWorkflow.poolsThreshold(runParams)) {
                try (OpenedImages opened = new OpenedImages()) {
                    ApposeFiberService.getInstance().initialize(msg -> {});
                    List<PooledThreshold.ZoneRegion> regions = new ArrayList<>();
                    int nAnn = 0;
                    for (ProjectImageEntry<BufferedImage> entry : entries) {
                        ImageData<BufferedImage> data = opened.openOrRead(gui, entry);
                        List<PathObject> anns = resolveAnnotations(runParams, data);
                        nAnn += anns.size();
                        regions.addAll(FiberAnalysisWorkflow.zoneRegions(paramsFor.apply(entry), data, anns));
                    }
                    if (!regions.isEmpty()) {
                        Path work = Files.createTempDirectory("fiber-batch-threshold");
                        PooledThreshold.Result pooled =
                                FiberAnalysisWorkflow.poolForRun(runParams, regions, work, null);
                        batchThreshold = pooled.thresholdNorm();
                        FiberAnalysisWorkflow.reportBrightOutliers(pooled, "Fiber Analysis Batch", checks);
                        batchThresholdSource =
                                FiberAnalysisWorkflow.describeRunThreshold(pooled, nAnn) + ", batch " + batchStamp;
                        logger.info(
                                "Batch: every image cuts at {} ({})",
                                String.format(java.util.Locale.ROOT, "%.5f", batchThreshold),
                                batchThresholdSource);
                    }
                } catch (Exception ex) {
                    logger.error("Batch: could not fit one threshold for the run", ex);
                    String msg = ex.getMessage();
                    HeadlessFx.runLater(() -> Dialogs.showErrorMessage(
                            "Fiber Analysis Batch",
                            "Could not fit one threshold for the batch: " + msg
                                    + "\nChoose Manual or a project calibration to run without it."));
                    return;
                }
            }

            GlcmRange.Fit fittedRange = null;
            if (GlcmRange.isAuto(runParams.glcmRangeMethod())) {
                logger.warn("{}", GlcmRange.MULTI_IMAGE_WARNING);
                notes.add(GlcmRange.MULTI_IMAGE_WARNING);
                try (OpenedImages opened = new OpenedImages()) {
                    ApposeFiberService.getInstance().initialize(msg -> {});
                    List<PooledThreshold.ZoneRegion> regions = new ArrayList<>();
                    for (ProjectImageEntry<BufferedImage> entry : entries) {
                        ImageData<BufferedImage> data = opened.openOrRead(gui, entry);
                        regions.addAll(FiberAnalysisWorkflow.zoneRegions(
                                paramsFor.apply(entry), data, resolveAnnotations(runParams, data)));
                    }
                    Double cut = batchThreshold;
                    if (cut == null && "Project Otsu (calibrated)".equals(runParams.thresholdMethod())) {
                        cut = FiberAnalysisWorkflow.loadCalibratedThreshold(runParams.projectCalibrationName());
                    }
                    Path work = Files.createTempDirectory("fiber-batch-glcm-range");
                    fittedRange = GlcmRange.fit(runParams, regions, cut, work, null);
                    logger.info("Batch: {}", fittedRange.source());
                } catch (Exception ex) {
                    logger.error("Batch: could not fit a GLCM gray range", ex);
                    String msg = ex.getMessage();
                    HeadlessFx.runLater(() -> Dialogs.showErrorMessage(
                            "Fiber Analysis Batch",
                            "Could not fit a gray range for the batch: " + msg
                                    + "\nSet the range by hand to run without it."));
                    return;
                }
            }
            final GlcmRange.Fit batchRange = fittedRange;
            List<ProjectImageEntry<BufferedImage>> ran = new ArrayList<>();
            // G8: the pixel size each image is analyzed at.
            java.util.Map<String, Double> analysedPx = new java.util.LinkedHashMap<>();
            java.util.Map<String, String> runSettings = new java.util.LinkedHashMap<>();
            for (ProjectImageEntry<BufferedImage> entry : entries) {
                FiberAnalysisParams ep = paramsFor.apply(entry);
                analysedPx.put(
                        entry.getImageName(),
                        ownPx.getOrDefault(entry, Double.NaN) * Math.max(1.0, ep.analysisDownsample()));
                runSettings.put(
                        entry.getImageName(), FiberAnalysisWorkflow.computeParamsHash(ep.withAnalysisDownsample(1.0)));
            }
            var mixed =
                    qupath.ext.fiberanalysis.checks.RunChecks.mixedBatch(analysedPx, runSettings, checks.settings());
            logger.info("Batch check {}: {} {}", mixed.guard().code(), mixed.status(), mixed.note());
            checks.addShared(mixed);
            // G3 for a cut fitted on the batch: its first image is the reference.
            qupath.ext.fiberanalysis.checks.RunChecks.ImageKind firstKind = null;
            String firstName = null;
            for (int i = 0; i < entries.size(); i++) {
                ProjectImageEntry<BufferedImage> entry = entries.get(i);
                String name = entry.getImageName();
                logger.info("Batch [{}/{}]: {}", i + 1, entries.size(), name);
                try (OpenedImages opened = new OpenedImages()) {
                    ImageData<BufferedImage> data = opened.openOrRead(gui, entry);
                    List<PathObject> annotations = resolveAnnotations(runParams, data);
                    if (annotations.isEmpty()) {
                        logger.info("Skipping '{}': no matching annotations", name);
                        skipped++;
                        continue;
                    }
                    FiberAnalysisParams imageParams = paramsFor.apply(entry);
                    if (firstKind == null) {
                        firstKind = AnalysisChecks.kindOf(data, runParams.internalChannel());
                        firstName = name;
                    }
                    List<String> imageNotes = new ArrayList<>(notes);
                    if (commonF) {
                        imageNotes.add(String.format(
                                java.util.Locale.ROOT,
                                "Analyzed at the common pixel size %s um/px of batch %s: analysis downsample"
                                        + " %s on this image (its own pixel size %s um/px), so it compares"
                                        + " with the batch's other images.",
                                PixelSizeCheck.um(check.commonPixelUm()),
                                batchStamp,
                                PixelSizeCheck.um(imageParams.analysisDownsample()),
                                PixelSizeCheck.um(ownPx.getOrDefault(entry, Double.NaN))));
                    }
                    // Block on this image's run before advancing -- runForAnnotations
                    // returns the worker Thread so the batch can join it instead of
                    // racing the next image's readImageData against the previous
                    // image's Appose call.
                    FiberAnalysisWorkflow workflow = new FiberAnalysisWorkflow(panel)
                            .withoutProjectThresholdCheck()
                            .withRunNotes(imageNotes)
                            .withChecks(checks);
                    if (batchThreshold != null) workflow.withThresholdImage(firstKind, firstName);
                    if (batchThreshold != null) workflow.withRunThreshold(batchThreshold, batchThresholdSource);
                    if (batchRange != null) workflow.withRunGlcmRange(batchRange);
                    Thread worker = workflow.runForAnnotations(imageParams, annotations, data, gui);
                    if (worker != null) {
                        worker.join();
                    }
                    // The run added its detections to this ImageData; keep them.
                    entry.saveImageData(data);
                    ok++;
                    ran.add(entry);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    failed++;
                    logger.warn("Batch interrupted at '{}'", name);
                    break;
                } catch (IOException ioe) {
                    failed++;
                    logger.error("Batch entry '{}' failed to read: {}", name, ioe.getMessage());
                } catch (Exception ex) {
                    failed++;
                    logger.error("Batch entry '{}' failed", name, ex);
                }
            }
            // One comparison for the whole batch, with every other image's record.
            Project<BufferedImage> project = gui != null ? gui.getProject() : qupath.lib.scripting.QP.getProject();
            ProjectThresholds.warnIfDiffers(project, ran, ThresholdIdentity.META_ANNOTATIONS, "Fiber Analysis Batch");
            checks.announce("Fiber Analysis Batch");
            final int okF = ok;
            final int skipF = skipped;
            final int failF = failed;
            HeadlessFx.runLater(() -> Dialogs.showInfoNotification(
                    "Fiber Analysis Batch", String.format("Done. ran=%d, skipped=%d, failed=%d", okF, skipF, failF)));
        };
        Thread t = new Thread(
                () -> qupath.ext.fiberanalysis.service.ApposeFiberService.getInstance()
                        .runAsJob("Fiber analysis batch", tWork),
                "FiberAnalysisBatch");
        t.setDaemon(true);
        t.start();
        return t;
    }

    /**
     * The entry's ImageData: the viewer's own when the entry is open, so the batch's objects and
     * the user's view are one hierarchy and a later save does not drop either.
     */
    static ImageData<BufferedImage> openOrRead(QuPathGUI gui, ProjectImageEntry<BufferedImage> entry)
            throws IOException {
        if (gui != null && gui.getProject() != null) {
            ImageData<BufferedImage> open = gui.getImageData();
            if (open != null && entry.equals(gui.getProject().getEntry(open))) return open;
        }
        return entry.readImageData();
    }

    /**
     * The pixel size each image with annotations to run on would be analyzed at.
     *
     * @param gui     the QuPath window, or null
     * @param params  the run's parameters
     * @param entries the images
     * @param ownPx   filled with each such image's pixel size in um (NaN when it has none)
     * @return name and pixel size of each image that has annotations to run on
     */
    static List<PixelSizeCheck.Image> scanPixelSizes(
            QuPathGUI gui,
            FiberAnalysisParams params,
            List<ProjectImageEntry<BufferedImage>> entries,
            java.util.Map<ProjectImageEntry<BufferedImage>, Double> ownPx) {
        List<PixelSizeCheck.Image> scales = new ArrayList<>();
        for (ProjectImageEntry<BufferedImage> entry : entries) {
            try (OpenedImages opened = new OpenedImages()) {
                ImageData<BufferedImage> data = opened.openOrRead(gui, entry);
                if (resolveAnnotations(params, data).isEmpty()) continue;
                double px = params.useImagePixelSize() ? calibratedPixelUm(data) : params.pixelSizeOverrideUm();
                ownPx.put(entry, px);
                scales.add(new PixelSizeCheck.Image(entry.getImageName(), px));
            } catch (IOException ioe) {
                logger.error("Batch: could not read '{}': {}", entry.getImageName(), ioe.getMessage());
            }
        }
        return scales;
    }

    /** @return the image's own pixel size, or NaN when it has none */
    private static double calibratedPixelUm(ImageData<BufferedImage> data) {
        var cal = data.getServer().getPixelCalibration();
        return cal != null && cal.hasPixelSizeMicrons() ? cal.getAveragedPixelSizeMicrons() : Double.NaN;
    }

    private static List<PathObject> resolveAnnotations(FiberAnalysisParams params, ImageData<BufferedImage> data) {
        if (data == null || data.getHierarchy() == null) return List.of();
        List<PathObject> all = data.getHierarchy().getAnnotationObjects().stream()
                .filter(o -> o != null && o.isAnnotation() && !FiberSegmentationPreviewWindow.isPreviewMarker(o))
                .collect(Collectors.toList());
        String mode = params.searchArea() == null ? "selected" : params.searchArea();
        switch (mode) {
            case "all":
                return all;
            case "class":
                var wanted = AnnotationClassFilter.predicate(AnnotationClassFilter.parse(params.classFilter()));
                return all.stream().filter(wanted).collect(Collectors.toList());
            case "selected":
            default:
                // In batch context "selected" makes no sense -- a project entry is
                // not the live viewer. Fall back to "all" with a one-line log.
                logger.info("Batch run: search area was 'selected'; falling back to all annotations on the image.");
                return all;
        }
    }

    /**
     * Reads a params.json (as produced by {@link FiberAnalysisWorkflow#writeParamsFiles})
     * back into a {@link FiberAnalysisParams}. The settings are under {@code parameters};
     * {@code meta} is provenance and is ignored.
     */
    static FiberAnalysisParams loadParamsFromJson(Path jsonFile) throws IOException {
        String body = Files.readString(jsonFile);
        JsonObject root = new Gson().fromJson(body, JsonObject.class);
        if (root == null || !root.has("parameters") || !root.get("parameters").isJsonObject()) {
            throw new IOException(jsonFile.getFileName() + " has no \"parameters\" block; choose the params.json"
                    + " a fiber-analysis run wrote.");
        }
        JsonObject obj = root.getAsJsonObject("parameters");
        return new FiberAnalysisParams(
                str(obj, "searchArea", "selected"),
                str(obj, "classFilter", ""),
                num(obj, "borderZoneUm", 50.0),
                str(obj, "zoneMode", "outside"),
                bool(obj, "useImagePixelSize", true),
                num(obj, "pixelSizeOverrideUm", 0.5),
                num(obj, "analysisDownsample", 1.0),
                str(obj, "segSource", "internal"),
                str(obj, "internalChannel", "Value (HSV)"),
                str(obj, "thresholdMethod", "Otsu"),
                (int) num(obj, "manualThreshold", 128),
                num(obj, "manualResponseThreshold", FiberAnalysisPreferences.DEFAULT_MANUAL_RESPONSE_THRESHOLD),
                str(obj, "ridgeFilter", "None"),
                num(obj, "sigmaMinUm", 1.0),
                num(obj, "sigmaMaxUm", 4.0),
                num(obj, "sigmaStepUm", 1.0),
                num(obj, "minFiberAreaUm2", 1.0),
                str(obj, "projectCalibrationName", ""),
                bool(obj, "invertIntensity", false),
                num(obj, "rollingBallRadiusUm", 0.0),
                (int) num(obj, "ignoreAboveGray", 0),
                str(obj, "maskSource", "Pixel classifier"),
                str(obj, "classifierName", null),
                str(obj, "objectClass", ""),
                str(obj, "maskFile", ""),
                bool(obj, "windowEnabled", true),
                num(obj, "windowSizeUm", 15.0),
                (int) num(obj, "windowOverlapPercent", 0),
                bool(obj, "windowObjects", false),
                num(obj, "minWindowCoveragePercent", 5.0),
                bool(obj, "straightnessEnabled", true),
                bool(obj, "tortuosityOn", true),
                bool(obj, "radonOn", true),
                num(obj, "minBranchUm", 5.0),
                bool(obj, "morphEnabled", true),
                bool(obj, "branchpoints", true),
                bool(obj, "endpoints", true),
                bool(obj, "length", true),
                bool(obj, "curvature", true),
                bool(obj, "hdm", true),
                bool(obj, "lacunarity", true),
                bool(obj, "fractal", true),
                bool(obj, "gapAnalysis", true),
                str(obj, "lacBoxSizesUm", "0.5,1,2,4,8"),
                str(obj, "fractalBoxSizesUm", "0.25,0.5,1,2,4,8,16"),
                bool(obj, "textureEnabled", true),
                (int) num(obj, "quantLevels", 16),
                str(obj, "glcmDistancesUm", "0.1,0.2,0.3"),
                bool(obj, "contrast", true),
                bool(obj, "correlation", true),
                bool(obj, "energy", true),
                bool(obj, "homogeneity", true),
                bool(obj, "entropy", true),
                bool(obj, "dissimilarity", true),
                str(obj, "outputDir", ""),
                bool(obj, "fiberMaskOverlay", true),
                bool(obj, "straightnessHeatmap", true),
                bool(obj, "glcmHeatmap", true),
                bool(obj, "morphSummary", true),
                bool(obj, "jsonSidecar", true),
                bool(obj, "emitNpz", false),
                bool(obj, "collagenObjects", true),
                bool(obj, "glcmPerDistance", false),
                (int) num(obj, "glcmGrayMin", 0),
                (int) num(obj, "glcmGrayMax", 0),
                str(obj, "glcmRangeMethod", GlcmRange.BY_HAND));
    }

    private static String str(JsonObject o, String key, String def) {
        return o != null && o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : def;
    }

    private static double num(JsonObject o, String key, double def) {
        return o != null && o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsDouble() : def;
    }

    private static boolean bool(JsonObject o, String key, boolean def) {
        return o != null && o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsBoolean() : def;
    }

    @SuppressWarnings("unchecked")
    private Project<BufferedImage> getProject() {
        if (gui == null) return null;
        try {
            return (Project<BufferedImage>) gui.getProject();
        } catch (Exception e) {
            return null;
        }
    }

    private static Button buildButton(String text, Runnable r) {
        Button b = new Button(text);
        b.setOnAction(e -> r.run());
        return b;
    }

    /** Per-row state in the image list: the entry + the checkbox state. */
    private final class EntryRow {
        final ProjectImageEntry<BufferedImage> entry;
        final SimpleBooleanProperty checked = new SimpleBooleanProperty(false);

        EntryRow(ProjectImageEntry<BufferedImage> entry) {
            this.entry = entry;
            this.checked.addListener((o, a, b) -> {
                // Keep the count label fresh.
                if (countLabel != null) refreshList();
            });
        }
    }

    /** Renders one EntryRow as "[x] Image name (annotations: N)". */
    private final class EntryRowCell extends ListCell<EntryRow> {
        private final CheckBox check = new CheckBox();
        private final Label nameLbl = new Label();
        private final HBox box = new HBox(8, check, nameLbl);

        EntryRowCell() {
            box.setAlignment(Pos.CENTER_LEFT);
        }

        @Override
        protected void updateItem(EntryRow item, boolean empty) {
            super.updateItem(item, empty);
            if (empty || item == null) {
                setGraphic(null);
                return;
            }
            check.selectedProperty().bindBidirectional(item.checked);
            nameLbl.setText(item.entry.getImageName());
            setGraphic(box);
        }
    }

    /**
     * Why a batch cannot start for lack of pixel sizes.
     *
     * @param params the batch's parameters
     * @param check  the pixel sizes of its images
     * @return a message for the user, or null when every image has the pixel size the run asks for
     */
    static String missingPixelSizeRefusal(FiberAnalysisParams params, PixelSizeCheck check) {
        if (!params.useImagePixelSize() || check.uncalibrated().isEmpty()) {
            return null;
        }
        List<String> names = check.uncalibrated();
        return names.size() + (names.size() == 1 ? " image has" : " images have")
                + " no pixel size, so lengths in um cannot be converted: " + String.join(", ", names) + ". "
                + MissingPixelSizeException.REMEDY + " Nothing was run.";
    }
}
