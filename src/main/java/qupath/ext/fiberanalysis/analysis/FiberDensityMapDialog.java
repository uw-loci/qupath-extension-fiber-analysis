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

import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javafx.application.Platform;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.beans.property.SimpleStringProperty;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.RadioButton;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Separator;
import javafx.scene.control.Spinner;
import javafx.scene.control.SpinnerValueFactory;
import javafx.scene.control.SplitPane;
import javafx.scene.control.TableCell;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.ToggleGroup;
import javafx.scene.control.Tooltip;
import javafx.scene.control.cell.CheckBoxTableCell;
import javafx.scene.control.cell.PropertyValueFactory;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.text.Font;
import javafx.scene.text.FontWeight;
import javafx.stage.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import qupath.ext.fiberanalysis.preferences.FiberAnalysisPreferences;
import qupath.ext.fiberanalysis.ui.SetupEnvironmentDialog;
import qupath.fx.dialogs.Dialogs;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ImageServer;
import qupath.lib.images.servers.ImageServerMetadata;
import qupath.lib.images.servers.PixelCalibration;
import qupath.lib.images.servers.PixelType;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;

/**
 * Project-wide density-map dialog: images on the left (pixel type, size,
 * calibration), settings on the right, a validation banner that blocks a run
 * on any uncalibrated image. Every run writes a grid-resolution map file per
 * image; the channels option also adds a new project entry per image holding
 * the image plus its map's channels ({@link DensityChannelAttacher}).
 */
public final class FiberDensityMapDialog {

    private static final Logger logger = LoggerFactory.getLogger(FiberDensityMapDialog.class);

    private static final String MODE_CHANNELS = "Also add each image with its density channels as a new entry";
    private static final String MODE_SIDECAR = "Map file only (overlay and sampling commands)";

    private final QuPathGUI gui;

    private TableView<ImageRow> imageTable;
    private ObservableList<ImageRow> rows;

    private ToggleGroup outputModeGroup;
    private RadioButton modeChannelsRadio;
    private RadioButton modeSidecarRadio;
    private CheckBox smoothCheck;

    private ToggleGroup densityModeGroup;
    private Spinner<Double> pixelStepSpinner;
    private RadioButton windowModeRadio;
    private RadioButton pixelModeRadio;

    private ToggleGroup regionGroup;
    private RadioButton regionWholeRadio;
    private RadioButton regionSelectedRadio;
    private RadioButton regionAnyRadio;
    private RadioButton regionClassesRadio;
    private javafx.scene.control.ListView<String> regionClassesList;

    private CheckBox objectDensityCheck;
    private javafx.scene.control.ListView<String> objectDensityClassesList;

    private CheckBox pixelPositivityCheck;
    private VBox pixelPositivityRowsBox;
    private final List<PositivityRowUi> pixelPositivityRowUis = new ArrayList<>();
    private final List<PixelPositivitySpec> pixelPositivityRows = new ArrayList<>();
    private final List<ChannelChoice> pixelPositivityChannels = new ArrayList<>();

    private Label validationBanner;
    private VBox validationBox;
    private Button runBtn;

    private final ConcurrentHashMap<String, ImageMeta> metaCache = new ConcurrentHashMap<>();

    public FiberDensityMapDialog(QuPathGUI gui) {
        this.gui = gui;
    }

    public void show() {
        Stage dialog = new Stage();
        dialog.setTitle("Fiber Analysis -- Project density map (research use only)");
        if (gui != null && gui.getStage() != null) {
            dialog.initOwner(gui.getStage());
        }

        Project<BufferedImage> project = gui != null ? gui.getProject() : null;
        if (project == null) {
            UserMessage.error("Fiber Analysis density map", "Open a project first.");
            return;
        }

        rows = FXCollections.observableArrayList();
        for (ProjectImageEntry<BufferedImage> entry : project.getImageList()) {
            // A channels entry this extension made holds maps (32-bit float), not a source image.
            if (DensityChannelAttacher.isChannelsEntry(entry)) continue;
            rows.add(new ImageRow(entry));
        }

        SplitPane split = new SplitPane();
        split.getItems().addAll(buildImagePane(), buildSettingsPane());
        split.setDividerPositions(0.5);

        VBox root = new VBox(0, split, buildFooter(dialog));
        VBox.setVgrow(split, Priority.ALWAYS);

        Scene scene = new Scene(root, 1100, 680);
        dialog.setScene(scene);
        dialog.setMinWidth(900);
        dialog.setMinHeight(540);

        // Kick off the background pixel-type detector so the table shows real
        // type / dimension info within a few seconds of dialog open.
        runMetaPopulator(project);

        // Initial validation pass (covers the case where the project is empty
        // or every image has the same starting state).
        revalidate();
        // The annotation selection changes in the viewer, not here; check again on return.
        dialog.focusedProperty().addListener((obs, was, now) -> {
            if (now) revalidate();
        });
        dialog.show();
    }

    // ---------- left pane: image picker ----------

    private VBox buildImagePane() {
        VBox box = new VBox(8);
        box.setPadding(new Insets(12));

        Label hdr = new Label("Images");
        hdr.setFont(Font.font("System", FontWeight.BOLD, 13));
        Label sub = new Label("Select the project images to compute a density map for. "
                + "Type / dimensions / pixel size populate in the background. Entries holding fiber"
                + " channels are not listed.");
        sub.setStyle("-fx-text-fill: #555; -fx-font-size: 11px;");
        sub.setWrapText(true);

        imageTable = new TableView<>(rows);
        imageTable.setPlaceholder(new Label("This project has no images."));

        TableColumn<ImageRow, Boolean> selCol = new TableColumn<>("Run");
        selCol.setCellValueFactory(cd -> cd.getValue().selectedProperty());
        selCol.setCellFactory(CheckBoxTableCell.forTableColumn(selCol));
        selCol.setEditable(true);
        selCol.setPrefWidth(36);
        selCol.setSortable(false);

        TableColumn<ImageRow, String> nameCol = new TableColumn<>("Name");
        nameCol.setCellValueFactory(new PropertyValueFactory<>("name"));
        nameCol.setPrefWidth(220);

        TableColumn<ImageRow, String> typeCol = new TableColumn<>("Pixel type");
        typeCol.setCellValueFactory(new PropertyValueFactory<>("pixelTypeText"));
        typeCol.setPrefWidth(120);

        TableColumn<ImageRow, String> dimCol = new TableColumn<>("Dimensions");
        dimCol.setCellValueFactory(new PropertyValueFactory<>("dimensionsText"));
        dimCol.setPrefWidth(120);

        TableColumn<ImageRow, String> calCol = new TableColumn<>("Pixel size");
        calCol.setCellValueFactory(new PropertyValueFactory<>("calibrationText"));
        calCol.setCellFactory(c -> new TableCell<>() {
            @Override
            protected void updateItem(String item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty ? null : item);
                if (!empty && item != null && item.startsWith("No")) {
                    setStyle("-fx-text-fill: #b04020; -fx-font-weight: bold;");
                } else {
                    setStyle(null);
                }
            }
        });
        calCol.setPrefWidth(110);

        imageTable.getColumns().addAll(selCol, nameCol, calCol, typeCol, dimCol);
        imageTable.setEditable(true);
        VBox.setVgrow(imageTable, Priority.ALWAYS);

        HBox quickButtons = new HBox(
                8,
                buildSmallButton("Select all", () -> setAllSelected(true)),
                buildSmallButton("Select none", () -> setAllSelected(false)));

        box.getChildren().addAll(hdr, sub, imageTable, quickButtons);

        // Re-validate whenever a checkbox flips. ListChangeListener on rows
        // would also need to add per-row listeners, so we attach individually.
        for (ImageRow row : rows) {
            row.selectedProperty().addListener((obs, oldV, newV) -> revalidate());
        }
        return box;
    }

    private static Button buildSmallButton(String label, Runnable action) {
        Button b = new Button(label);
        b.setOnAction(e -> action.run());
        return b;
    }

    private void setAllSelected(boolean v) {
        for (ImageRow r : rows) r.selectedProperty().set(v);
    }

    // ---------- right pane: settings + validation ----------

    private VBox buildSettingsPane() {
        VBox box = new VBox(10);
        box.setPadding(new Insets(12));

        Label hdr = new Label("Settings");
        hdr.setFont(Font.font("System", FontWeight.BOLD, 13));

        validationBanner = new Label("");
        validationBanner.setWrapText(true);
        // The banner backgrounds are always light; the theme's text colour is near-white in the dark theme.
        validationBanner.setStyle("-fx-text-fill: #1f1f1f;");
        validationBox = new VBox(validationBanner);
        validationBox.setPadding(new Insets(8));
        validationBox.setStyle(emptyBannerStyle());

        VBox regionBox = buildRegionSection();

        // --- Output mode ---
        Label modeLabel = new Label("Output mode");
        modeLabel.setStyle("-fx-font-weight: bold;");
        outputModeGroup = new ToggleGroup();
        modeChannelsRadio = new RadioButton(MODE_CHANNELS);
        modeChannelsRadio.setToggleGroup(outputModeGroup);
        modeSidecarRadio = new RadioButton(MODE_SIDECAR);
        modeSidecarRadio.setToggleGroup(outputModeGroup);
        modeSidecarRadio.setSelected(true); // default: safer for RGB base images
        outputModeGroup.selectedToggleProperty().addListener((obs, o, n) -> revalidate());

        Label modeHelp = new Label("Every run writes a small map file per image (one value per window). Show it with\n"
                + "\"Show density map as overlay...\" or turn it into measurements with \"Sample fiber density\n"
                + "into measurements\". The first option also adds a new project entry per image -- the image\n"
                + "with the map's channels after its own, tagged \"Fiber analysis\" in the project metadata --\n"
                + "for tools that need the map as channels. The original entries are not changed. \"Map file\n"
                + "only\" adds and rebuilds no entry; rebuild a channels entry made earlier with \"Add density\n"
                + "channels as a new image\".");
        modeHelp.setStyle("-fx-font-size: 11px; -fx-text-fill: #555;");
        modeHelp.setWrapText(true);

        // --- Window grid: the Run's settings, shown, not edited here ---
        Label windowLabel = new Label("Window grid (microns)");
        windowLabel.setStyle("-fx-font-weight: bold;");
        Label windowHelp = new Label(windowGridHelp(
                FiberAnalysisPreferences.windowSizeUmProperty().get(),
                FiberAnalysisPreferences.windowOverlapPercentProperty().get(),
                FiberAnalysisPreferences.minWindowCoveragePercentProperty().get(),
                FiberAnalysisPreferences.minBranchUmProperty().get()));
        windowHelp.setStyle("-fx-font-size: 11px; -fx-text-fill: #555;");
        windowHelp.setWrapText(true);

        // --- Density mode ---
        Label densityModeLabel = new Label("Density mode");
        densityModeLabel.setStyle("-fx-font-weight: bold;");
        densityModeGroup = new ToggleGroup();
        windowModeRadio = new RadioButton("Per-window (fast; values are constant across each window)");
        pixelModeRadio = new RadioButton("Per-pixel (smooth; a window centered on every sample)");
        windowModeRadio.setToggleGroup(densityModeGroup);
        pixelModeRadio.setToggleGroup(densityModeGroup);
        windowModeRadio.setSelected(true);
        windowModeRadio.setTooltip(
                new Tooltip(
                        "One value per window of the grid, so the map is tiled at that granularity: 15 um windows show 15 um cells. Scales to any slide size."));
        pixelModeRadio.setTooltip(
                new Tooltip(
                        "A window centered on each sample point, sampled every 'Output step' microns. Same window size as per-window mode, so the values are comparable; only the spacing differs. Ridge count is not available here."));
        pixelStepSpinner = new Spinner<>(new SpinnerValueFactory.DoubleSpinnerValueFactory(0.0, 1000.0, 0.0, 0.5));
        pixelStepSpinner.setEditable(true);
        pixelStepSpinner.setPrefWidth(110);
        pixelStepSpinner
                .disableProperty()
                .bind(pixelModeRadio.selectedProperty().not());
        pixelStepSpinner.setTooltip(
                new Tooltip(
                        "Microns between samples of the per-pixel map. 0 = automatic: an eighth of the window, made coarser if the map would not fit in half of QuPath's memory. Smaller is smoother and costs more memory, not more compute."));
        HBox pixelStepRow = new HBox(6, new Label("Output step (um, 0 = auto):"), pixelStepSpinner);
        pixelStepRow.setAlignment(Pos.CENTER_LEFT);
        pixelStepRow.setPadding(new Insets(0, 0, 0, 24));
        Label densityModeHelp = new Label("Per-pixel is what you usually want for visualization. Whole slides are\n"
                + "processed in tiles either way; the output step only sets how many\n"
                + "points the finished map holds.");
        densityModeHelp.setStyle("-fx-font-size: 11px; -fx-text-fill: #555;");
        densityModeHelp.setWrapText(true);

        // --- Render style ---
        Label renderLabel = new Label("Render style");
        renderLabel.setStyle("-fx-font-weight: bold;");
        smoothCheck = new CheckBox("Smooth (bilinear interpolation between sample centers)");
        smoothCheck.setSelected(false);
        smoothCheck.setTooltip(
                new Tooltip(
                        "Off: each window's value fills its footprint, so boundaries show. On: values are interpolated between window centers. The stored data is identical."));
        Label renderHelp = new Label("Costs no compute: the choice is stored in the map file and applied when the\n"
                + "overlay or the channels draw it. For more sample points per area, use per-pixel\n"
                + "mode with a smaller output step, or raise the window overlap in the Run dialog.");
        renderHelp.setStyle("-fx-font-size: 11px; -fx-text-fill: #555;");
        renderHelp.setWrapText(true);

        // --- Sidecar location ---
        Label sidecarLabel = new Label("Map file");
        sidecarLabel.setStyle("-fx-font-weight: bold;");
        Label sidecarBody = new Label("Per image, a float32 OME-TIFF with one value per window step is written to\n"
                + "    <project>/fiber-analysis/density-maps/<image>_density.ome.tif\n"
                + "NaN means no data; values are physical (Fiber coverage (%) reads 0..100).\n"
                + "Size: 4 bytes x channels x (width / step) x (height / step) before compression,\n"
                + "e.g. about 8 MB for a 17,000 x 18,000 px slide with a 36 px step and 9 channels.");
        sidecarBody.setStyle("-fx-font-size: 11px; -fx-text-fill: #555;");
        sidecarBody.setWrapText(true);

        // --- Object-density channels (optional) ---
        Label objDensLabel = new Label("Object-density channels (optional)");
        objDensLabel.setStyle("-fx-font-weight: bold;");
        objectDensityCheck = new CheckBox("Also include object-density channels");
        objectDensityCheck.setSelected(false);
        objectDensityCheck.setTooltip(
                new Tooltip(
                        "Add one channel per class selected below: the fraction of the local window covered by any annotation or detection of that class."));
        objectDensityClassesList = new javafx.scene.control.ListView<>();
        objectDensityClassesList.getSelectionModel().setSelectionMode(javafx.scene.control.SelectionMode.MULTIPLE);
        objectDensityClassesList.setPrefHeight(100);
        objectDensityClassesList
                .disableProperty()
                .bind(objectDensityCheck.selectedProperty().not());
        populateObjectDensityClassList(gui != null ? gui.getProject() : null);
        Label objDensHelp = new Label(
                "Ctrl/Shift-click to pick multiple classes. Each adds one channel: 'Object density: <ClassName>'.\n"
                        + "Useful for showing where CollagenAnalysis detections (or any class) accumulate next to\n"
                        + "the fiber-quantity channels above.");
        objDensHelp.setStyle("-fx-font-size: 11px; -fx-text-fill: #555;");
        objDensHelp.setWrapText(true);

        // --- Pixel-positivity channels (optional) ---
        VBox pixPosBox = buildPixelPositivitySection();

        VBox modeBox = new VBox(4, modeLabel, modeChannelsRadio, modeSidecarRadio, modeHelp);
        VBox winBox = new VBox(4, windowLabel, windowHelp);
        VBox densityModeBox =
                new VBox(4, densityModeLabel, windowModeRadio, pixelModeRadio, pixelStepRow, densityModeHelp);
        VBox objDensBox = new VBox(4, objDensLabel, objectDensityCheck, objectDensityClassesList, objDensHelp);
        VBox renderBox = new VBox(4, renderLabel, smoothCheck, renderHelp);
        VBox sideBox = new VBox(4, sidecarLabel, sidecarBody);

        VBox content = new VBox(
                12,
                validationBox,
                regionBox,
                new Separator(),
                modeBox,
                new Separator(),
                winBox,
                new Separator(),
                densityModeBox,
                new Separator(),
                objDensBox,
                new Separator(),
                pixPosBox,
                new Separator(),
                renderBox,
                new Separator(),
                sideBox);
        content.setPadding(new Insets(0));

        ScrollPane scroll = new ScrollPane(content);
        scroll.setFitToWidth(true);
        scroll.setStyle("-fx-background-color: transparent;");
        VBox.setVgrow(scroll, Priority.ALWAYS);

        box.getChildren().addAll(hdr, scroll);
        return box;
    }

    /** @return the window-grid help, naming the Run settings the map uses */
    static String windowGridHelp(
            double windowUm, double overlapPercent, double minCoveragePercent, double minBranchUm) {
        return String.format(
                Locale.ROOT,
                "From your last fiber-analysis Run: %s um windows, %s %% overlap, minimum coverage per"
                        + " window %s %%, minimum branch length %s um. Windows below the minimum coverage are left"
                        + " empty (no data) in the fiber channels, as in the Run's heatmaps; signal density and"
                        + " intensity coherence keep them. Change these in the Run dialog.",
                PixelSizeCheck.um(windowUm),
                PixelSizeCheck.um(overlapPercent),
                PixelSizeCheck.um(minCoveragePercent),
                PixelSizeCheck.um(minBranchUm));
    }

    /**
     * @param segSource the Run's segmentation source preference
     * @return why the map cannot run with it, or null
     */
    static String segSourceProblem(String segSource) {
        if (!"existing".equalsIgnoreCase(segSource)) return null;
        return "Your last fiber-analysis Run used \"Use existing fiber mask\". The density map finds fibers"
                + " itself and cannot use an existing mask, so it would not measure the fibers you chose."
                + " To make a map, open the Run dialog, choose \"Segment within extension\", check its"
                + " settings and click Save defaults; then come back here.";
    }

    /** One pixel-positivity row as typed: the chosen channel (null when none) and the threshold text. */
    record PositivityInput(String channelName, String thresholdText) {}

    /**
     * @param enabled whether pixel-positivity channels are ticked
     * @param rows    the rows, in order
     * @return why the rows cannot run, or null
     */
    static String positivityProblem(boolean enabled, List<PositivityInput> rows) {
        if (!enabled) return null;
        if (rows.isEmpty())
            return "Pixel-positivity channels are ticked but there is no rule. Click \"+ Add row\", or untick"
                    + " the box.";
        for (int i = 0; i < rows.size(); i++) {
            PositivityInput r = rows.get(i);
            String row = "Pixel-positivity row " + (i + 1) + ": ";
            if (r.channelName() == null) return row + "choose a channel.";
            String t = r.thresholdText() == null ? "" : r.thresholdText().trim();
            if (t.isEmpty()) return row + "enter a threshold.";
            if (parseThreshold(t) == null) return row + "the threshold \"" + t + "\" is not a number.";
        }
        return null;
    }

    /** @return the threshold, or null when the text is not a finite number */
    static Double parseThreshold(String text) {
        if (text == null) return null;
        try {
            double v = Double.parseDouble(text.trim());
            return Double.isFinite(v) ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** The "Analyze:" choice, worded as in TME Quant so the two tools read the same. */
    private VBox buildRegionSection() {
        Label hdr = new Label("Analyze:");
        hdr.setStyle("-fx-font-weight: bold;");
        regionGroup = new ToggleGroup();
        regionWholeRadio = new RadioButton(DensityRegion.Mode.WHOLE_IMAGE.label);
        regionSelectedRadio = new RadioButton(DensityRegion.Mode.SELECTED.label);
        regionAnyRadio = new RadioButton(DensityRegion.Mode.ANY_ANNOTATION.label);
        regionClassesRadio = new RadioButton(DensityRegion.Mode.CLASSES.label);
        for (RadioButton rb : List.of(regionWholeRadio, regionSelectedRadio, regionAnyRadio, regionClassesRadio))
            rb.setToggleGroup(regionGroup);
        regionWholeRadio.setTooltip(new Tooltip("Compute every window of each image, ignoring annotations."));
        regionSelectedRadio.setTooltip(new Tooltip("Compute only the windows that touch the area annotations"
                + " selected in the open image. Pick only that image on the left. A re-run finds them again by ID."));
        regionAnyRadio.setTooltip(new Tooltip("Compute only the windows that touch any area annotation of each"
                + " image, whatever its class. Images with no area annotation are skipped."));
        regionClassesRadio.setTooltip(new Tooltip("Compute only the windows that touch area annotations of the"
                + " classes chosen below. Images with no matching annotation are skipped."));
        switch (DensityRegion.Mode.fromCode(
                FiberAnalysisPreferences.densityRegionModeProperty().get())) {
            case SELECTED -> regionSelectedRadio.setSelected(true);
            case ANY_ANNOTATION -> regionAnyRadio.setSelected(true);
            case CLASSES -> regionClassesRadio.setSelected(true);
            default -> regionWholeRadio.setSelected(true);
        }
        regionClassesList = new javafx.scene.control.ListView<>();
        regionClassesList.getSelectionModel().setSelectionMode(javafx.scene.control.SelectionMode.MULTIPLE);
        regionClassesList.setPrefHeight(90);
        regionClassesList
                .disableProperty()
                .bind(regionClassesRadio.selectedProperty().not());
        VBox.setMargin(regionClassesList, new Insets(0, 0, 0, 24));
        regionGroup.selectedToggleProperty().addListener((obs, o, n) -> revalidate());
        regionClassesList.getSelectionModel().getSelectedItems().addListener((javafx.collections.ListChangeListener<
                        String>)
                c -> revalidate());
        Label help = new Label("A limited map keeps the whole-image grid, so it lines up exactly like a whole-image"
                + " map; windows that do not touch the annotations are left empty (no data). Tiles with no"
                + " such window are not read at all, which is where the time is saved. The map file records"
                + " the region.");
        help.setStyle("-fx-font-size: 11px; -fx-text-fill: #555;");
        help.setWrapText(true);
        return new VBox(
                4,
                hdr,
                regionWholeRadio,
                regionSelectedRadio,
                regionAnyRadio,
                regionClassesRadio,
                regionClassesList,
                help);
    }

    private DensityRegion.Mode regionMode() {
        if (regionSelectedRadio != null && regionSelectedRadio.isSelected()) return DensityRegion.Mode.SELECTED;
        if (regionAnyRadio != null && regionAnyRadio.isSelected()) return DensityRegion.Mode.ANY_ANNOTATION;
        if (regionClassesRadio != null && regionClassesRadio.isSelected()) return DensityRegion.Mode.CLASSES;
        return DensityRegion.Mode.WHOLE_IMAGE;
    }

    /** @return the open image's project entry, or null */
    private ProjectImageEntry<BufferedImage> openEntry() {
        Project<BufferedImage> project = gui != null ? gui.getProject() : null;
        ImageData<BufferedImage> data = gui != null ? gui.getImageData() : null;
        return project == null || data == null ? null : project.getEntry(data);
    }

    /**
     * @param mode        the region mode
     * @param picked      images picked to run
     * @param open        the open image, or null
     * @param openName    its name
     * @param selected    area annotations selected in the open image
     * @param classCount  classes chosen
     * @return why the region cannot run, or null
     */
    static <T> String regionProblem(
            DensityRegion.Mode mode, List<T> picked, T open, String openName, int selected, int classCount) {
        switch (mode) {
            case CLASSES:
                return classCount == 0 ? "Choose at least one annotation class to compute inside." : null;
            case SELECTED:
                if (open == null) return "Open the image whose selected annotations the map should cover.";
                if (picked.size() != 1 || picked.get(0) != open)
                    return "'Inside selected annotations' works on the open image only: pick only \""
                            + openName + "\" on the left, or use 'Inside every area annotation' or"
                            + " 'of class' to run several images.";
                return selected == 0 ? "Select one or more area annotations in the open image." : null;
            default:
                return null;
        }
    }

    private int selectedAreaAnnotations() {
        ImageData<BufferedImage> data = gui != null ? gui.getImageData() : null;
        if (data == null) return 0;
        int n = 0;
        for (var o : data.getHierarchy().getSelectionModel().getSelectedObjects())
            if (o.isAnnotation() && o.hasROI() && o.getROI().isArea()) n++;
        return n;
    }

    private HBox buildFooter(Stage dialog) {
        Button cancelBtn = new Button("Cancel");
        cancelBtn.setCancelButton(true);
        cancelBtn.setOnAction(e -> dialog.close());

        runBtn = new Button("Compute density maps");
        runBtn.setDefaultButton(true);
        runBtn.setTooltip(new Tooltip("Tile-stream each selected image and write its map file; with the\n"
                + "channels option, also add each image with its density channels as a new project entry."));
        runBtn.setOnAction(e -> onRun());
        runBtn.setDisable(true);

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox footer = new HBox(8, spacer, cancelBtn, runBtn);
        footer.setAlignment(Pos.CENTER_RIGHT);
        footer.setPadding(new Insets(8, 12, 10, 12));
        return footer;
    }

    private void onRun() {
        Project<BufferedImage> project = gui != null ? gui.getProject() : null;
        if (project == null) {
            UserMessage.error("Fiber density map", "No open project.");
            return;
        }
        List<ImageRow> picked = pickedRows();
        if (picked.isEmpty()) return;
        revalidate();
        if (runBtn.isDisabled()) return;
        PixelSizeCheck sizes = pixelSizes(picked);
        if (sizes.mixed()
                && PixelSizePrompt.ask(
                                runBtn.getScene() == null
                                        ? null
                                        : runBtn.getScene().getWindow(),
                                "Fiber density map",
                                sizes,
                                false,
                                null)
                        == PixelSizePrompt.Choice.CANCEL) return;

        List<ProjectImageEntry<BufferedImage>> entries = new ArrayList<>(picked.size());
        for (ImageRow r : picked) entries.add(r.entry);
        if (!SetupEnvironmentDialog.confirmFirstBuild(
                runBtn.getScene() == null ? null : runBtn.getScene().getWindow(), "Set up and run")) return;

        // v1 reads the persisted segmentation + window prefs (the user's last
        // run from the per-annotation dialog). A follow-up iteration adds
        // controls to this dialog for window size / overlap / channel
        // selection; right now the prefs ARE the source of truth so the user
        // can review the segmentation behaviour in the regular Run dialog
        // before kicking off the whole-slide density compute.
        Double projectThresholdNorm = null;
        String calName = null;
        String thrMethod = FiberAnalysisPreferences.thresholdMethodProperty().get();
        if ("Project Otsu (calibrated)".equals(thrMethod)) {
            calName = FiberAnalysisPreferences.projectCalibrationNameProperty().get();
            if (calName != null && !calName.isBlank()) {
                projectThresholdNorm = FiberAnalysisWorkflow.loadCalibratedThreshold(calName);
            }
            // Python would fall back to Otsu on every tile, silently.
            if (projectThresholdNorm == null) {
                UserMessage.error(
                        "Fiber density map",
                        "The threshold method is Project Otsu, but calibration '" + calName
                                + "' could not be read. Choose a calibration in the Run dialog, or another"
                                + " threshold method.");
                return;
            }
            String mismatch = CalibrationCheck.mismatch(
                    calName,
                    FiberAnalysisWorkflow.resolveProjectDir(),
                    CalibrationCheck.Target.segmentation(
                            FiberAnalysisPreferences.internalChannelProperty().get(),
                            FiberAnalysisPreferences.ridgeFilterProperty().get(),
                            FiberAnalysisPreferences.invertIntensityProperty().get(),
                            FiberAnalysisPreferences.rollingBallRadiusUmProperty()
                                    .get(),
                            FiberAnalysisPreferences.ignoreAboveGrayProperty().get(),
                            FiberAnalysisPreferences.sigmaMinProperty().get(),
                            FiberAnalysisPreferences.sigmaMaxProperty().get(),
                            FiberAnalysisPreferences.sigmaStepProperty().get()));
            if (mismatch != null) {
                UserMessage.error("Fiber density map", mismatch);
                return;
            }
            // Always submit lowercase canonical method name to the Python side.
            thrMethod = "project_otsu";
        } else {
            thrMethod = thrMethod.toLowerCase(Locale.ROOT);
        }

        boolean channelsMode = modeChannelsRadio != null && modeChannelsRadio.isSelected();

        materializePositivityRows();

        FiberDensityMapWorkflow.DensityMapJobSpec spec = new FiberDensityMapWorkflow.DensityMapJobSpec(
                FiberAnalysisPreferences.windowSizeUmProperty().get(),
                FiberAnalysisPreferences.windowOverlapPercentProperty().get(),
                FiberAnalysisPreferences.internalChannelProperty().get(),
                thrMethod,
                FiberAnalysisPreferences.manualThresholdProperty().get(),
                FiberAnalysisPreferences.manualResponseThresholdProperty().get(),
                FiberAnalysisPreferences.ridgeFilterProperty().get(),
                FiberAnalysisPreferences.sigmaMinProperty().get(),
                FiberAnalysisPreferences.sigmaMaxProperty().get(),
                FiberAnalysisPreferences.sigmaStepProperty().get(),
                FiberAnalysisPreferences.minFiberAreaUm2Property().get(),
                FiberAnalysisPreferences.invertIntensityProperty().get(),
                FiberAnalysisPreferences.rollingBallRadiusUmProperty().get(),
                projectThresholdNorm,
                smoothCheck != null && smoothCheck.isSelected(),
                pixelModeRadio != null && pixelModeRadio.isSelected() ? "pixel" : "window",
                pixelStepSpinner != null ? pixelStepSpinner.getValue() : 0.0,
                objectDensityCheck != null && objectDensityCheck.isSelected(),
                objectDensityCheck != null && objectDensityCheck.isSelected()
                        ? new ArrayList<>(
                                objectDensityClassesList.getSelectionModel().getSelectedItems())
                        : java.util.Collections.emptyList(),
                pixelPositivityCheck != null && pixelPositivityCheck.isSelected(),
                pixelPositivityCheck != null && pixelPositivityCheck.isSelected()
                        ? new ArrayList<>(pixelPositivityRows)
                        : java.util.Collections.emptyList());
        if (projectThresholdNorm != null)
            spec = spec.withRunThreshold(projectThresholdNorm, "calibration '" + calName + "'");
        spec = spec.withRunWindowRules(
                        FiberAnalysisPreferences.minWindowCoveragePercentProperty()
                                .get(),
                        FiberAnalysisPreferences.minBranchUmProperty().get())
                .withOutputMode(
                        channelsMode
                                ? FiberDensityMapWorkflow.DensityMapJobSpec.OUTPUT_CHANNELS
                                : FiberDensityMapWorkflow.DensityMapJobSpec.OUTPUT_MAP_FILE)
                .withIgnoreAbove(
                        FiberAnalysisPreferences.ignoreAboveGrayProperty().get());
        DensityRegion region = buildRegion();
        if (region == null) return;
        spec = spec.withRegion(region);
        FiberAnalysisPreferences.densityRegionModeProperty().set(region.mode.code);
        if (region.mode == DensityRegion.Mode.CLASSES)
            FiberAnalysisPreferences.densityRegionClassesProperty().set(String.join(",", region.classes));
        if (!region.isWholeImage() && !saveOpenImageIfNeeded(entries)) return;
        logger.info(
                "Project density map: dispatching {} image(s), mode={}, region={}",
                entries.size(),
                channelsMode ? "Channels" : "Sidecar",
                region.describe());

        // The workflow adds each channels entry as soon as its map is written; afterwards show
        // them, and open the current image's if this run wrote its map.
        java.util.function.Consumer<List<ProjectImageEntry<BufferedImage>>> onComplete = null;
        if (channelsMode && gui != null) {
            final QuPathGUI guiRef = gui;
            final Project<BufferedImage> projectRef = project;
            onComplete = made -> {
                guiRef.refreshProject();
                ImageData<BufferedImage> current = guiRef.getImageData();
                ProjectImageEntry<BufferedImage> toOpen = channelsEntryToOpen(
                        made,
                        current == null ? null : projectRef.getEntry(current),
                        e -> DensityChannelAttacher.findChannelsEntry(
                                projectRef, e, DensitySidecar.sidecarPathFor(projectRef, e)));
                if (toOpen != null) guiRef.openImageEntry(toOpen);
            };
        }

        new FiberDensityMapWorkflow().runForEntries(spec, entries, project, gui, onComplete);
    }

    /**
     * @param made    images whose map this run wrote
     * @param current the open image's entry, or null
     * @param finder  an image's channels entry, or null
     * @return the channels entry to open: the open image's, only when this run wrote its map
     */
    static <T> T channelsEntryToOpen(List<T> made, T current, java.util.function.Function<T, T> finder) {
        if (current == null || !made.contains(current)) return null;
        return finder.apply(current);
    }

    /** @return the dialog's region, or null when it cannot be built (the user was told why) */
    private DensityRegion buildRegion() {
        try {
            return switch (regionMode()) {
                case SELECTED ->
                    DensityRegion.selected(gui.getImageData()
                            .getHierarchy()
                            .getSelectionModel()
                            .getSelectedObjects());
                case ANY_ANNOTATION -> DensityRegion.anyAnnotation();
                case CLASSES ->
                    DensityRegion.ofClasses(new ArrayList<>(
                            regionClassesList.getSelectionModel().getSelectedItems()));
                default -> DensityRegion.wholeImage();
            };
        } catch (IllegalArgumentException | NullPointerException e) {
            UserMessage.error("Fiber density map", e.getMessage() == null ? "No image is open." : e.getMessage());
            return null;
        }
    }

    /**
     * The run reads each image's saved objects, so unsaved annotations in the open image would be missed.
     *
     * @return false when the user cancelled
     */
    private boolean saveOpenImageIfNeeded(List<ProjectImageEntry<BufferedImage>> entries) {
        ImageData<BufferedImage> data = gui != null ? gui.getImageData() : null;
        ProjectImageEntry<BufferedImage> open = openEntry();
        if (data == null || open == null || !entries.contains(open) || !data.isChanged()) return true;
        var answer = Dialogs.showYesNoCancelDialog(
                "Fiber density map",
                "The open image has unsaved changes, and the map reads the saved annotations."
                        + " Save the image now?\n\nNo runs on the last saved annotations.");
        if (answer == null || answer == javafx.scene.control.ButtonType.CANCEL) return false;
        if (answer == javafx.scene.control.ButtonType.YES) {
            try {
                open.saveImageData(data);
            } catch (java.io.IOException e) {
                UserMessage.error("Fiber density map", "Could not save the image: " + e.getMessage());
                return false;
            }
        }
        return true;
    }

    // ---------- validation ----------

    private void revalidate() {
        if (runBtn == null) return; // still building the dialog
        List<ImageRow> picked = pickedRows();
        boolean channelsMode = modeChannelsRadio != null && modeChannelsRadio.isSelected();

        ValidationResult v = validate(picked, channelsMode);
        String setupProblem =
                segSourceProblem(FiberAnalysisPreferences.segSourceProperty().get());
        if (setupProblem == null) setupProblem = positivityProblem(positivityEnabled(), positivityInputs());
        if (setupProblem != null) v = ValidationResult.error(setupProblem);
        if (v.severity != Severity.ERROR) {
            List<ProjectImageEntry<BufferedImage>> entries = new ArrayList<>();
            for (ImageRow r : picked) entries.add(r.entry);
            ProjectImageEntry<BufferedImage> open = openEntry();
            String problem = regionProblem(
                    regionMode(),
                    entries,
                    open,
                    open == null ? null : open.getImageName(),
                    selectedAreaAnnotations(),
                    regionClassesList == null
                            ? 0
                            : regionClassesList
                                    .getSelectionModel()
                                    .getSelectedItems()
                                    .size());
            if (problem != null) v = ValidationResult.error(problem);
        }
        applyValidation(v);
    }

    static ValidationResult validate(List<ImageRow> picked, boolean channelsMode) {
        if (picked.isEmpty()) {
            return ValidationResult.warn("Select one or more images on the left to compute a density map.");
        }

        // Pending = some rows still loading. Treat as blocking so the user
        // doesn't kick off a run on stale meta.
        boolean pending = picked.stream().anyMatch(r -> r.getMeta() == null);
        if (pending) {
            return ValidationResult.warn(
                    "Reading image metadata for the selected images. Validation will refresh as it completes...");
        }

        // Cal first: missing calibration blocks every mode.
        List<ImageRow> uncalibrated = new ArrayList<>();
        for (ImageRow r : picked) {
            ImageMeta m = r.getMeta();
            if (m == null || !m.hasPixelCalibration) {
                uncalibrated.add(r);
            }
        }
        if (!uncalibrated.isEmpty()) {
            return ValidationResult.error("Cannot run: "
                    + uncalibrated.size()
                    + " selected image"
                    + (uncalibrated.size() == 1 ? " has" : "s have")
                    + " no pixel calibration. "
                    + "Set the pixel size in QuPath (Image > Set image type / properties) "
                    + "or remove "
                    + (uncalibrated.size() == 1 ? "it" : "them")
                    + " from the selection.\n"
                    + "Affected: "
                    + summariseNames(uncalibrated));
        }

        String n = picked.size() + " image" + (picked.size() == 1 ? "" : "s");
        PixelSizeCheck check = pixelSizes(picked);
        if (check.mixed()) {
            return ValidationResult.warn("Ready to run on " + n + ", but they have different pixel sizes:\n"
                    + check.describe() + "\n" + PixelSizePrompt.WHY
                    + " The density map reads each image at full resolution, so it cannot bring them to one size.");
        }
        return ValidationResult.ok(
                channelsMode
                        ? "Ready to run on " + n + ". Each also gets a new project entry with its density channels."
                        : "Ready to run on " + n + ". The images are not changed.");
    }

    /** @return the selected images' pixel sizes */
    static PixelSizeCheck pixelSizes(List<ImageRow> picked) {
        List<PixelSizeCheck.Image> images = new ArrayList<>();
        for (ImageRow r : picked) {
            ImageMeta m = r.getMeta();
            images.add(new PixelSizeCheck.Image(r.getName(), m == null ? Double.NaN : m.pixelUm));
        }
        return PixelSizeCheck.of(images, 1.0);
    }

    private void applyValidation(ValidationResult v) {
        validationBanner.setText(v.message);
        switch (v.severity) {
            case OK -> validationBox.setStyle(okBannerStyle());
            case WARN -> validationBox.setStyle(warnBannerStyle());
            case ERROR -> validationBox.setStyle(errorBannerStyle());
        }
        runBtn.setDisable(v.severity == Severity.ERROR || v.severity == Severity.WARN_NO_RUN);
    }

    private List<ImageRow> pickedRows() {
        List<ImageRow> out = new ArrayList<>();
        for (ImageRow r : rows) {
            if (r.selectedProperty().get()) out.add(r);
        }
        return out;
    }

    private static String summariseNames(List<ImageRow> rows) {
        if (rows.isEmpty()) return "";
        int show = Math.min(3, rows.size());
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < show; i++) {
            if (i > 0) sb.append(", ");
            sb.append('"').append(rows.get(i).getName()).append('"');
        }
        if (rows.size() > show) {
            sb.append(", and ").append(rows.size() - show).append(" more");
        }
        return sb.toString();
    }

    // ---------- object-density class enumeration ----------

    /**
     * Walk every project image's hierarchy on a background thread and
     * collect the set of PathClass names actually attached to annotations
     * or detections. Updates {@code objectDensityClassesList} on the FX
     * thread. We avoid the project's class-manager directly because the
     * class manager often holds defaults the user has not actually
     * applied -- we only want classes that exist somewhere in the
     * hierarchy.
     */
    private void populateObjectDensityClassList(Project<BufferedImage> project) {
        if (project == null) return;
        Thread t = new Thread(
                () -> {
                    Set<String> seen = new java.util.TreeSet<>();
                    Set<String> annotationClasses = new java.util.TreeSet<>();
                    for (ProjectImageEntry<BufferedImage> entry : project.getImageList()) {
                        if (Thread.currentThread().isInterrupted()) return;
                        try {
                            var hierarchy = entry.readHierarchy();
                            if (hierarchy == null) continue;
                            for (qupath.lib.objects.PathObject po : hierarchy.getAnnotationObjects()) {
                                qupath.lib.objects.classes.PathClass pc = po.getPathClass();
                                if (pc != null) seen.add(pc.toString());
                                if (po.hasROI() && po.getROI().isArea())
                                    annotationClasses.add(AnnotationClassFilter.displayName(pc));
                            }
                            for (qupath.lib.objects.PathObject po : hierarchy.getDetectionObjects()) {
                                qupath.lib.objects.classes.PathClass pc = po.getPathClass();
                                if (pc != null) seen.add(pc.toString());
                            }
                        } catch (Exception ex) {
                            logger.debug("Could not read hierarchy for {}: {}", entry.getImageName(), ex.getMessage());
                        }
                    }
                    List<String> names = new ArrayList<>(seen);
                    List<String> regionNames = new ArrayList<>(annotationClasses);
                    Platform.runLater(() -> {
                        objectDensityClassesList.getItems().setAll(names);
                        if (regionClassesList == null) return;
                        regionClassesList.getItems().setAll(regionNames);
                        Set<String> saved =
                                AnnotationClassFilter.parse(FiberAnalysisPreferences.densityRegionClassesProperty()
                                        .get());
                        for (String n : regionNames)
                            if (saved.contains(n))
                                regionClassesList.getSelectionModel().select(n);
                        revalidate();
                    });
                },
                "Density-ObjectClass-Scanner");
        t.setDaemon(true);
        t.start();
    }

    // ---------- pixel-positivity channel section ----------

    /** Immutable label+index pair; toString drives the ChoiceBox display. */
    private static final class ChannelChoice {
        final int index;
        final String name;

        ChannelChoice(int index, String name) {
            this.index = index;
            this.name = PixelPositivityComputer.displayName(name, index);
        }

        @Override
        public String toString() {
            return "[" + index + "] " + name;
        }
    }

    /**
     * One editable row: channel choice + op choice + threshold field + remove
     * button. Materialised into a {@link PixelPositivitySpec} at submit time
     * so we do not have to keep the underlying model in sync on every keystroke.
     */
    private final class PositivityRowUi {
        final javafx.scene.control.ChoiceBox<ChannelChoice> channelBox = new javafx.scene.control.ChoiceBox<>();
        final javafx.scene.control.ChoiceBox<String> opBox = new javafx.scene.control.ChoiceBox<>();
        final javafx.scene.control.TextField thresholdField = new javafx.scene.control.TextField();
        final javafx.scene.control.Button removeBtn = new javafx.scene.control.Button("X");
        final HBox row;

        PositivityRowUi() {
            channelBox.getItems().setAll(pixelPositivityChannels);
            if (!pixelPositivityChannels.isEmpty()) {
                channelBox.getSelectionModel().selectFirst();
            }
            channelBox.setPrefWidth(220);

            opBox.getItems().addAll(">", "<");
            opBox.getSelectionModel().selectFirst();
            opBox.setPrefWidth(60);

            thresholdField.setPromptText("Threshold");
            thresholdField.setPrefWidth(90);

            removeBtn.setTooltip(new Tooltip("Remove this positivity rule."));

            row = new HBox(6, new Label("Channel"), channelBox, opBox, thresholdField, removeBtn);
            row.setAlignment(Pos.CENTER_LEFT);

            removeBtn.setOnAction(e -> {
                pixelPositivityRowUis.remove(this);
                pixelPositivityRowsBox.getChildren().remove(row);
                revalidate();
            });
            channelBox.valueProperty().addListener((obs, o, n) -> revalidate());
            thresholdField.textProperty().addListener((obs, o, n) -> revalidate());
        }

        PositivityInput input() {
            ChannelChoice ch = channelBox.getSelectionModel().getSelectedItem();
            return new PositivityInput(ch == null ? null : ch.name, thresholdField.getText());
        }

        /** @return the row as a rule, or null when it is incomplete (revalidate blocks the run then) */
        PixelPositivitySpec toSpec() {
            ChannelChoice ch = channelBox.getSelectionModel().getSelectedItem();
            Double thr = parseThreshold(thresholdField.getText());
            if (ch == null || thr == null) return null;
            String op = "<".equals(opBox.getSelectionModel().getSelectedItem())
                    ? PixelPositivitySpec.OP_LT
                    : PixelPositivitySpec.OP_GT;
            return new PixelPositivitySpec(ch.index, ch.name, op, thr);
        }
    }

    private boolean positivityEnabled() {
        return pixelPositivityCheck != null && pixelPositivityCheck.isSelected();
    }

    private List<PositivityInput> positivityInputs() {
        List<PositivityInput> out = new ArrayList<>();
        for (PositivityRowUi ui : pixelPositivityRowUis) out.add(ui.input());
        return out;
    }

    /**
     * Build the "Pixel-positivity channels" section: checkbox, column of
     * rules, "+ Add row" button, help text. Called once from {@code show()}.
     */
    private VBox buildPixelPositivitySection() {
        Label header = new Label("Pixel-positivity channels (optional)");
        header.setStyle("-fx-font-weight: bold;");

        pixelPositivityCheck = new CheckBox("Also include pixel-positivity channels");
        pixelPositivityCheck.setSelected(false);
        pixelPositivityCheck.selectedProperty().addListener((obs, o, n) -> revalidate());
        pixelPositivityCheck.setTooltip(new Tooltip("For each row below, add one density channel to the sidecar.\n"
                + "Per pixel: fraction of the local window where the row's source-channel value\n"
                + "meets the threshold rule. Same window-size knob as the fiber channels, so\n"
                + "densities are directly comparable."));

        pixelPositivityRowsBox = new VBox(4);
        pixelPositivityRowsBox
                .disableProperty()
                .bind(pixelPositivityCheck.selectedProperty().not());

        Button addBtn = new Button("+ Add row");
        addBtn.disableProperty().bind(pixelPositivityCheck.selectedProperty().not());
        addBtn.setOnAction(e -> addPositivityRow());
        addBtn.setTooltip(new Tooltip("Add another positivity rule. Each row becomes one output channel."));

        Label help =
                new Label("Each row adds one channel: 'Pixel positive: <ch> > <thr>'. The channel list comes from\n"
                        + "the open image (or the first project image when none is open), and each image is\n"
                        + "measured on the channel of that NAME, wherever it sits; an image without it fails\n"
                        + "with a message. Thresholds are on raw sample values -- 0..255 for 8-bit, 0..65535\n"
                        + "for uint16 fluorescence, etc.");
        help.setStyle("-fx-font-size: 11px; -fx-text-fill: #555;");
        help.setWrapText(true);

        populatePositivityChannelChoices();

        VBox box = new VBox(4, header, pixelPositivityCheck, pixelPositivityRowsBox, addBtn, help);
        return box;
    }

    private void addPositivityRow() {
        PositivityRowUi ui = new PositivityRowUi();
        pixelPositivityRowUis.add(ui);
        pixelPositivityRowsBox.getChildren().add(ui.row);
        revalidate();
    }

    /**
     * Populate the row-level channel dropdowns from the current image (or the
     * first project image as fallback). Runs synchronously; the server open
     * is cheap for a project entry and we only need the channel metadata.
     */
    private void populatePositivityChannelChoices() {
        pixelPositivityChannels.clear();
        ImageServer<BufferedImage> server = null;
        try {
            if (gui != null && gui.getImageData() != null) {
                server = gui.getImageData().getServer();
            } else if (gui != null && gui.getProject() != null) {
                for (ProjectImageEntry<BufferedImage> entry : gui.getProject().getImageList()) {
                    try (ImageServer<BufferedImage> s = entry.readImageData().getServer()) {
                        server = s;
                        break;
                    } catch (Exception ignore) {
                        // Try the next entry.
                    }
                }
            }
        } catch (Exception ex) {
            logger.debug("Could not resolve a project server for positivity channels: {}", ex.getMessage());
        }
        if (server != null) {
            List<qupath.lib.images.servers.ImageChannel> chs =
                    server.getMetadata().getChannels();
            for (int i = 0; i < chs.size(); i++) {
                pixelPositivityChannels.add(new ChannelChoice(i, chs.get(i).getName()));
            }
        }
    }

    /** Reads the rows into {@link #pixelPositivityRows}; {@link #revalidate()} has refused incomplete rows. */
    private void materializePositivityRows() {
        pixelPositivityRows.clear();
        for (PositivityRowUi ui : pixelPositivityRowUis) {
            PixelPositivitySpec s = ui.toSpec();
            if (s != null) pixelPositivityRows.add(s);
        }
    }

    // ---------- background pixel-type detector ----------

    private void runMetaPopulator(Project<BufferedImage> project) {
        Thread t = new Thread(
                () -> {
                    for (ImageRow row : rows) {
                        if (Thread.currentThread().isInterrupted()) return;
                        ProjectImageEntry<BufferedImage> entry = row.entry;
                        String key = entry.getID();
                        ImageMeta m = metaCache.get(key);
                        if (m == null) {
                            m = readMeta(entry);
                            metaCache.put(key, m);
                        }
                        final ImageMeta fm = m;
                        Platform.runLater(() -> {
                            row.setMeta(fm);
                            revalidate();
                        });
                    }
                },
                "FiberDensityMap-MetaPopulator");
        t.setDaemon(true);
        t.start();
    }

    private static ImageMeta readMeta(ProjectImageEntry<BufferedImage> entry) {
        try (OpenedImages opened = new OpenedImages()) {
            ImageData<BufferedImage> data = opened.read(entry);
            ImageServer<BufferedImage> server = data.getServer();
            ImageServerMetadata md = server.getMetadata();
            PixelCalibration cal = server.getPixelCalibration();
            return new ImageMeta(
                    server.getPixelType(),
                    server.isRGB(),
                    md.getWidth(),
                    md.getHeight(),
                    cal != null && cal.hasPixelSizeMicrons(),
                    cal != null && cal.hasPixelSizeMicrons() ? cal.getAveragedPixelSizeMicrons() : Double.NaN);
        } catch (Exception ex) {
            logger.warn("Could not read meta for entry {}: {}", entry.getImageName(), ex.getMessage());
            return ImageMeta.unknown();
        }
    }

    // ---------- banner styles ----------

    private static String emptyBannerStyle() {
        return "-fx-background-color: #f4f4f4; -fx-border-color: #ccc; -fx-border-radius: 4;"
                + " -fx-background-radius: 4;";
    }

    private static String okBannerStyle() {
        return "-fx-background-color: #e7f6e7; -fx-border-color: #4a9a4a; -fx-border-radius: 4;"
                + " -fx-background-radius: 4;";
    }

    private static String warnBannerStyle() {
        return "-fx-background-color: #fff5d6; -fx-border-color: #d4a82a; -fx-border-radius: 4;"
                + " -fx-background-radius: 4;";
    }

    private static String errorBannerStyle() {
        return "-fx-background-color: #fce0dc; -fx-border-color: #b04020; -fx-border-radius: 4;"
                + " -fx-background-radius: 4;";
    }

    // ---------- data classes ----------

    /**
     * One row in the image-picker table. Pixel-type / dimension / calibration
     * info populates asynchronously from the background populator; until then
     * those fields read {@code "..."} and the row is treated as "pending" by
     * the validator (which gates the Run button until every selected row has
     * meta loaded).
     */
    public static final class ImageRow {
        private final ProjectImageEntry<BufferedImage> entry;
        private final SimpleBooleanProperty selected = new SimpleBooleanProperty(false);
        private final SimpleStringProperty name;
        private final SimpleStringProperty pixelTypeText = new SimpleStringProperty("...");
        private final SimpleStringProperty dimensionsText = new SimpleStringProperty("...");
        private final SimpleStringProperty calibrationText = new SimpleStringProperty("...");
        private ImageMeta meta; // null until populator runs

        public ImageRow(ProjectImageEntry<BufferedImage> entry) {
            this.entry = entry;
            this.name = new SimpleStringProperty(entry.getImageName());
        }

        public SimpleBooleanProperty selectedProperty() {
            return selected;
        }

        public String getName() {
            return name.get();
        }

        public SimpleStringProperty nameProperty() {
            return name;
        }

        public String getPixelTypeText() {
            return pixelTypeText.get();
        }

        public SimpleStringProperty pixelTypeTextProperty() {
            return pixelTypeText;
        }

        public String getDimensionsText() {
            return dimensionsText.get();
        }

        public SimpleStringProperty dimensionsTextProperty() {
            return dimensionsText;
        }

        public String getCalibrationText() {
            return calibrationText.get();
        }

        public SimpleStringProperty calibrationTextProperty() {
            return calibrationText;
        }

        public ImageMeta getMeta() {
            return meta;
        }

        void setMeta(ImageMeta m) {
            this.meta = m;
            if (m == null || m == ImageMeta.UNKNOWN) {
                pixelTypeText.set("unknown");
                dimensionsText.set("unknown");
                calibrationText.set("unknown");
            } else {
                pixelTypeText.set(m.isRGB ? "uint8 RGB" : (m.pixelType != null ? m.pixelType.toString() : "?"));
                dimensionsText.set(String.format("%d x %d", m.width, m.height));
                calibrationText.set(m.hasPixelCalibration ? PixelSizeCheck.um(m.pixelUm) + " um/px" : "No");
            }
        }
    }

    /** Cached pixel-type / dimensions / calibration summary for a project entry. */
    public static final class ImageMeta {
        public final PixelType pixelType;
        public final boolean isRGB;
        public final int width;
        public final int height;
        public final boolean hasPixelCalibration;
        /** Pixel size in microns, NaN when the image has none. */
        public final double pixelUm;

        public ImageMeta(
                PixelType pixelType,
                boolean isRGB,
                int width,
                int height,
                boolean hasPixelCalibration,
                double pixelUm) {
            this.pixelType = pixelType;
            this.isRGB = isRGB;
            this.width = width;
            this.height = height;
            this.hasPixelCalibration = hasPixelCalibration;
            this.pixelUm = pixelUm;
        }

        public static final ImageMeta UNKNOWN = new ImageMeta(null, false, 0, 0, false, Double.NaN);

        public static ImageMeta unknown() {
            return UNKNOWN;
        }
    }

    /** Validation severity. WARN_NO_RUN is reserved for future "pending" states. */
    public enum Severity {
        OK,
        WARN,
        WARN_NO_RUN,
        ERROR
    }

    public static final class ValidationResult {
        public final Severity severity;
        public final String message;

        private ValidationResult(Severity severity, String message) {
            this.severity = severity;
            this.message = message;
        }

        public static ValidationResult ok(String message) {
            return new ValidationResult(Severity.OK, message);
        }

        public static ValidationResult warn(String message) {
            return new ValidationResult(Severity.WARN, message);
        }

        public static ValidationResult error(String message) {
            return new ValidationResult(Severity.ERROR, message);
        }
    }
}
