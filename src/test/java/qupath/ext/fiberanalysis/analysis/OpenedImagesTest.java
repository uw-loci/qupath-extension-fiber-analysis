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

import static org.assertj.core.api.Assertions.assertThat;

import java.awt.image.BufferedImage;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import qupath.lib.projects.ProjectImageEntry;

/** Images read from the project for a job are closed when the job is done with them. */
class OpenedImagesTest {

    @Test
    void everyServerReadFromTheProjectIsClosed() throws Exception {
        var a = FakeEntries.entry("a", 0.25);
        var b = FakeEntries.entry("b", 0);
        try (OpenedImages opened = new OpenedImages()) {
            assertThat(opened.read(a.entry()).getServer().getPath()).isNotNull();
            opened.openOrRead(null, b.entry());
            assertThat(a.opened().get(0).isClosed()).isFalse();
        }
        assertThat(a.allClosed()).isTrue();
        assertThat(b.allClosed()).isTrue();
    }

    @Test
    void theBatchPixelSizeScanClosesWhatItOpened() {
        var a = FakeEntries.entry("a", 0.25);
        var b = FakeEntries.entry("b", 0);
        Map<ProjectImageEntry<BufferedImage>, Double> ownPx = new HashMap<>();
        FiberAnalysisBatchDialog.scanPixelSizes(
                null,
                TestParams.with(Map.of("useImagePixelSize", true, "searchArea", "all")),
                List.of(a.entry(), b.entry()),
                ownPx);
        assertThat(a.allClosed()).isTrue();
        assertThat(b.allClosed()).isTrue();
    }
}
