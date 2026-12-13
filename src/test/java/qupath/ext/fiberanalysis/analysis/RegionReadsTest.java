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
import java.awt.image.Raster;
import org.junit.jupiter.api.Test;
import qupath.lib.images.servers.WrappedBufferedImageServer;
import qupath.lib.regions.RegionRequest;

/** A region reaching past the image edge reads as zeros there, at the size QuPath returns for it. */
class RegionReadsTest {

    private static WrappedBufferedImageServer gray(int w, int h) {
        var img = new BufferedImage(w, h, BufferedImage.TYPE_BYTE_GRAY);
        var r = img.getRaster();
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) r.setSample(x, y, 0, 1 + (x * 7 + y * 13) % 250);
        return new WrappedBufferedImageServer("gray", img);
    }

    private static int[] samples(Raster r, int x, int y, int w, int h) {
        return r.getSamples(x, y, w, h, 0, (int[]) null);
    }

    @Test
    void anInBoundsRequestReadsExactlyWhatTheServerReturns() throws Exception {
        var server = gray(40, 30);
        var req = RegionRequest.createInstance(server.getPath(), 2.0, 4, 6, 20, 14);
        BufferedImage padded = RegionReads.readRegionPadded(server, req);
        BufferedImage direct = server.readRegion(req);
        assertThat(padded.getWidth()).isEqualTo(direct.getWidth());
        assertThat(samples(padded.getRaster(), 0, 0, 10, 7)).containsExactly(samples(direct.getRaster(), 0, 0, 10, 7));
    }

    @Test
    void theOverhangReadsAsZerosAtFullResolution() throws Exception {
        var server = gray(40, 30);
        // 5 px past the right edge and 3 px past the bottom.
        BufferedImage img = RegionReads.readRegionPadded(
                server, RegionRequest.createInstance(server.getPath(), 1.0, 30, 20, 15, 13));
        assertThat(img.getWidth()).isEqualTo(15);
        assertThat(img.getHeight()).isEqualTo(13);
        BufferedImage inside = server.readRegion(RegionRequest.createInstance(server.getPath(), 1.0, 30, 20, 10, 10));
        assertThat(samples(img.getRaster(), 0, 0, 10, 10)).containsExactly(samples(inside.getRaster(), 0, 0, 10, 10));
        assertThat(samples(img.getRaster(), 10, 0, 5, 13)).containsOnly(0);
        assertThat(samples(img.getRaster(), 0, 10, 15, 3)).containsOnly(0);
    }

    @Test
    void aRequestStartingLeftOfAndAboveTheImageIsOffset() throws Exception {
        var server = gray(40, 30);
        BufferedImage img = RegionReads.readRegionPadded(
                server, RegionRequest.createInstance(server.getPath(), 1.0, -4, -2, 10, 8));
        assertThat(img.getWidth()).isEqualTo(10);
        assertThat(img.getHeight()).isEqualTo(8);
        BufferedImage inside = server.readRegion(RegionRequest.createInstance(server.getPath(), 1.0, 0, 0, 6, 6));
        assertThat(samples(img.getRaster(), 4, 2, 6, 6)).containsExactly(samples(inside.getRaster(), 0, 0, 6, 6));
        assertThat(samples(img.getRaster(), 0, 0, 4, 8)).containsOnly(0);
        assertThat(samples(img.getRaster(), 0, 0, 10, 2)).containsOnly(0);
    }

    @Test
    void aDownsampledOverhangKeepsTheScaleOfThePixelsInside() throws Exception {
        // 41 px wide image, request 42 px at downsample 2: 21 output columns, the last half outside.
        var server = gray(41, 30);
        BufferedImage img =
                RegionReads.readRegionPadded(server, RegionRequest.createInstance(server.getPath(), 2.0, 0, 0, 42, 30));
        assertThat(img.getWidth()).isEqualTo(21);
        assertThat(img.getHeight()).isEqualTo(15);
        BufferedImage inside = server.readRegion(RegionRequest.createInstance(server.getPath(), 2.0, 0, 0, 40, 30));
        assertThat(inside.getWidth()).isEqualTo(20);
        assertThat(samples(img.getRaster(), 0, 0, 20, 15)).containsExactly(samples(inside.getRaster(), 0, 0, 20, 15));
        assertThat(samples(img.getRaster(), 20, 0, 1, 15)).containsOnly(0);
    }

    @Test
    void aRequestMissingTheImageIsAllZeros() throws Exception {
        var server = gray(40, 30);
        BufferedImage img = RegionReads.readRegionPadded(
                server, RegionRequest.createInstance(server.getPath(), 2.0, 50, 0, 20, 10));
        assertThat(img.getWidth()).isEqualTo(10);
        assertThat(img.getHeight()).isEqualTo(5);
        assertThat(samples(img.getRaster(), 0, 0, 10, 5)).containsOnly(0);
    }

    @Test
    void anRgbOverhangStaysRgb() throws Exception {
        var rgb = new BufferedImage(20, 20, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 20; y++) for (int x = 0; x < 20; x++) rgb.setRGB(x, y, 0x204060);
        var server = new WrappedBufferedImageServer("rgb", rgb);
        BufferedImage img = RegionReads.readRegionPadded(
                server, RegionRequest.createInstance(server.getPath(), 1.0, 15, 15, 10, 10));
        assertThat(img.getWidth()).isEqualTo(10);
        assertThat(img.getRGB(0, 0) & 0xFFFFFF).isEqualTo(0x204060);
        assertThat(img.getRGB(9, 9) & 0xFFFFFF).isZero();
    }
}
