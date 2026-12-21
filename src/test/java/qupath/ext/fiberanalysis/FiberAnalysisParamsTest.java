/*
 * Copyright 2026 Mike Nelson and contributors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package qupath.ext.fiberanalysis;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.RecordComponent;
import org.junit.jupiter.api.Test;
import qupath.ext.fiberanalysis.analysis.FiberAnalysisParams;

/**
 * Minimal smoke test for {@link FiberAnalysisParams}. Verifies the record
 * exposes the expected number of components (every dialog control's value)
 * and that the field types haven't drifted from the design spec.
 */
class FiberAnalysisParamsTest {

    /**
     * 66 components (glcmHeatmapProp was removed), the last added being ignoreAboveGray (pixels above a
     * fixed gray level leave the analysis). If this fails after a deliberate change,
     * update both this test and 02_ui_design.md.
     */
    @Test
    void recordHasExpectedComponentCount() {
        RecordComponent[] components = FiberAnalysisParams.class.getRecordComponents();
        assertThat(components).hasSize(66);
    }

    @Test
    void recordHasStringZoneModeField() {
        RecordComponent[] components = FiberAnalysisParams.class.getRecordComponents();
        boolean found = false;
        for (RecordComponent c : components) {
            if ("zoneMode".equals(c.getName())) {
                assertThat(c.getType()).isEqualTo(String.class);
                found = true;
                break;
            }
        }
        assertThat(found).isTrue();
    }
}
