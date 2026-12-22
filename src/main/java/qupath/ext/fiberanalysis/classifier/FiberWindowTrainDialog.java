/*
 * Copyright 2026 Mike Nelson and contributors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package qupath.ext.fiberanalysis.classifier;

import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.geometry.Insets;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.SelectionMode;
import javafx.scene.control.Spinner;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import qupath.ext.fiberanalysis.analysis.AnnotationClassFilter;
import qupath.ext.fiberanalysis.analysis.HeadlessFx;
import qupath.ext.fiberanalysis.analysis.OpenedImages;
import qupath.ext.fiberanalysis.analysis.PooledThreshold;
import qupath.ext.fiberanalysis.analysis.UserMessage;
import qupath.ext.fiberanalysis.preferences.FiberAnalysisPreferences;
import qupath.ext.fiberanalysis.service.ApposeFiberService;
import qupath.ext.fiberanalysis.ui.SectionBuilder;
import qupath.ext.fiberanalysis.ui.SetupEnvironmentDialog;
import qupath.fx.dialogs.Dialogs;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.ImageData;
import qupath.lib.objects.PathObject;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;
import qupath.lib.regions.RegionRequest;

/**
 * Train a window classifier from the pathologist's own annotations.
 *
 * <p>Two things this dialog deliberately does not do. It has no segmentation
 * controls: those live in the Run dialog, where they can be previewed, and
 * the preferences are the single source of truth (the density-map dialog
 * already works this way). And it has no class list of its own -- the classes
 * are whatever PathClasses the user drew with, so the taxonomy is theirs.
 *
 * <p>Each image is one cross-validation group. That is the claim the report
 * will make -- "it works on a slide it has not seen" -- and no other grouping
 * estimates it, so the dialog refuses a training set that cannot support it
 * rather than producing a number that cannot mean what it looks like.
 */
public final class FiberWindowTrainDialog {

    private static final Logger logger = LoggerFactory.getLogger(FiberWindowTrainDialog.class);

    private static final String TITLE = "Fiber Analysis -- Train window classifier";

    /** Fewest permutation shuffles that can reject at p = 0.05. */
    static final int MIN_PERMUTATIONS = 20;

    /** Fewest bootstrap resamples offered. */
    static final int MIN_BOOTSTRAP = 200;

    private final QuPathGUI gui;

    private ListView<ImageRow> imageList;
    private ListView<String> classList;
    private TextField modelNameField;
    private CheckBox projectLocalCheck;
    private ComboBox<String> modelKindCombo;
    private TextField radiiField;
    private Spinner<Integer> permSpinner;
    private Spinner<Integer> bootSpinner;
    private Spinner<Double> puritySpinner;
    private Label geometryLabel;
    private Label thresholdWarning;
    private TextArea reportArea;
    private Button trainBtn;

    public FiberWindowTrainDialog(QuPathGUI gui) {
        this.gui = gui;
    }

    /** Open the dialog. Requires an open project with annotated images. */
    public void show() {
        Project<BufferedImage> project = gui == null ? null : gui.getProject();
        if (project == null) {
            UserMessage.error(
                    TITLE,
                    "Open a project first. A classifier is trained across images,"
                            + " and each image is one cross-validation group.");
            return;
        }

        Stage dialog = new Stage();
        dialog.setTitle(TITLE);
        if (gui.getStage() != null) dialog.initOwner(gui.getStage());

        VBox root = new VBox(8, buildBody(project), buildFooter(dialog));
        root.setPadding(new Insets(12));
        dialog.setScene(new Scene(root, 860, 700));
        dialog.setMinWidth(720);
        dialog.setMinHeight(560);
        refreshGeometry();
        dialog.show();
    }

    // ---------- layout ----------

    private VBox buildBody(Project<BufferedImage> project) {
        imageList = new ListView<>();
        imageList.setPlaceholder(new Label("Reading the project's images..."));
        imageList.getSelectionModel().setSelectionMode(SelectionMode.MULTIPLE);
        imageList.setPrefHeight(110);
        Thread loader = new Thread(
                () -> {
                    List<ImageRow> rows = collectImages(project);
                    Platform.runLater(() -> {
                        imageList.setPlaceholder(new Label("This project has no images."));
                        imageList.getItems().setAll(rows);
                        for (ImageRow row : rows) {
                            if (row.annotationCount > 0)
                                imageList.getSelectionModel().select(row);
                        }
                        refreshClasses();
                    });
                },
                "fiber-window-train-images");
        loader.setDaemon(true);
        loader.start();
        imageList.getSelectionModel().getSelectedItems().addListener((javafx.collections.ListChangeListener<ImageRow>)
                c -> refreshClasses());

        classList = new ListView<>();
        classList.getSelectionModel().setSelectionMode(SelectionMode.MULTIPLE);
        classList.setPrefHeight(90);
        refreshClasses();

        geometryLabel = wrapping(new Label());
        thresholdWarning = wrapping(new Label());
        thresholdWarning.setStyle("-fx-text-fill: -fx-accent;");
        // First in its section, so a refusal is seen without scrolling; takes no space when empty.
        thresholdWarning.managedProperty().bind(thresholdWarning.textProperty().isNotEmpty());
        thresholdWarning.visibleProperty().bind(thresholdWarning.managedProperty());

        modelNameField = new TextField("window-classifier");
        projectLocalCheck = new CheckBox("Save inside this project");
        projectLocalCheck.setSelected(true);
        modelKindCombo = new ComboBox<>(FXCollections.observableArrayList("hist_gradient_boosting", "random_forest"));
        modelKindCombo.getSelectionModel().selectFirst();
        radiiField = new TextField("1,3");
        radiiField.setTooltip(new Tooltip("Neighborhood sizes, in windows, whose averages are added to each"
                + " window's own features. Whole numbers above 0 separated by commas, for example 1,3."
                + " Leave empty for no neighborhood context."));
        // Below 20 shuffles the permutation test cannot reject at p = 0.05,
        // and below 200 resamples the bootstrap interval is too coarse to
        // compare against the baselines.
        permSpinner = new Spinner<>(MIN_PERMUTATIONS, 2000, 200, 50);
        permSpinner.setEditable(true);
        permSpinner.setTooltip(new Tooltip("Label shuffles for the permutation test; at least " + MIN_PERMUTATIONS
                + " so it can reject at p = 0.05. More is slower and more exact."));
        bootSpinner = new Spinner<>(MIN_BOOTSTRAP, 20000, 2000, 500);
        bootSpinner.setEditable(true);
        bootSpinner.setTooltip(
                new Tooltip("Slide resamples for the balanced-accuracy interval; at least " + MIN_BOOTSTRAP + "."));
        puritySpinner = new Spinner<>(0.5, 1.0, 1.0, 0.05);
        puritySpinner.setEditable(true);

        GridPane settings = new GridPane();
        settings.setHgap(8);
        settings.setVgap(6);
        int r = 0;
        settings.addRow(r++, new Label("Model name"), modelNameField);
        settings.addRow(r++, new Label(""), projectLocalCheck);
        settings.addRow(r++, new Label("Model"), modelKindCombo);
        settings.addRow(r++, new Label("Context radii (windows)"), radiiField);
        settings.addRow(r++, new Label("Core purity"), puritySpinner);
        settings.addRow(r++, new Label("Permutation shuffles"), permSpinner);
        settings.addRow(r++, new Label("Bootstrap resamples"), bootSpinner);

        reportArea = new TextArea();
        reportArea.setEditable(false);
        reportArea.setWrapText(true);
        reportArea.setPrefRowCount(10);
        reportArea.setPromptText("The validation report appears here. It is written whatever the verdict:"
                + " refusing to predict is not refusing to inform.");

        // The report sits OUTSIDE the scroll pane. Inside it, "Check
        // training set" wrote its answer below the fold and the button
        // looked like it had done nothing -- the same defect as a required
        // checkbox folded into a collapsed section.
        VBox scrolled = new VBox(
                8,
                SectionBuilder.createSection("Images (one cross-validation group each)", true, imageList),
                SectionBuilder.createSection("Classes to train", true, classList),
                SectionBuilder.createSection(
                        "Window and segmentation (from the Run dialog)",
                        true,
                        new VBox(4, thresholdWarning, geometryLabel)),
                SectionBuilder.createSection("Model and validation", true, settings));
        ScrollPane scroll = new ScrollPane(scrolled);
        scroll.setFitToWidth(true);
        scroll.setPrefHeight(380);
        VBox wrapper = new VBox(8, scroll, SectionBuilder.createSection("Report", true, reportArea));
        VBox.setVgrow(scroll, Priority.ALWAYS);
        return wrapper;
    }

    private HBox buildFooter(Stage dialog) {
        trainBtn = new Button("Train");
        trainBtn.setDefaultButton(true);
        trainBtn.setOnAction(e -> onTrain());
        Button check = new Button("Check training set");
        check.setOnAction(e -> reportArea.setText(preflight()));
        Button close = new Button("Close");
        close.setOnAction(e -> dialog.close());
        HBox footer = new HBox(8, check, trainBtn, close);
        footer.setPadding(new Insets(8, 0, 0, 0));
        return footer;
    }

    /** A label that wraps instead of ellipsising -- these carry the warnings. */
    private static Label wrapping(Label label) {
        label.setWrapText(true);
        label.setMaxWidth(Double.MAX_VALUE);
        label.setMinHeight(Label.USE_PREF_SIZE);
        return label;
    }

    // ---------- state ----------

    private void refreshGeometry() {
        double windowUm = FiberAnalysisPreferences.windowSizeUmProperty().get();
        int overlap = FiberAnalysisPreferences.windowOverlapPercentProperty().get();
        SegmentationSpec seg = SegmentationSpec.fromPreferences();
        geometryLabel.setText(String.format(
                        Locale.ROOT,
                        "Window %.1f um at %d%% overlap, so each prediction is attributed to a core of"
                                + " %.1f um at the window's center. Segmentation: %s on %s, from the Run"
                                + " dialog's own-segmentation settings.",
                        windowUm,
                        overlap,
                        windowUm * (1.0 - overlap / 100.0),
                        seg.thresholdDescription(),
                        seg.segChannel())
                + "\n"
                + WindowClassifierWorkflow.ignoredRunSettingsNote(
                        FiberAnalysisPreferences.analysisDownsampleProperty().get(),
                        FiberAnalysisPreferences.useImagePixelSizeProperty().get(),
                        FiberAnalysisPreferences.pixelSizeOverrideUmProperty().get()));
        String refusal = runSettingsRefusal(seg);
        thresholdWarning.setText(
                refusal != null
                        ? refusal
                        : seg.hasGlobalThreshold() || PooledThreshold.needsPooling(seg.thresholdMethod())
                                ? ""
                                : "This threshold is recomputed from each tile's own histogram, so neighboring"
                                        + " tiles over the same tissue can segment it differently and the model"
                                        + " can learn the seams. Use Otsu, Triangle, a manual threshold or a"
                                        + " project calibration.");
    }

    private static String runSettingsRefusal(SegmentationSpec seg) {
        return WindowClassifierWorkflow.runSettingsRefusal(
                FiberAnalysisPreferences.segSourceProperty().get(),
                seg,
                FiberAnalysisPreferences.projectCalibrationNameProperty().get());
    }

    private void refreshClasses() {
        if (classList == null) return;
        Set<String> names = new TreeSet<>();
        for (ImageRow row : imageList.getSelectionModel().getSelectedItems()) {
            names.addAll(row.classNames);
        }
        // An unclassified annotation is an unlabelled region, not a class.
        // Letting it through trains a garbage class that wins on every bit of
        // novel tissue, so it is not offered.
        names.remove(AnnotationClassFilter.UNCLASSIFIED);
        List<String> previous = new ArrayList<>(classList.getSelectionModel().getSelectedItems());
        classList.setItems(FXCollections.observableArrayList(names));
        for (String p : previous) {
            if (names.contains(p)) classList.getSelectionModel().select(p);
        }
        if (classList.getSelectionModel().isEmpty()) {
            classList.getSelectionModel().selectAll();
        }
    }

    private static List<ImageRow> collectImages(Project<BufferedImage> project) {
        List<ImageRow> rows = new ArrayList<>();
        for (ProjectImageEntry<BufferedImage> entry : project.getImageList()) {
            Set<String> classes = new LinkedHashSet<>();
            int count = 0;
            try {
                var hierarchy = entry.readHierarchy();
                for (PathObject obj : hierarchy.getAnnotationObjects()) {
                    if (obj.getROI() == null) continue;
                    count++;
                    classes.add(AnnotationClassFilter.displayName(obj));
                }
            } catch (Exception ex) {
                logger.warn("Could not read annotations for {}: {}", entry.getImageName(), ex.getMessage());
            }
            rows.add(new ImageRow(entry, count, classes));
        }
        return rows;
    }

    /** Count what the user has, without computing a single feature. */
    private String preflight() {
        List<String> classes = new ArrayList<>(classList.getSelectionModel().getSelectedItems());
        List<ImageRow> images = new ArrayList<>(imageList.getSelectionModel().getSelectedItems());
        if (classes.isEmpty() || images.isEmpty()) {
            return "Select at least one image and two classes.";
        }
        // Annotation and slide counts are exact. The window count is an upper
        // bound -- it assumes every core inside an annotation is pure, which
        // the real labelling will whittle down -- so a BLOCK here is certain
        // and an OK here is not a guarantee.
        double windowUm = FiberAnalysisPreferences.windowSizeUmProperty().get();
        int overlap = FiberAnalysisPreferences.windowOverlapPercentProperty().get();
        double coreUm = Math.max(1e-6, windowUm * (1.0 - overlap / 100.0));
        Map<String, int[]> tally = new LinkedHashMap<>(); // windows, annotations, slides
        Map<String, Set<String>> slidesPerClass = new LinkedHashMap<>();
        for (String c : classes) {
            tally.put(c, new int[] {0, 0});
            slidesPerClass.put(c, new LinkedHashSet<>());
        }
        Map<ImageRow, Double> pixelSizes = pixelSizes(images);
        for (ImageRow row : images) {
            try {
                double pxUm = pixelSizes.get(row);
                var hierarchy = row.entry.readHierarchy();
                for (PathObject obj : hierarchy.getAnnotationObjects()) {
                    String name = AnnotationClassFilter.displayName(obj);
                    if (!tally.containsKey(name) || obj.getROI() == null) continue;
                    double areaUm2 = obj.getROI().getArea() * pxUm * pxUm;
                    tally.get(name)[0] += (int) Math.floor(areaUm2 / (coreUm * coreUm));
                    tally.get(name)[1]++;
                    slidesPerClass.get(name).add(row.entry.getImageName());
                }
            } catch (Exception ex) {
                logger.warn("Pre-flight could not read {}: {}", row.entry.getImageName(), ex.getMessage());
            }
        }
        List<TrainingViability.ClassTally> tallies = new ArrayList<>();
        for (String c : classes) {
            tallies.add(new TrainingViability.ClassTally(
                    c, tally.get(c)[0], tally.get(c)[1], slidesPerClass.get(c).size()));
        }
        var report = TrainingViability.check(tallies, images.size());
        StringBuilder sb = new StringBuilder();
        sb.append("Upper-bound counts (cores are counted as if every one were pure):\n");
        for (var t : tallies) {
            sb.append(String.format(
                    Locale.ROOT,
                    "  %-28s up to %,7d cores from %3d annotation(s) on %d slide(s)%n",
                    t.className(),
                    t.windows(),
                    t.annotations(),
                    t.groups()));
        }
        sb.append('\n').append(report.summary());
        String scale = pixelSizeProblem(images, pixelSizes);
        if (scale != null) sb.append("\n\n[BLOCK] ").append(scale);
        String settings = runSettingsRefusal(SegmentationSpec.fromPreferences());
        if (settings != null) sb.append("\n\n[BLOCK] ").append(settings);
        return sb.toString();
    }

    /**
     * A model's windows, GLCM offsets and box sizes are pixels, and Apply refuses an image more than
     * 2% off the training pixel size, so the training images must share one.
     *
     * @return why the images cannot be trained on together, or null
     */
    private static String pixelSizeProblem(List<ImageRow> images, Map<ImageRow, Double> pixelSizes) {
        List<qupath.ext.fiberanalysis.analysis.PixelSizeCheck.Image> scales = new ArrayList<>();
        for (ImageRow r : images)
            scales.add(new qupath.ext.fiberanalysis.analysis.PixelSizeCheck.Image(
                    r.entry.getImageName(), pixelSizes.get(r)));
        var check = qupath.ext.fiberanalysis.analysis.PixelSizeCheck.of(scales, 1.0);
        if (!check.uncalibrated().isEmpty()) {
            return "No pixel size on " + String.join(", ", check.uncalibrated()) + "; window sizes are in microns."
                    + "\n  -> Set it (Image > Set pixel size), or leave the image out.";
        }
        if (check.mixed()) {
            return "The training images have different pixel sizes:\n" + check.describe()
                    + "\n  -> Train on images of one pixel size. A model's features are measured in pixels, and"
                    + " Apply refuses an image more than 2% off the training pixel size.";
        }
        return null;
    }

    /**
     * @param images the images
     * @return each image's pixel size in um (NaN when it has none), read once per image
     */
    private static Map<ImageRow, Double> pixelSizes(List<ImageRow> images) {
        Map<ImageRow, Double> out = new java.util.IdentityHashMap<>();
        for (ImageRow row : images) out.put(row, row.pixelSizeUm());
        return out;
    }

    // ---------- run ----------

    private void onTrain() {
        List<String> classes = new ArrayList<>(classList.getSelectionModel().getSelectedItems());
        List<ImageRow> images = new ArrayList<>(imageList.getSelectionModel().getSelectedItems());
        if (classes.size() < 2) {
            UserMessage.error(TITLE, "Select at least two classes; there is nothing to separate.");
            return;
        }
        if (images.isEmpty()) {
            UserMessage.error(TITLE, "Select at least one image.");
            return;
        }
        SegmentationSpec seg = SegmentationSpec.fromPreferences();
        String refusal = runSettingsRefusal(seg);
        if (refusal != null) {
            UserMessage.error(TITLE, refusal);
            return;
        }
        var radii = WindowClassifierWorkflow.parseRadii(radiiField.getText());
        if (!radii.rejected().isEmpty()) {
            UserMessage.error(
                    TITLE,
                    "Context radii: '" + String.join("', '", radii.rejected()) + "' is not a whole number above 0."
                            + "\nEnter whole numbers separated by commas, for example 1,3, or leave the field"
                            + " empty for no neighborhood context.");
            return;
        }
        Project<BufferedImage> project = gui.getProject();
        Path modelDir;
        try {
            modelDir = WindowClassifierModelManager.resolveForWrite(
                    project, modelNameField.getText(), projectLocalCheck.isSelected());
        } catch (Exception ex) {
            UserMessage.error(TITLE, ex.getMessage());
            return;
        }
        if (java.nio.file.Files.exists(modelDir.resolve("model.joblib"))
                && !Dialogs.showConfirmDialog(
                        TITLE,
                        "A model named '" + modelDir.getFileName() + "' already exists in " + modelDir.getParent()
                                + ".\nTraining replaces it, even if the new training set is refused. Continue?")) {
            return;
        }

        var preflightReport = preflight();
        reportArea.setText(preflightReport);
        if (preflightReport.contains("[BLOCK]")) {
            UserMessage.error(
                    TITLE,
                    "This training set cannot support a slide-level estimate."
                            + " See the report; every finding names what to do about it.");
            return;
        }

        // Every control and preference is read here, on the FX thread, so an
        // edit during the run cannot make the stored metadata differ from
        // what was computed.
        var settings = new TrainSettings(
                images,
                classes,
                modelDir,
                seg,
                FiberAnalysisPreferences.windowSizeUmProperty().get(),
                FiberAnalysisPreferences.windowOverlapPercentProperty().get(),
                radii,
                committed(puritySpinner),
                modelKindCombo.getValue(),
                committed(permSpinner),
                committed(bootSpinner));
        if (!SetupEnvironmentDialog.confirmFirstBuild(
                trainBtn.getScene() == null
                        ? gui.getStage()
                        : trainBtn.getScene().getWindow(),
                "Set up and run")) {
            return;
        }
        trainBtn.setDisable(true);
        var progress = new ClassifierProgress(gui.getStage(), TITLE);
        Thread worker = new Thread(
                () -> qupath.ext.fiberanalysis.service.ApposeFiberService.getInstance()
                        .runAsJob("Train window classifier", () -> runTraining(settings, progress)),
                "fiber-window-train");
        worker.setDaemon(true);
        worker.start();
    }

    /**
     * Everything a training run reads from the dialog and the preferences,
     * captured on the FX thread before the run starts.
     */
    private record TrainSettings(
            List<ImageRow> images,
            List<String> classes,
            Path modelDir,
            SegmentationSpec segmentation,
            double windowUm,
            double overlapPercent,
            WindowClassifierWorkflow.ParsedRadii radii,
            double minCorePurity,
            String modelKind,
            int nPerm,
            int nBoot) {}

    /** @return the spinner's value, after committing text typed but not yet entered */
    private static <T> T committed(Spinner<T> spinner) {
        if (spinner.isEditable() && spinner.getValueFactory() != null) {
            try {
                T typed = spinner.getValueFactory()
                        .getConverter()
                        .fromString(spinner.getEditor().getText());
                if (typed != null) spinner.getValueFactory().setValue(typed);
            } catch (RuntimeException ex) {
                spinner.getEditor().setText(String.valueOf(spinner.getValue()));
            }
        }
        return spinner.getValue();
    }

    private void runTraining(TrainSettings settings, ClassifierProgress progress) {
        List<ImageRow> images = settings.images();
        try {
            // Start the Python service (and build it on first use, as confirmed before the run).
            ApposeFiberService.getInstance().initialize(progress::status);
            // One threshold for the whole training set, stored in the model so
            // Apply cuts every slide at the same value. Thresholding each tile
            // on its own histogram would let the model learn the seams.
            SegmentationSpec seg = settings.segmentation();
            String thresholdSource = null;
            if (PooledThreshold.needsPooling(seg.thresholdMethod())) {
                progress.status("Pooling one threshold over the training images...");
                Path poolDir = WindowClassifierWorkflow.createWorkDir();
                var pooled = PooledThreshold.pool(
                        images.stream().map(r -> r.entry).toList(), seg, poolDir, progress::status);
                seg = seg.withPooledThreshold(pooled.thresholdNorm());
                thresholdSource = PooledThreshold.describe(pooled);
                qupath.ext.fiberanalysis.analysis.FiberAnalysisWorkflow.reportBrightOutliers(
                        pooled, "Fiber Analysis -- Train window classifier");
            }
            var request = new WindowClassifierWorkflow.Request(
                    WindowFeatureMatrix.Spec.defaults(seg, settings.windowUm(), settings.overlapPercent()),
                    settings.radii().radii(),
                    settings.minCorePurity(),
                    WindowClassifierWorkflow.createWorkDir());
            List<WindowClassifierWorkflow.TrainingContribution> contributions = new ArrayList<>();
            int group = 0;
            for (ImageRow row : images) {
                if (progress.cancelled()) throw new InterruptedException("canceled");
                progress.status("Features: " + row.entry.getImageName());
                try (OpenedImages opened = new OpenedImages()) {
                    ImageData<BufferedImage> data = opened.read(row.entry);
                    var region = RegionRequest.createInstance(
                            data.getServer().getPath(),
                            1.0,
                            0,
                            0,
                            data.getServer().getWidth(),
                            data.getServer().getHeight());
                    var features = WindowClassifierWorkflow.computeFeatures(
                            data, region, request, progress::status, progress::cancelled);
                    var labels = WindowClassifierWorkflow.labelCores(
                            data.getHierarchy().getAnnotationObjects().stream().toList(),
                            settings.classes(),
                            features,
                            region,
                            settings.minCorePurity());
                    contributions.add(new WindowClassifierWorkflow.TrainingContribution(features, labels, group++));
                }
            }

            progress.status("Validating and fitting (the permutation null is the slow part)...");
            Map<String, Object> geometry = buildGeometry(settings, images.get(0).pixelSizeUm(), seg, thresholdSource);
            Map<String, Object> options = new LinkedHashMap<>();
            options.put("model_kind", settings.modelKind());
            options.put("n_perm", settings.nPerm());
            options.put("n_boot", settings.nBoot());
            var result = WindowClassifierWorkflow.train(
                    contributions, settings.classes(), geometry, settings.modelDir(), options);

            StringBuilder sb = new StringBuilder(result.summary());
            sb.append("\n\nCores not used, by reason:\n");
            result.rejections()
                    .forEach((k, v) ->
                            sb.append(String.format(Locale.ROOT, "  %-22s %,d%n", k.toLowerCase(Locale.ROOT), v)));
            if (result.modelDir() != null) {
                sb.append("\nSaved to ").append(result.modelDir());
            }
            String text = sb.toString();
            HeadlessFx.runLater(() -> reportArea.setText(text));
            logger.info("Window classifier training finished: {}", result.verdict());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            HeadlessFx.runLater(() -> reportArea.setText("Canceled."));
        } catch (Exception ex) {
            logger.error("Window classifier training failed", ex);
            HeadlessFx.runLater(() -> {
                reportArea.setText("Training failed: " + ex.getMessage());
                Dialogs.showErrorMessage(TITLE, String.valueOf(ex.getMessage()));
            });
        } finally {
            progress.close();
            HeadlessFx.runLater(() -> trainBtn.setDisable(false));
        }
    }

    private static Map<String, Object> buildGeometry(
            TrainSettings settings, double pixelSizeUm, SegmentationSpec seg, String thresholdSource) {
        int windowPx = WindowGeometry.windowPx(settings.windowUm(), pixelSizeUm);
        int stridePx = WindowGeometry.stridePx(windowPx, settings.overlapPercent());
        Map<String, Object> geometry = new LinkedHashMap<>();
        geometry.put("window_um", settings.windowUm());
        geometry.put("window_overlap_percent", settings.overlapPercent());
        geometry.put("pixel_size_um", pixelSizeUm);
        geometry.put("window_px", windowPx);
        geometry.put("stride_px", stridePx);
        geometry.put("core_px", stridePx);
        geometry.put("context_radii", settings.radii().csv());
        geometry.put("segmentation_hash", seg.hash());
        // The settings themselves, so Apply segments new slides exactly as
        // the training slides were, pooled threshold included.
        geometry.put("segmentation", seg.toMap());
        if (thresholdSource != null) geometry.put("threshold_source", thresholdSource);
        return geometry;
    }

    /** One project image, with what it can contribute. */
    private static final class ImageRow {
        final ProjectImageEntry<BufferedImage> entry;
        final int annotationCount;
        final Set<String> classNames;

        ImageRow(ProjectImageEntry<BufferedImage> entry, int annotationCount, Set<String> classNames) {
            this.entry = entry;
            this.annotationCount = annotationCount;
            this.classNames = classNames;
        }

        /** @return the image's pixel size in microns, NaN when it has none or cannot be read */
        double pixelSizeUm() {
            try (OpenedImages opened = new OpenedImages()) {
                var cal = opened.read(entry).getServer().getPixelCalibration();
                return cal != null && cal.hasPixelSizeMicrons() ? cal.getAveragedPixelSizeMicrons() : Double.NaN;
            } catch (Exception ex) {
                return Double.NaN;
            }
        }

        @Override
        public String toString() {
            return String.format(
                    Locale.ROOT,
                    "%s  --  %d annotation(s), %d class(es)",
                    entry.getImageName(),
                    annotationCount,
                    classNames.size());
        }
    }
}
