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
import java.nio.file.Path;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import qupath.lib.images.servers.WrappedBufferedImageServer;
import qupath.lib.regions.RegionRequest;

/** Every tile of a tiled run is read, including the last ones that reach past an odd image edge. */
class TiledEdgeReadTest {

    @Test
    void theEdgeTilesOfAnOddSizedImageAtDownsampleTwoAreRead(@TempDir Path dir) throws Exception {
        int w = 41;
        int h = 31;
        var img = new BufferedImage(w, h, BufferedImage.TYPE_BYTE_GRAY);
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) img.getRaster().setSample(x, y, 0, 1 + (x + y) % 200);
        var server = new WrappedBufferedImageServer("odd", img);
        double ds = 2.0;
        // Whole-image region, as alignToGrid gives for an annotation covering the image.
        int[] region = FiberAnalysisWorkflow.alignToGrid(new int[] {0, 0, w, h}, 2, w, h);
        int readW = (int) Math.ceil(region[2] / ds);
        int readH = (int) Math.ceil(region[3] / ds);
        TileGrid grid = TileGrid.create(readW, readH, 4, 2, 100);
        assertThat(grid.count()).isGreaterThan(1);

        int overhanging = 0;
        for (int t = 0; t < grid.count(); t++) {
            int[] full = FiberAnalysisWorkflow.tileFullBox(grid.tiles().get(t), region[0], region[1], ds);
            if (full[0] + full[2] > w || full[1] + full[3] > h) overhanging++;
            RegionRequest req = RegionRequest.createInstance(server.getPath(), ds, full[0], full[1], full[2], full[3]);
            Path png = dir.resolve("tile_" + t + ".png");
            SourceChannel.WrittenSize size = SourceChannel.writeRegionPng(server, req, SourceChannel.RAW, png);
            assertThat(size.width()).isEqualTo((int) Math.round(full[2] / ds));
            assertThat(size.height()).isEqualTo((int) Math.round(full[3] / ds));
            assertThat(ImageIO.read(png.toFile()).getWidth()).isEqualTo(size.width());
        }
        assertThat(overhanging).isGreaterThan(0);
    }
}
