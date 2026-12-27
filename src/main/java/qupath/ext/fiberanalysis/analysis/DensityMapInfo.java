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

import java.util.List;

/**
 * What a density or classifier map file says about itself: where its grid
 * sits on the source image, how to draw it, and its channels.
 *
 * @param lattice       the grid's placement on the source image
 * @param sourceWidth   source image width, pixels
 * @param sourceHeight  source image height, pixels
 * @param sourcePixelUm source pixel size, microns
 * @param smooth        draw by interpolating between cell centres rather than filling each cell
 * @param sourceImage   name of the project image the map was computed on
 * @param threshold     the {@link ThresholdIdentity} label the map was segmented at, or null when not recorded
 * @param region        where the map was computed ({@link DensityRegion}), or null when not recorded
 * @param classifier    for a classifier map, the model, its training verdict and any check the user
 *                      overrode; null for a density map or when not recorded
 * @param channels      channel names and units, in file order
 * @param anglesCounterclockwise true when angle channels run counterclockwise from horizontal (every
 *                      map written by fiberlib 0.4.13 or later); false for an older map, whose angles
 *                      ran clockwise and are turned counterclockwise as they are read
 */
public record DensityMapInfo(
        DensityLattice lattice,
        int sourceWidth,
        int sourceHeight,
        double sourcePixelUm,
        boolean smooth,
        String sourceImage,
        String threshold,
        String region,
        String classifier,
        List<DensitySidecar.ChannelInfo> channels,
        boolean anglesCounterclockwise) {

    /** A map written now: angles counterclockwise. */
    public DensityMapInfo(
            DensityLattice lattice,
            int sourceWidth,
            int sourceHeight,
            double sourcePixelUm,
            boolean smooth,
            String sourceImage,
            String threshold,
            String region,
            String classifier,
            List<DensitySidecar.ChannelInfo> channels) {
        this(
                lattice,
                sourceWidth,
                sourceHeight,
                sourcePixelUm,
                smooth,
                sourceImage,
                threshold,
                region,
                classifier,
                channels,
                true);
    }

    /** A map with no classifier provenance: every density map. */
    public DensityMapInfo(
            DensityLattice lattice,
            int sourceWidth,
            int sourceHeight,
            double sourcePixelUm,
            boolean smooth,
            String sourceImage,
            String threshold,
            String region,
            List<DensitySidecar.ChannelInfo> channels) {
        this(lattice, sourceWidth, sourceHeight, sourcePixelUm, smooth, sourceImage, threshold, region, null, channels);
    }

    /**
     * @param channel the channel's index (its axial period, if any, decides how it interpolates)
     * @param grid    that channel, {@code gridW * gridH}
     * @param u       source x
     * @param v       source y
     * @return the value drawn at that source point, NaN outside the grid
     */
    public float sample(int channel, float[] grid, double u, double v) {
        return lattice.sample(grid, u, v, smooth, axialPeriod(channel));
    }

    /** @return the channel's axial period, or 0 for an ordinary value */
    public double axialPeriod(int channel) {
        return channel >= 0 && channel < channels.size() ? channels.get(channel).axialPeriod : 0;
    }

    /**
     * @param width  an image's width
     * @param height its height
     * @return true when the map lines up with an image of that size
     */
    public boolean fits(int width, int height) {
        return width == sourceWidth && height == sourceHeight;
    }

    /** @return the index of the named channel, or -1 */
    public int channelIndex(String name) {
        for (int i = 0; i < channels.size(); i++) {
            if (channels.get(i).name.equals(name)) return i;
        }
        return -1;
    }
}
