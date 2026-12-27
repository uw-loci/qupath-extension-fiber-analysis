/*
 * Copyright 2026 Mike Nelson and contributors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package qupath.ext.fiberanalysis.preferences;

import javafx.beans.property.BooleanProperty;
import javafx.beans.property.DoubleProperty;
import javafx.beans.property.IntegerProperty;
import javafx.beans.property.StringProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import qupath.fx.prefs.controlsfx.PropertyItemBuilder;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.gui.prefs.PathPrefs;

/**
 * Persistent preferences for the Fiber Analysis extension.
 *
 * <p>All defaults match the "Default" column of {@code 02_ui_design.md} sections 1-7.
 * The dialog reads these on open and writes them back when the user clicks
 * "Save defaults".
 *
 * <p>Pattern source: {@code qupath-extension-confusion-matrix/.../ConfusionMatrixPreferences.java}.
 */
public class FiberAnalysisPreferences {

    private static final Logger logger = LoggerFactory.getLogger(FiberAnalysisPreferences.class);
    private static final String PREFIX = "fiberanalysis.";

    private static final String CATEGORY_ENV = "Fiber Analysis: Python environment";

    // ==================== Python environment ====================
    //
    // DUPLICATED ACROSS THE APPOSE EXTENSIONS. The same pair of preferences and
    // the same ApposeEnvLocation helper exist in QP-CAT, cellAPpose, the DL
    // pixel classifier and PPM. No shared library yet -- see
    // claude-reports/TODO_LIST.md, "shared Appose env-location library". Change
    // all five together or they diverge.

    /** Base dir for the Appose env; blank means the Appose default. */
    private static javafx.beans.property.StringProperty envBaseDir;

    /** Where an env was last successfully built. Bookkeeping, not a setting. */
    private static javafx.beans.property.StringProperty envLastBuiltDir;

    // === Section 1 -- Search area ===
    public static final String DEFAULT_SEARCH_AREA = "selected";
    public static final String DEFAULT_CLASS_FILTER = "";
    public static final String DEFAULT_DENSITY_REGION_MODE = "whole";
    public static final double DEFAULT_BORDER_ZONE_UM = 50.0;
    public static final String DEFAULT_ZONE_MODE = "outside";
    public static final boolean DEFAULT_USE_IMAGE_PIXEL_SIZE = true;
    public static final double DEFAULT_PIXEL_SIZE_OVERRIDE_UM = 0.5;

    /** 1.0 = full resolution. Raising it is the user's lever for trading detail against time. */
    public static final double DEFAULT_ANALYSIS_DOWNSAMPLE = 1.0;

    // === Section 2 -- Segmentation ===
    public static final String DEFAULT_SEG_SOURCE = "internal";
    public static final String DEFAULT_INTERNAL_CHANNEL = "Raw intensity";
    public static final String DEFAULT_THRESHOLD_METHOD = "Otsu";
    public static final int DEFAULT_MANUAL_THRESHOLD = 128;

    /** Manual cut on a ridge filter's response: 0-1, where 1 is a full-contrast fiber. */
    public static final double DEFAULT_MANUAL_RESPONSE_THRESHOLD = 0.1;

    public static final String DEFAULT_RIDGE_FILTER = "None";
    // All spatial inputs are in microns. The Python pipeline still needs
    // pixel-domain values for sigma / area / box-size; Java converts at the
    // buildScriptInputs boundary using each image's measured pixel size.
    // Defaults below assume a typical "fiber half-width 1-3 um" use case.
    public static final double DEFAULT_SIGMA_MIN_UM = 1.0;
    public static final double DEFAULT_SIGMA_MAX_UM = 4.0;
    public static final double DEFAULT_SIGMA_STEP_UM = 1.0;
    // Minimum fiber area in square microns -- 1 um^2 ~ 100 px^2 at 0.1 um/px.
    public static final double DEFAULT_MIN_FIBER_AREA_UM2 = 1.0;
    public static final String DEFAULT_PROJECT_CALIBRATION_NAME = "";
    public static final boolean DEFAULT_INVERT_INTENSITY = false;
    // Rolling-ball radius in microns; 0 disables.
    public static final double DEFAULT_ROLLING_BALL_RADIUS_UM = 0.0;
    /** 0 = off: there is no preset gray level, the user sets one. */
    public static final int DEFAULT_IGNORE_ABOVE_GRAY = 0;

    public static final String DEFAULT_MASK_SOURCE = "Pixel classifier";
    public static final String DEFAULT_CLASSIFIER_NAME = "";
    public static final String DEFAULT_OBJECT_CLASS = "";
    public static final String DEFAULT_MASK_FILE = "";

    // === Section 3 -- Window analysis ===
    public static final boolean DEFAULT_WINDOW_ENABLED = true;
    public static final double DEFAULT_WINDOW_SIZE_UM = 15.0;
    public static final int DEFAULT_WINDOW_OVERLAP_PERCENT = 0;
    public static final boolean DEFAULT_WINDOW_OBJECTS = false;
    // Trace each per-annotation fiber mask into split connected-component
    // detections (one per fiber blob) under the source annotation, classed
    // as CollagenAnalysis. ON by default so the analyzed fibers are
    // immediately queryable / classifiable in the hierarchy.
    public static final boolean DEFAULT_COLLAGEN_OBJECTS = true;
    public static final boolean DEFAULT_GLCM_PER_DISTANCE = false;
    // Minimum fiber coverage % per window for it to be reported. Below this,
    // the window is excluded from PathObject creation AND its heatmap cell
    // is rendered transparent. Default 5% suppresses the corners-of-rounded-
    // annotations bias without dropping legitimately sparse regions.
    public static final double DEFAULT_MIN_WINDOW_COVERAGE_PERCENT = 5.0;

    // === Section 4 -- Straightness ===
    public static final boolean DEFAULT_STRAIGHTNESS_ENABLED = true;
    public static final boolean DEFAULT_TORTUOSITY_ON = true;
    public static final boolean DEFAULT_RADON_ON = true;
    public static final double DEFAULT_MIN_BRANCH_UM = 5.0;

    // === Section 5 -- Morphometrics ===
    public static final boolean DEFAULT_MORPH_ENABLED = true;
    public static final boolean DEFAULT_BRANCHPOINTS = true;
    public static final boolean DEFAULT_ENDPOINTS = true;
    public static final boolean DEFAULT_LENGTH = true;
    public static final boolean DEFAULT_CURVATURE = true;
    public static final boolean DEFAULT_HDM = true;
    public static final boolean DEFAULT_LACUNARITY = true;
    public static final boolean DEFAULT_FRACTAL = true;
    public static final boolean DEFAULT_GAP_ANALYSIS = true;
    // Box sizes in microns. Java converts to integer pixel sizes per image
    // before passing to Python. Defaults span 0.5 -- 16 um, a sensible
    // range for connective-tissue lacunarity / fractal-dimension analysis.
    public static final String DEFAULT_LAC_BOX_SIZES_UM = "0.5,1,2,4,8";
    public static final String DEFAULT_FRACTAL_BOX_SIZES_UM = "0.25,0.5,1,2,4,8,16";

    // === Section 6 -- Texture ===
    public static final boolean DEFAULT_TEXTURE_ENABLED = true;
    public static final int DEFAULT_QUANT_LEVELS = 16;
    public static final int DEFAULT_GLCM_GRAY_MIN = 0;
    /** 0 is the full scale. */
    public static final int DEFAULT_GLCM_GRAY_MAX = 0;

    public static final String DEFAULT_GLCM_RANGE_METHOD = "Set by hand";
    // GLCM offset distances in microns; Java converts to integer pixels per
    // image. 0.1-0.3 um covers the typical fiber-width texture scale.
    public static final String DEFAULT_GLCM_DISTANCES_UM = "0.1,0.2,0.3";
    public static final boolean DEFAULT_CONTRAST = true;
    public static final boolean DEFAULT_CORRELATION = true;
    public static final boolean DEFAULT_ENERGY = true;
    public static final boolean DEFAULT_HOMOGENEITY = true;
    public static final boolean DEFAULT_ENTROPY = true;
    public static final boolean DEFAULT_DISSIMILARITY = true;

    // === Section 7 -- Output ===
    public static final String DEFAULT_OUTPUT_DIR = "";
    public static final boolean DEFAULT_FIBER_MASK_OVERLAY = true;
    public static final boolean DEFAULT_STRAIGHTNESS_HEATMAP = true;
    public static final boolean DEFAULT_GLCM_HEATMAP = true;
    public static final boolean DEFAULT_MORPH_SUMMARY = true;
    public static final boolean DEFAULT_JSON_SIDECAR = true;
    public static final boolean DEFAULT_EMIT_NPZ = false;

    // === Properties (initialized in installPreferences) ===
    private static StringProperty searchArea;
    private static StringProperty classFilter;
    private static StringProperty densityRegionMode;
    private static StringProperty densityRegionClasses;
    private static DoubleProperty borderZoneUm;
    private static StringProperty zoneMode;
    private static BooleanProperty useImagePixelSize;
    private static DoubleProperty pixelSizeOverrideUm;
    private static DoubleProperty analysisDownsample;

    private static StringProperty segSource;
    private static StringProperty internalChannel;
    private static StringProperty thresholdMethod;
    private static IntegerProperty manualThreshold;
    private static DoubleProperty manualResponseThreshold;
    private static StringProperty ridgeFilter;
    private static DoubleProperty sigmaMin;
    private static DoubleProperty sigmaMax;
    private static DoubleProperty sigmaStep;
    private static DoubleProperty minFiberAreaUm2;
    private static StringProperty projectCalibrationName;
    private static BooleanProperty invertIntensity;
    private static DoubleProperty rollingBallRadiusUm;
    private static IntegerProperty ignoreAboveGray;
    private static StringProperty maskSource;
    private static StringProperty classifierName;
    private static StringProperty objectClass;
    private static StringProperty maskFile;

    private static BooleanProperty windowEnabled;
    private static DoubleProperty windowSizeUm;
    private static IntegerProperty windowOverlapPercent;
    private static BooleanProperty windowObjects;
    private static BooleanProperty collagenObjects;
    private static BooleanProperty glcmPerDistance;
    private static DoubleProperty minWindowCoveragePercent;

    private static BooleanProperty straightnessEnabled;
    private static BooleanProperty tortuosityOn;
    private static BooleanProperty radonOn;
    private static DoubleProperty minBranchUm;

    private static BooleanProperty morphEnabled;
    private static BooleanProperty branchpoints;
    private static BooleanProperty endpoints;
    private static BooleanProperty length;
    private static BooleanProperty curvature;
    private static BooleanProperty hdm;
    private static BooleanProperty lacunarity;
    private static BooleanProperty fractal;
    private static BooleanProperty gapAnalysis;
    private static StringProperty lacBoxSizesPx;
    private static StringProperty fractalBoxSizesPx;

    private static BooleanProperty textureEnabled;
    private static IntegerProperty quantLevels;
    private static IntegerProperty glcmGrayMin;
    private static IntegerProperty glcmGrayMax;
    private static StringProperty glcmRangeMethod;
    private static StringProperty glcmDistancesPx;
    private static BooleanProperty contrast;
    private static BooleanProperty correlation;
    private static BooleanProperty energy;
    private static BooleanProperty homogeneity;
    private static BooleanProperty entropy;
    private static BooleanProperty dissimilarity;

    private static StringProperty outputDir;
    private static BooleanProperty fiberMaskOverlay;
    private static BooleanProperty straightnessHeatmap;
    private static BooleanProperty glcmHeatmap;
    private static BooleanProperty morphSummary;
    private static BooleanProperty jsonSidecar;
    private static BooleanProperty emitNpz;

    // ==================== Run checks ====================
    // Warn and record only; they never change a result.

    private static final String CATEGORY_CHECKS = "Fiber Analysis: Run checks";

    /** One switch per check, in the order of the Preferences pane: key suffix, name, description. */
    private static final String[][] CHECKS = {
        {
            "G1",
            "Threshold-sensitive (G1)",
            "Warn when moving the threshold from -10 % to +10 % changes the fiber"
                    + " area by more than the limit below, as a share of the area."
        },
        {
            "G2",
            "Debris (G2)",
            "Warn when the brightest 0.1 % of fiber pixels are more than the limit below times"
                    + " the median fiber pixel. Also carries the warning about a fitted (Otsu or Triangle) threshold"
                    + " captured by a few very bright pixels, so the run gives one message about the debris."
        },
        {
            "G3",
            "Wrong kind of image (G3)",
            "Warn when an image's channel name, pixel type or image type differs"
                    + " from the image the threshold was set or calibrated on."
        },
        {
            "G4",
            "Saturated fiber (G4)",
            "Warn when more than the limit below of the fiber pixels sit at the" + " image's largest value."
        },
        {
            "G5",
            "Empty area (G5)",
            "Warn when more than the limit below of an analyzed region lies in 16 x 16"
                    + " pixel blocks that are 0 in every channel (never imaged)."
        },
        {
            "G6",
            "Too few fibers for alignment (G6)",
            "Warn when, in more than the limit below of the windows,"
                    + " the order parameter is lower than random directions reach 1 time in 20 at the window's"
                    + " ridge count (sqrt(ln 20 / n)). Needs Straightness with tortuosity."
        },
        {"G7", "No fiber (G7)", "Warn when a region has no fiber at the threshold."},
        {
            "G8",
            "Mixed batch (G8)",
            "Record and warn when the images of a batch are analyzed at different" + " pixel sizes."
        },
    };

    private static BooleanProperty checksEnabled;
    private static final java.util.Map<String, BooleanProperty> checkOn = new java.util.LinkedHashMap<>();
    private static DoubleProperty checkG1Percent;
    private static DoubleProperty checkG2Ratio;
    private static DoubleProperty checkG4Percent;
    private static DoubleProperty checkG5Percent;
    private static DoubleProperty checkG6Percent;

    /** The image a Manual threshold was last set on, as JSON; "" when none. Bookkeeping, not a setting. */
    private static StringProperty manualThresholdImage;

    private static boolean installed = false;

    private FiberAnalysisPreferences() {}

    /**
     * Installs persistent preferences. Idempotent.
     */
    public static synchronized void installPreferences() {
        if (installed) {
            return;
        }
        logger.info("Installing Fiber Analysis preferences");

        envBaseDir = PathPrefs.createPersistentPreference(PREFIX + "env.baseDir", "");
        envLastBuiltDir = PathPrefs.createPersistentPreference(PREFIX + "env.lastBuiltDir", "");
        searchArea = PathPrefs.createPersistentPreference(PREFIX + "searchArea", DEFAULT_SEARCH_AREA);
        classFilter = PathPrefs.createPersistentPreference(PREFIX + "classFilter", DEFAULT_CLASS_FILTER);
        densityRegionMode =
                PathPrefs.createPersistentPreference(PREFIX + "densityRegionMode", DEFAULT_DENSITY_REGION_MODE);
        densityRegionClasses = PathPrefs.createPersistentPreference(PREFIX + "densityRegionClasses", "");
        borderZoneUm = PathPrefs.createPersistentPreference(PREFIX + "borderZoneUm", DEFAULT_BORDER_ZONE_UM);
        zoneMode = PathPrefs.createPersistentPreference(PREFIX + "zoneMode", DEFAULT_ZONE_MODE);
        useImagePixelSize =
                PathPrefs.createPersistentPreference(PREFIX + "useImagePixelSize", DEFAULT_USE_IMAGE_PIXEL_SIZE);
        pixelSizeOverrideUm =
                PathPrefs.createPersistentPreference(PREFIX + "pixelSizeOverrideUm", DEFAULT_PIXEL_SIZE_OVERRIDE_UM);
        analysisDownsample =
                PathPrefs.createPersistentPreference(PREFIX + "analysisDownsample", DEFAULT_ANALYSIS_DOWNSAMPLE);

        segSource = PathPrefs.createPersistentPreference(PREFIX + "segSource", DEFAULT_SEG_SOURCE);
        internalChannel = PathPrefs.createPersistentPreference(PREFIX + "internalChannel", DEFAULT_INTERNAL_CHANNEL);
        thresholdMethod = PathPrefs.createPersistentPreference(PREFIX + "thresholdMethod", DEFAULT_THRESHOLD_METHOD);
        manualThreshold = PathPrefs.createPersistentPreference(PREFIX + "manualThreshold", DEFAULT_MANUAL_THRESHOLD);
        manualResponseThreshold = PathPrefs.createPersistentPreference(
                PREFIX + "manualResponseThreshold", DEFAULT_MANUAL_RESPONSE_THRESHOLD);
        ridgeFilter = PathPrefs.createPersistentPreference(PREFIX + "ridgeFilter", DEFAULT_RIDGE_FILTER);
        // New pref keys (sigmaMinUm etc.) because we switched units; legacy
        // keys (sigmaMin in px) would otherwise silently be re-interpreted as
        // microns for users upgrading from v0.2.0-SNAPSHOT pre-2026-05-27.
        sigmaMin = PathPrefs.createPersistentPreference(PREFIX + "sigmaMinUm", DEFAULT_SIGMA_MIN_UM);
        sigmaMax = PathPrefs.createPersistentPreference(PREFIX + "sigmaMaxUm", DEFAULT_SIGMA_MAX_UM);
        sigmaStep = PathPrefs.createPersistentPreference(PREFIX + "sigmaStepUm", DEFAULT_SIGMA_STEP_UM);
        minFiberAreaUm2 = PathPrefs.createPersistentPreference(PREFIX + "minFiberAreaUm2", DEFAULT_MIN_FIBER_AREA_UM2);
        projectCalibrationName = PathPrefs.createPersistentPreference(
                PREFIX + "projectCalibrationName", DEFAULT_PROJECT_CALIBRATION_NAME);
        invertIntensity = PathPrefs.createPersistentPreference(PREFIX + "invertIntensity", DEFAULT_INVERT_INTENSITY);
        rollingBallRadiusUm =
                PathPrefs.createPersistentPreference(PREFIX + "rollingBallRadiusUm", DEFAULT_ROLLING_BALL_RADIUS_UM);
        ignoreAboveGray = PathPrefs.createPersistentPreference(PREFIX + "ignoreAboveGray", DEFAULT_IGNORE_ABOVE_GRAY);
        maskSource = PathPrefs.createPersistentPreference(PREFIX + "maskSource", DEFAULT_MASK_SOURCE);
        classifierName = PathPrefs.createPersistentPreference(PREFIX + "classifierName", DEFAULT_CLASSIFIER_NAME);
        objectClass = PathPrefs.createPersistentPreference(PREFIX + "objectClass", DEFAULT_OBJECT_CLASS);
        maskFile = PathPrefs.createPersistentPreference(PREFIX + "maskFile", DEFAULT_MASK_FILE);

        windowEnabled = PathPrefs.createPersistentPreference(PREFIX + "windowEnabled", DEFAULT_WINDOW_ENABLED);
        windowSizeUm = PathPrefs.createPersistentPreference(PREFIX + "windowSizeUm", DEFAULT_WINDOW_SIZE_UM);
        windowOverlapPercent =
                PathPrefs.createPersistentPreference(PREFIX + "windowOverlapPercent", DEFAULT_WINDOW_OVERLAP_PERCENT);
        windowObjects = PathPrefs.createPersistentPreference(PREFIX + "windowObjects", DEFAULT_WINDOW_OBJECTS);
        collagenObjects = PathPrefs.createPersistentPreference(PREFIX + "collagenObjects", DEFAULT_COLLAGEN_OBJECTS);
        glcmPerDistance = PathPrefs.createPersistentPreference(PREFIX + "glcmPerDistance", DEFAULT_GLCM_PER_DISTANCE);
        minWindowCoveragePercent = PathPrefs.createPersistentPreference(
                PREFIX + "minWindowCoveragePercent", DEFAULT_MIN_WINDOW_COVERAGE_PERCENT);

        straightnessEnabled =
                PathPrefs.createPersistentPreference(PREFIX + "straightnessEnabled", DEFAULT_STRAIGHTNESS_ENABLED);
        tortuosityOn = PathPrefs.createPersistentPreference(PREFIX + "tortuosityOn", DEFAULT_TORTUOSITY_ON);
        radonOn = PathPrefs.createPersistentPreference(PREFIX + "radonOn", DEFAULT_RADON_ON);
        minBranchUm = PathPrefs.createPersistentPreference(PREFIX + "minBranchUm", DEFAULT_MIN_BRANCH_UM);

        morphEnabled = PathPrefs.createPersistentPreference(PREFIX + "morphEnabled", DEFAULT_MORPH_ENABLED);
        branchpoints = PathPrefs.createPersistentPreference(PREFIX + "branchpoints", DEFAULT_BRANCHPOINTS);
        endpoints = PathPrefs.createPersistentPreference(PREFIX + "endpoints", DEFAULT_ENDPOINTS);
        length = PathPrefs.createPersistentPreference(PREFIX + "length", DEFAULT_LENGTH);
        curvature = PathPrefs.createPersistentPreference(PREFIX + "curvature", DEFAULT_CURVATURE);
        hdm = PathPrefs.createPersistentPreference(PREFIX + "hdm", DEFAULT_HDM);
        lacunarity = PathPrefs.createPersistentPreference(PREFIX + "lacunarity", DEFAULT_LACUNARITY);
        fractal = PathPrefs.createPersistentPreference(PREFIX + "fractal", DEFAULT_FRACTAL);
        gapAnalysis = PathPrefs.createPersistentPreference(PREFIX + "gapAnalysis", DEFAULT_GAP_ANALYSIS);
        lacBoxSizesPx = PathPrefs.createPersistentPreference(PREFIX + "lacBoxSizesUm", DEFAULT_LAC_BOX_SIZES_UM);
        fractalBoxSizesPx =
                PathPrefs.createPersistentPreference(PREFIX + "fractalBoxSizesUm", DEFAULT_FRACTAL_BOX_SIZES_UM);

        textureEnabled = PathPrefs.createPersistentPreference(PREFIX + "textureEnabled", DEFAULT_TEXTURE_ENABLED);
        quantLevels = PathPrefs.createPersistentPreference(PREFIX + "quantLevels", DEFAULT_QUANT_LEVELS);
        glcmGrayMin = PathPrefs.createPersistentPreference(PREFIX + "glcmGrayMin", DEFAULT_GLCM_GRAY_MIN);
        glcmGrayMax = PathPrefs.createPersistentPreference(PREFIX + "glcmGrayMax", DEFAULT_GLCM_GRAY_MAX);
        glcmRangeMethod = PathPrefs.createPersistentPreference(PREFIX + "glcmRangeMethod", DEFAULT_GLCM_RANGE_METHOD);
        glcmDistancesPx = PathPrefs.createPersistentPreference(PREFIX + "glcmDistancesUm", DEFAULT_GLCM_DISTANCES_UM);
        contrast = PathPrefs.createPersistentPreference(PREFIX + "contrast", DEFAULT_CONTRAST);
        correlation = PathPrefs.createPersistentPreference(PREFIX + "correlation", DEFAULT_CORRELATION);
        energy = PathPrefs.createPersistentPreference(PREFIX + "energy", DEFAULT_ENERGY);
        homogeneity = PathPrefs.createPersistentPreference(PREFIX + "homogeneity", DEFAULT_HOMOGENEITY);
        entropy = PathPrefs.createPersistentPreference(PREFIX + "entropy", DEFAULT_ENTROPY);
        dissimilarity = PathPrefs.createPersistentPreference(PREFIX + "dissimilarity", DEFAULT_DISSIMILARITY);

        outputDir = PathPrefs.createPersistentPreference(PREFIX + "outputDir", DEFAULT_OUTPUT_DIR);
        fiberMaskOverlay =
                PathPrefs.createPersistentPreference(PREFIX + "fiberMaskOverlay", DEFAULT_FIBER_MASK_OVERLAY);
        straightnessHeatmap =
                PathPrefs.createPersistentPreference(PREFIX + "straightnessHeatmap", DEFAULT_STRAIGHTNESS_HEATMAP);
        glcmHeatmap = PathPrefs.createPersistentPreference(PREFIX + "glcmHeatmap", DEFAULT_GLCM_HEATMAP);
        morphSummary = PathPrefs.createPersistentPreference(PREFIX + "morphSummary", DEFAULT_MORPH_SUMMARY);
        jsonSidecar = PathPrefs.createPersistentPreference(PREFIX + "jsonSidecar", DEFAULT_JSON_SIDECAR);
        emitNpz = PathPrefs.createPersistentPreference(PREFIX + "emitNpz", DEFAULT_EMIT_NPZ);

        checksEnabled = PathPrefs.createPersistentPreference(PREFIX + "checks.enabled", true);
        for (String[] c : CHECKS) {
            checkOn.put(c[0], PathPrefs.createPersistentPreference(PREFIX + "checks." + c[0] + ".on", true));
        }
        checkG1Percent = PathPrefs.createPersistentPreference(PREFIX + "checks.G1.limitPercent", 50.0);
        checkG2Ratio = PathPrefs.createPersistentPreference(PREFIX + "checks.G2.limitRatio", 15.0);
        checkG4Percent = PathPrefs.createPersistentPreference(PREFIX + "checks.G4.limitPercent", 1.0);
        checkG5Percent = PathPrefs.createPersistentPreference(PREFIX + "checks.G5.limitPercent", 5.0);
        checkG6Percent = PathPrefs.createPersistentPreference(PREFIX + "checks.G6.limitPercent", 50.0);
        manualThresholdImage = PathPrefs.createPersistentPreference(PREFIX + "checks.manualThresholdImage", "");

        installed = true;
        logger.info("Fiber Analysis preferences installed");
    }

    // ===== Property accessors =====
    public static StringProperty searchAreaProperty() {
        return searchArea;
    }

    public static StringProperty classFilterProperty() {
        return classFilter;
    }

    /** @return the density map's region mode code ({@code whole}, {@code selected}, {@code any}, {@code classes}) */
    public static StringProperty densityRegionModeProperty() {
        return densityRegionMode;
    }

    /** @return the density map's region classes, comma-separated */
    public static StringProperty densityRegionClassesProperty() {
        return densityRegionClasses;
    }

    public static DoubleProperty borderZoneUmProperty() {
        return borderZoneUm;
    }

    public static StringProperty zoneModeProperty() {
        return zoneMode;
    }

    public static BooleanProperty useImagePixelSizeProperty() {
        return useImagePixelSize;
    }

    public static DoubleProperty pixelSizeOverrideUmProperty() {
        return pixelSizeOverrideUm;
    }

    public static DoubleProperty analysisDownsampleProperty() {
        return analysisDownsample;
    }

    public static StringProperty segSourceProperty() {
        return segSource;
    }

    public static StringProperty internalChannelProperty() {
        return internalChannel;
    }

    public static StringProperty thresholdMethodProperty() {
        return thresholdMethod;
    }

    public static IntegerProperty manualThresholdProperty() {
        return manualThreshold;
    }

    /** @return the Manual cut used when a ridge filter is on, on the response's 0-1 scale */
    public static DoubleProperty manualResponseThresholdProperty() {
        return manualResponseThreshold;
    }

    public static StringProperty ridgeFilterProperty() {
        return ridgeFilter;
    }

    public static DoubleProperty sigmaMinProperty() {
        return sigmaMin;
    }

    public static DoubleProperty sigmaMaxProperty() {
        return sigmaMax;
    }

    public static DoubleProperty sigmaStepProperty() {
        return sigmaStep;
    }

    public static DoubleProperty minFiberAreaUm2Property() {
        return minFiberAreaUm2;
    }

    public static StringProperty maskSourceProperty() {
        return maskSource;
    }

    public static StringProperty projectCalibrationNameProperty() {
        return projectCalibrationName;
    }

    public static BooleanProperty invertIntensityProperty() {
        return invertIntensity;
    }

    public static DoubleProperty rollingBallRadiusUmProperty() {
        return rollingBallRadiusUm;
    }

    /** @return the source-channel gray level above which pixels leave the analysis; 0 = off */
    public static IntegerProperty ignoreAboveGrayProperty() {
        return ignoreAboveGray;
    }

    public static StringProperty classifierNameProperty() {
        return classifierName;
    }

    public static StringProperty objectClassProperty() {
        return objectClass;
    }

    public static StringProperty maskFileProperty() {
        return maskFile;
    }

    public static BooleanProperty windowEnabledProperty() {
        return windowEnabled;
    }

    public static DoubleProperty windowSizeUmProperty() {
        return windowSizeUm;
    }

    public static IntegerProperty windowOverlapPercentProperty() {
        return windowOverlapPercent;
    }

    public static BooleanProperty windowObjectsProperty() {
        return windowObjects;
    }

    public static BooleanProperty glcmPerDistanceProperty() {
        return glcmPerDistance;
    }

    public static BooleanProperty collagenObjectsProperty() {
        return collagenObjects;
    }

    public static DoubleProperty minWindowCoveragePercentProperty() {
        return minWindowCoveragePercent;
    }

    public static BooleanProperty straightnessEnabledProperty() {
        return straightnessEnabled;
    }

    public static BooleanProperty tortuosityOnProperty() {
        return tortuosityOn;
    }

    public static BooleanProperty radonOnProperty() {
        return radonOn;
    }

    public static DoubleProperty minBranchUmProperty() {
        return minBranchUm;
    }

    public static BooleanProperty morphEnabledProperty() {
        return morphEnabled;
    }

    public static BooleanProperty branchpointsProperty() {
        return branchpoints;
    }

    public static BooleanProperty endpointsProperty() {
        return endpoints;
    }

    public static BooleanProperty lengthProperty() {
        return length;
    }

    public static BooleanProperty curvatureProperty() {
        return curvature;
    }

    public static BooleanProperty hdmProperty() {
        return hdm;
    }

    public static BooleanProperty lacunarityProperty() {
        return lacunarity;
    }

    public static BooleanProperty fractalProperty() {
        return fractal;
    }

    public static BooleanProperty gapAnalysisProperty() {
        return gapAnalysis;
    }

    public static StringProperty lacBoxSizesPxProperty() {
        return lacBoxSizesPx;
    }

    public static StringProperty fractalBoxSizesPxProperty() {
        return fractalBoxSizesPx;
    }

    public static BooleanProperty textureEnabledProperty() {
        return textureEnabled;
    }

    public static IntegerProperty quantLevelsProperty() {
        return quantLevels;
    }

    public static IntegerProperty glcmGrayMinProperty() {
        return glcmGrayMin;
    }

    public static IntegerProperty glcmGrayMaxProperty() {
        return glcmGrayMax;
    }

    public static StringProperty glcmRangeMethodProperty() {
        return glcmRangeMethod;
    }

    public static StringProperty glcmDistancesPxProperty() {
        return glcmDistancesPx;
    }

    public static BooleanProperty contrastProperty() {
        return contrast;
    }

    public static BooleanProperty correlationProperty() {
        return correlation;
    }

    public static BooleanProperty energyProperty() {
        return energy;
    }

    public static BooleanProperty homogeneityProperty() {
        return homogeneity;
    }

    public static BooleanProperty entropyProperty() {
        return entropy;
    }

    public static BooleanProperty dissimilarityProperty() {
        return dissimilarity;
    }

    public static StringProperty outputDirProperty() {
        return outputDir;
    }

    public static BooleanProperty fiberMaskOverlayProperty() {
        return fiberMaskOverlay;
    }

    public static BooleanProperty straightnessHeatmapProperty() {
        return straightnessHeatmap;
    }

    public static BooleanProperty glcmHeatmapProperty() {
        return glcmHeatmap;
    }

    public static BooleanProperty morphSummaryProperty() {
        return morphSummary;
    }

    public static BooleanProperty jsonSidecarProperty() {
        return jsonSidecar;
    }

    public static BooleanProperty emitNpzProperty() {
        return emitNpz;
    }

    /** Base dir for the Appose env, or "" for the Appose default. */
    public static String getEnvBaseDir() {
        installPreferences();
        return envBaseDir.get();
    }

    public static void setEnvBaseDir(String v) {
        installPreferences();
        envBaseDir.set(v == null ? "" : v.strip());
    }

    /** Directory an env was last successfully built at; "" if none. */
    public static String getEnvLastBuiltDir() {
        installPreferences();
        return envLastBuiltDir.get();
    }

    public static void setEnvLastBuiltDir(String v) {
        installPreferences();
        envLastBuiltDir.set(v == null ? "" : v);
    }

    /**
     * Add the environment-location preference to QuPath's Preferences pane.
     *
     * <p>Separate from {@link #installPreferences()}, which only creates the
     * persistent properties -- this extension previously exposed none of them in
     * the pane at all.
     */
    public static synchronized void installPreferencePane(QuPathGUI qupath) {
        if (qupath == null || paneInstalled) {
            return;
        }
        installPreferences();
        paneInstalled = true;
        qupath.getPreferencePane()
                .getPropertySheet()
                .getItems()
                .add(new PropertyItemBuilder<>(envBaseDir, String.class)
                        .propertyType(PropertyItemBuilder.PropertyType.DIRECTORY)
                        .name("Python environment location")
                        .category(CATEGORY_ENV)
                        .description("Directory the Python environment is built under. Leave "
                                + "blank for the default (~/.local/share/appose), which is right "
                                + "on most machines. Set it when the home directory is "
                                + "quota-limited -- on HPC and managed desktops an environment "
                                + "this size fails there. Once the environment has started in a "
                                + "session, a change takes effect after restarting QuPath, or at once "
                                + "with Setup environment... > Rebuild environment. A NEW environment "
                                + "is built at the new location; the old one is left alone and you "
                                + "are asked about removing it only after the new one works.")
                        .build());
        addCheckItems(qupath);
    }

    /**
     * The run checks as the preferences set them.
     *
     * @return the settings
     */
    public static synchronized qupath.ext.fiberanalysis.checks.RunChecks.Settings runCheckSettings() {
        installPreferences();
        java.util.Set<qupath.ext.fiberanalysis.checks.RunChecks.Guard> on =
                java.util.EnumSet.noneOf(qupath.ext.fiberanalysis.checks.RunChecks.Guard.class);
        for (qupath.ext.fiberanalysis.checks.RunChecks.Guard g :
                qupath.ext.fiberanalysis.checks.RunChecks.Guard.values()) {
            BooleanProperty p = checkOn.get(g.code());
            // The background level has no switch of its own: it is recorded whenever the checks run.
            if (p == null || p.get()) on.add(g);
        }
        return new qupath.ext.fiberanalysis.checks.RunChecks.Settings(
                checksEnabled.get(),
                on,
                checkG1Percent.get() / 100.0,
                checkG2Ratio.get(),
                checkG4Percent.get() / 100.0,
                checkG5Percent.get() / 100.0,
                checkG6Percent.get() / 100.0,
                qupath.ext.fiberanalysis.analysis.ThresholdIdentity.PIXEL_TOLERANCE - 1.0);
    }

    /** @return the image a Manual threshold was last set on, as JSON, or "" */
    public static String getManualThresholdImage() {
        installPreferences();
        return manualThresholdImage.get();
    }

    /** @param json the image a Manual threshold was just set on, as JSON */
    public static void setManualThresholdImage(String json) {
        installPreferences();
        manualThresholdImage.set(json == null ? "" : json);
    }

    private static void addCheckItems(QuPathGUI qupath) {
        var items = qupath.getPreferencePane().getPropertySheet().getItems();
        items.add(new PropertyItemBuilder<>(checksEnabled, Boolean.class)
                .name("Run checks")
                .category(CATEGORY_CHECKS)
                .description("Check every run for problems that make its numbers unsafe to compare, warn once"
                        + " per run and record the outcome in checks.json in the run folder. The checks never"
                        + " change a result or stop a run. Off switches every check below off.")
                .build());
        for (String[] c : CHECKS) {
            items.add(new PropertyItemBuilder<>(checkOn.get(c[0]), Boolean.class)
                    .name(c[1])
                    .category(CATEGORY_CHECKS)
                    .description(c[2])
                    .build());
        }
        items.add(limitItem(checkG1Percent, "G1 limit: area change (%)", "Default 50 %."));
        items.add(limitItem(checkG2Ratio, "G2 limit: brightest 0.1 % over median", "Default 15."));
        items.add(limitItem(checkG4Percent, "G4 limit: saturated fiber pixels (%)", "Default 1 %."));
        items.add(limitItem(checkG5Percent, "G5 limit: never-imaged area (%)", "Default 5 %."));
        items.add(limitItem(checkG6Percent, "G6 limit: windows like random (%)", "Default 50 %."));
    }

    private static org.controlsfx.control.PropertySheet.Item limitItem(DoubleProperty p, String name, String desc) {
        return new PropertyItemBuilder<>(p, Double.class)
                .name(name)
                .category(CATEGORY_CHECKS)
                .description(desc)
                .build();
    }

    private static boolean paneInstalled = false;
}
