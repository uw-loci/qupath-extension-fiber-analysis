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

import java.awt.image.BandedSampleModel;
import java.awt.image.BufferedImage;
import java.awt.image.DataBuffer;
import java.awt.image.DataBufferFloat;
import java.awt.image.Raster;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import qupath.lib.color.ColorModelFactory;
import qupath.lib.images.servers.ImageChannel;
import qupath.lib.images.servers.ImageServer;
import qupath.lib.images.servers.ImageServerMetadata;
import qupath.lib.images.servers.PixelType;
import qupath.lib.images.servers.TransformedServerBuilder;
import qupath.lib.images.servers.WrappedBufferedImageServer;
import qupath.lib.regions.RegionRequest;

/**
 * The map channels entry of a z-stack reads on every plane: the source channels as they are,
 * the map (computed on the first plane) only on the first plane.
 */
class DensityChannelsPlaneTest {

    private static final int W = 40;
    private static final int H = 40;

    /** A wrapped image reporting three z-slices, every slice the same pixels. */
    private static ImageServer<BufferedImage> zStack() {
        var img = new BufferedImage(W, H, BufferedImage.TYPE_BYTE_GRAY);
        for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) img.getRaster().setSample(x, y, 0, 10 + x);
        return new WrappedBufferedImageServer("stack", img) {
            @Override
            public ImageServerMetadata getOriginalMetadata() {
                return new ImageServerMetadata.Builder(super.getOriginalMetadata())
                        .sizeZ(3)
                        .build();
            }
        };
    }

    private static DensityChannelsServer mapServer(Path dir) {
        int gw = 4;
        int gh = 4;
        float[] cells = new float[gw * gh];
        Arrays.fill(cells, 7f);
        var raster = Raster.createWritableRaster(
                new BandedSampleModel(DataBuffer.TYPE_FLOAT, gw, gh, 1),
                new DataBufferFloat(new float[][] {cells}, gw * gh),
                null);
        var channels = List.of(ImageChannel.getInstance("A", ImageChannel.getDefaultChannelColor(0)));
        var grid = new WrappedBufferedImageServer(
                "grid",
                new BufferedImage(ColorModelFactory.createColorModel(PixelType.FLOAT32, channels), raster, false, null),
                channels);
        var info = new DensityMapInfo(
                DensityLattice.blocks(gw, gh, 10),
                W,
                H,
                0.5,
                false,
                "stack",
                null,
                null,
                List.of(new DensitySidecar.ChannelInfo(0, "A", null, 0)));
        return new DensityChannelsServer(dir.resolve("map.ome.tif").toUri(), DensityMapReader.of(grid, info));
    }

    @Test
    void everyPlaneOfAZStackReads(@TempDir Path dir) throws Exception {
        var source = zStack();
        // As DensityChannelAttacher builds the entry.
        ImageServer<BufferedImage> merged = new TransformedServerBuilder(source)
                .convertType(PixelType.FLOAT32)
                .concatChannels(List.<ImageServer<BufferedImage>>of(mapServer(dir)))
                .build();
        assertThat(merged.nZSlices()).isEqualTo(3);
        assertThat(merged.nChannels()).isEqualTo(2);

        BufferedImage z0 = merged.readRegion(RegionRequest.createInstance(merged.getPath(), 1.0, 0, 0, W, H, 0, 0));
        assertThat(z0.getRaster().getSampleFloat(5, 5, 0)).isEqualTo(15f);
        assertThat(z0.getRaster().getSampleFloat(5, 5, 1)).isEqualTo(7f);

        BufferedImage z2 = merged.readRegion(RegionRequest.createInstance(merged.getPath(), 1.0, 0, 0, W, H, 2, 0));
        assertThat(z2).isNotNull();
        assertThat(z2.getRaster().getSampleFloat(5, 5, 0)).isEqualTo(15f);
        // The map belongs to the first plane only; elsewhere its channels read zero.
        assertThat(z2.getRaster().getSamples(0, 0, W, H, 1, (float[]) null)).containsOnly(0f);
    }
}
