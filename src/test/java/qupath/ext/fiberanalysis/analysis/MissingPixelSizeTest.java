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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.awt.image.BufferedImage;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ImageServerMetadata;
import qupath.lib.images.servers.WrappedBufferedImageServer;

/** An image with no pixel size is never analyzed at the override unless the user chose the override. */
class MissingPixelSizeTest {

    private static ImageData<BufferedImage> image(double pixelSizeUm) {
        var server = new WrappedBufferedImageServer("slide-7", new BufferedImage(64, 64, BufferedImage.TYPE_BYTE_GRAY));
        if (pixelSizeUm > 0) {
            server.setMetadata(new ImageServerMetadata.Builder(server.getMetadata())
                    .pixelSizeMicrons(pixelSizeUm, pixelSizeUm)
                    .build());
        }
        return new ImageData<>(server);
    }

    private static FiberAnalysisParams params(boolean useImagePixelSize) {
        return TestParams.with(Map.of("useImagePixelSize", useImagePixelSize, "pixelSizeOverrideUm", 0.5));
    }

    @Test
    void useImagePixelSizeOnAnImageWithNoneRefusesInsteadOfUsingTheOverride() {
        assertThatThrownBy(() -> FiberAnalysisWorkflow.resolvePixelSizeUm(params(true), image(0)))
                .isInstanceOf(MissingPixelSizeException.class)
                .hasMessageContaining("slide-7")
                .hasMessageContaining("no pixel size");
    }

    @Test
    void theImagePixelSizeIsUsedWhenItHasOne() {
        assertThat(FiberAnalysisWorkflow.resolvePixelSizeUm(params(true), image(0.25)))
                .isEqualTo(0.25);
    }

    @Test
    void theOverrideIsUsedWhenTheUserChoseIt() {
        assertThat(FiberAnalysisWorkflow.resolvePixelSizeUm(params(false), image(0)))
                .isEqualTo(0.5);
        assertThat(FiberAnalysisWorkflow.resolvePixelSizeUm(params(false), image(0.25)))
                .isEqualTo(0.5);
    }

    @Test
    void aBatchNamesItsImagesWithNoPixelSize() {
        var check = PixelSizeCheck.of(
                List.of(new PixelSizeCheck.Image("a", 0.25), new PixelSizeCheck.Image("b", Double.NaN)), 1.0);
        assertThat(FiberAnalysisBatchDialog.missingPixelSizeRefusal(params(true), check))
                .contains("b")
                .contains("no pixel size")
                .doesNotContain("a,");
        assertThat(FiberAnalysisBatchDialog.missingPixelSizeRefusal(params(false), check))
                .isNull();
    }

    @Test
    void calibrationLeavesAnImageWithNoPixelSizeOutUnlessTheOverrideWasChosen() {
        var cfg = new FiberCalibrationRunner.CalibrationConfig();
        cfg.useImagePixelSize = true;
        cfg.pixelSizeOverrideUm = 0.5;
        assertThat(FiberCalibrationRunner.pixelUm(image(0).getServer(), cfg)).isNaN();
        assertThat(FiberCalibrationRunner.pixelUm(image(0.25).getServer(), cfg)).isEqualTo(0.25);
        cfg.useImagePixelSize = false;
        assertThat(FiberCalibrationRunner.pixelUm(image(0).getServer(), cfg)).isEqualTo(0.5);
    }
}
