/*
 * Copyright 2026 Mike Nelson and contributors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package qupath.ext.fiberanalysis.ui;

import java.nio.file.Path;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.Window;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import qupath.ext.fiberanalysis.preferences.FiberAnalysisPreferences;
import qupath.ext.fiberanalysis.service.ApposeEnvLocation;
import qupath.ext.fiberanalysis.service.ApposeFiberService;

/**
 * Minimal setup/rebuild dialog for the Fiber Analysis Appose environment.
 *
 * <p>Shows where the environment is built (changeable before the first
 * download), its status (built / not built) and a "Rebuild environment"
 * button. Rebuild = shut down the running Python service, delete the on-disk
 * env directory, and re-run {@code initialize()} which will re-extract
 * fiberlib and run {@code pixi install}.
 *
 * <p>This is the simpler of the two dialog patterns called for in the spec.
 * If a richer wizard is needed later, model it on
 * {@code qupath.ext.ppm.ui.SetupEnvironmentDialog}.
 */
public class SetupEnvironmentDialog {

    private static final Logger logger = LoggerFactory.getLogger(SetupEnvironmentDialog.class);

    /** What a first build puts on disk, as measured on Linux. */
    private static final String ENV_SIZE = "about 730 MB on disk on Linux";

    private final Stage stage;
    private final Label statusLabel = new Label();
    private final Label runningNote = new Label();
    private final Node locationRow;
    private final ProgressBar progressBar = new ProgressBar();
    private final Button buildButton = new Button("Build environment");
    private final Button rebuildButton = new Button("Rebuild environment");
    private final Button closeButton = new Button("Close");

    public SetupEnvironmentDialog(Window owner) {
        this.stage = new Stage();
        stage.setTitle("Fiber Analysis Environment");
        stage.initModality(Modality.NONE);
        if (owner != null) {
            stage.initOwner(owner);
        }
        stage.setResizable(false);

        progressBar.setPrefWidth(400);
        progressBar.setVisible(false);
        progressBar.setProgress(-1); // indeterminate when shown

        Label header = new Label("Fiber Analysis Python environment");
        header.setStyle("-fx-font-weight: bold; -fx-font-size: 13px;");

        Label locationHeader = new Label("Builds in a folder inside:");
        locationRow = ApposeEnvLocation.locationRow(
                stage,
                FiberAnalysisPreferences::getEnvBaseDir,
                FiberAnalysisPreferences::setEnvBaseDir,
                this::refreshStatus);
        runningNote.setWrapText(true);
        runningNote.setMaxWidth(420);
        runningNote.setStyle("-fx-text-fill: gray; -fx-font-size: 11px;");
        runningNote.managedProperty().bind(runningNote.textProperty().isNotEmpty());
        runningNote.visibleProperty().bind(runningNote.managedProperty());

        statusLabel.setStyle("-fx-text-fill: #444; -fx-font-size: 12px;");
        statusLabel.setWrapText(true);
        statusLabel.setMaxWidth(420);

        buildButton.setOnAction(e -> runBuild(false));
        buildButton.setTooltip(new Tooltip("Download and install the Python environment (" + ENV_SIZE + ")."));
        rebuildButton.setOnAction(e -> confirmAndRebuild());
        rebuildButton.setTooltip(new Tooltip("Delete the environment at the location above and install it again."));
        closeButton.setOnAction(e -> stage.close());

        HBox buttons = new HBox(8, buildButton, rebuildButton, closeButton);
        buttons.setAlignment(Pos.CENTER_RIGHT);

        VBox root = new VBox(
                10, header, new VBox(4, locationHeader, locationRow, runningNote), statusLabel, progressBar, buttons);
        root.setPadding(new Insets(16));
        root.setPrefWidth(460);

        refreshStatus();
        Scene scene = new Scene(root);
        stage.setScene(scene);
    }

    public void show() {
        stage.show();
        stage.toFront();
    }

    /**
     * Asks before a build started from outside this window, when no environment is built yet.
     * Call on the FX thread.
     *
     * @param owner window that owns the question
     * @param buildLabel text of the button that builds, e.g. "Set up and run"
     * @return true when an environment is already built or the user chose to build; false to stop
     */
    public static boolean confirmFirstBuild(Window owner, String buildLabel) {
        if (ApposeFiberService.getInstance().isAvailable() || ApposeFiberService.isEnvironmentBuilt()) {
            return true;
        }
        boolean build = ApposeEnvLocation.confirmFirstBuild(
                owner,
                FiberAnalysisPreferences::getEnvBaseDir,
                FiberAnalysisPreferences::setEnvBaseDir,
                ENV_SIZE,
                buildLabel);
        if (!build) {
            logger.info("Python environment setup canceled; nothing was built");
        }
        return build;
    }

    private void refreshStatus() {
        Path configured = ApposeFiberService.configuredEnvironmentPath();
        Path running = ApposeFiberService.getEnvironmentPath();
        runningNote.setText(
                running.equals(configured)
                        ? ""
                        : "Running now from " + running + " until Rebuild environment or a QuPath restart."
                                + " Rebuild environment builds at the location above and leaves that one in place.");
        boolean built = ApposeFiberService.isEnvironmentBuilt();
        statusLabel.setText(
                built
                        ? "Status: environment appears built. Click Rebuild to force a clean rebuild."
                        : "Status: environment NOT built yet. Click Build to download dependencies "
                                + "(this can take several minutes the first time).");
        buildButton.setDisable(built);
    }

    /**
     * The Rebuild button: refused while an analysis runs, and confirmed, because it deletes
     * the environment and stops the Python worker.
     */
    private void confirmAndRebuild() {
        ApposeFiberService svc = ApposeFiberService.getInstance();
        if (refusedWhileBusy(svc)) {
            return;
        }
        boolean confirmed = qupath.fx.dialogs.Dialogs.showConfirmDialog(
                "Fiber Analysis - Rebuild Environment",
                "Rebuild stops the Python worker, deletes the environment at\n\n    "
                        + ApposeFiberService.getEnvironmentPath()
                        + "\n\nand downloads it again (" + ENV_SIZE + "). Continue?");
        if (!confirmed || refusedWhileBusy(svc)) {
            return;
        }
        runBuild(true);
    }

    /**
     * Says why the environment cannot be rebuilt now, when an analysis is running.
     *
     * @return true when the rebuild was refused
     */
    private boolean refusedWhileBusy(ApposeFiberService svc) {
        String refusal = qupath.ext.fiberanalysis.service.ApposeActivity.refusal(
                "rebuild the Fiber Analysis Python environment", svc.getBusyScript());
        if (refusal == null) {
            return false;
        }
        logger.warn(refusal);
        statusLabel.setText(refusal);
        return true;
    }

    private void runBuild(boolean forceRebuild) {
        locationRow.setDisable(true);
        buildButton.setDisable(true);
        rebuildButton.setDisable(true);
        closeButton.setDisable(true);
        progressBar.setVisible(true);

        Thread t = new Thread(
                () -> {
                    try {
                        ApposeFiberService svc = ApposeFiberService.getInstance();
                        if (forceRebuild) {
                            updateStatus("Shutting down running Python service...");
                            svc.shutdown();
                            updateStatus("Deleting on-disk environment...");
                            svc.deleteEnvironment();
                        }
                        svc.initialize(this::updateStatus);
                        Platform.runLater(() -> {
                            locationRow.setDisable(false);
                            refreshStatus();
                            statusLabel.setText("Setup complete. fiberlib " + svc.getInstalledFiberlibVersion());
                            progressBar.setVisible(false);
                            rebuildButton.setDisable(false);
                            closeButton.setDisable(false);
                        });
                    } catch (Exception ex) {
                        logger.error("Setup failed", ex);
                        Platform.runLater(() -> {
                            locationRow.setDisable(false);
                            statusLabel.setText("Setup failed: " + ex.getMessage());
                            progressBar.setVisible(false);
                            buildButton.setDisable(false);
                            rebuildButton.setDisable(false);
                            closeButton.setDisable(false);
                        });
                    }
                },
                "FiberAnalysis-Setup");
        t.setDaemon(true);
        t.start();
    }

    private void updateStatus(String msg) {
        Platform.runLater(() -> statusLabel.setText(msg));
    }
}
