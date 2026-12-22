/*
 * Copyright 2026 Mike Nelson and contributors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Adapted from qupath-extension-ppm/src/main/java/qupath/ext/ppm/ui/PythonConsoleWindow.java.
 * PPM is GPL-3.0, not Apache-2.0 as this note used to say; every PPM commit is by
 * the author of this copy, who releases it here under Apache-2.0. Behavior is
 * identical except for the window title; if you fix a bug here please mirror it
 * to PPM, QP-CAT and the DL pixel classifier, which share this idiom.
 */
package qupath.ext.fiberanalysis.ui;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.TextArea;
import javafx.scene.control.ToolBar;
import javafx.scene.layout.BorderPane;
import javafx.scene.text.Font;
import javafx.stage.FileChooser;
import javafx.stage.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import qupath.lib.gui.QuPathGUI;

/**
 * Singleton JavaFX window displaying live Python process output from the
 * fiber-analysis Appose service.
 *
 * <p>Messages are buffered from the moment {@link #appendMessage(String)} is
 * first called, even before the window is created or shown. When the user opens
 * the console, all buffered history is immediately visible.
 *
 * <p>Thread safety: {@link #appendMessage(String)} can be called from any
 * thread. Messages are queued in a lock-free queue and
 * flushed to the JavaFX TextArea via coalesced {@code Platform.runLater()}
 * calls.
 *
 * <p><b>Wiring:</b> {@code ApposeFiberService} attaches its
 * {@code pythonService.debug(...)} handler to {@link #appendMessage(String)} so
 * every Python stderr line lands here.
 */
public class PythonConsoleWindow {

    private static final Logger logger = LoggerFactory.getLogger(PythonConsoleWindow.class);

    /** The console's lines; filled from any thread, drawn on the FX thread. */
    private static final PythonConsoleBuffer buffer = new PythonConsoleBuffer(Platform::runLater);

    private static PythonConsoleWindow instance;

    private Stage stage;
    private TextArea textArea;
    private CheckBox autoScrollCheck;

    private PythonConsoleWindow() {
        // singleton
    }

    /** Lazy singleton; safe from any thread (the window is built on the FX thread when first shown). */
    public static synchronized PythonConsoleWindow getInstance() {
        if (instance == null) {
            instance = new PythonConsoleWindow();
        }
        return instance;
    }

    /**
     * Appends a message to the console buffer. Thread-safe. Pre-show messages
     * are retained, so opening the console late still shows the full history.
     */
    public static void appendMessage(String msg) {
        buffer.append(msg);
    }

    /**
     * Draws one flush of the buffer: appends the new lines, or redraws everything when old
     * lines were dropped. With auto-scroll off the view stays where the user left it.
     */
    private void draw(PythonConsoleBuffer.Change change) {
        double scrollTop = textArea.getScrollTop();
        if (change.trimmed()) {
            textArea.setText(buffer.text());
        } else {
            textArea.appendText(change.appended());
        }
        if (autoScrollCheck != null && autoScrollCheck.isSelected()) {
            textArea.positionCaret(textArea.getLength());
        } else {
            textArea.setScrollTop(scrollTop);
        }
    }

    private void createWindow() {
        stage = new Stage();
        QuPathGUI qupath = QuPathGUI.getInstance();
        if (qupath != null && qupath.getStage() != null) {
            stage.initOwner(qupath.getStage());
        }
        stage.setTitle("Fiber Analysis - Python Console");
        stage.setWidth(800);
        stage.setHeight(500);

        textArea = new TextArea();
        textArea.setEditable(false);
        textArea.setWrapText(false);
        textArea.setFont(Font.font("monospace", 12));

        Button clearBtn = new Button("Clear");
        clearBtn.setOnAction(e -> {
            buffer.clear();
            textArea.clear();
        });

        autoScrollCheck = new CheckBox("Auto-scroll");
        autoScrollCheck.setSelected(true);

        Button saveBtn = new Button("Save to File...");
        saveBtn.setOnAction(e -> saveToFile());

        ToolBar toolbar = new ToolBar(clearBtn, autoScrollCheck, saveBtn);

        BorderPane root = new BorderPane();
        root.setTop(toolbar);
        root.setCenter(textArea);
        BorderPane.setMargin(textArea, new Insets(2));

        stage.setScene(new Scene(root));

        // Hide on close instead of destroying -- the buffer keeps growing.
        stage.setOnCloseRequest(e -> {
            e.consume();
            stage.hide();
        });

        buffer.flush();
        textArea.setText(buffer.text());
        textArea.positionCaret(textArea.getLength());
        buffer.setListener(this::draw);
    }

    /** Shows the console window and brings it to front. */
    public void show() {
        if (!Platform.isFxApplicationThread()) {
            Platform.runLater(this::show);
            return;
        }
        if (stage == null) {
            createWindow(); // built on first show, on the FX thread, whichever thread fetched the instance
        }
        stage.show();
        stage.toFront();
    }

    private void saveToFile() {
        FileChooser chooser = new FileChooser();
        chooser.setTitle("Save Python Console Log");
        chooser.setInitialFileName("fiber_python_console.log");
        chooser.getExtensionFilters()
                .addAll(
                        new FileChooser.ExtensionFilter("Log files", "*.log"),
                        new FileChooser.ExtensionFilter("Text files", "*.txt"),
                        new FileChooser.ExtensionFilter("All files", "*.*"));
        File file = chooser.showSaveDialog(stage);
        if (file == null) return;
        try {
            Files.writeString(file.toPath(), buffer.text(System.lineSeparator()), StandardCharsets.UTF_8);
            logger.info("Python console log saved to: {}", file.getAbsolutePath());
        } catch (IOException ex) {
            logger.error("Failed to save console log: {}", ex.getMessage());
        }
    }
}
