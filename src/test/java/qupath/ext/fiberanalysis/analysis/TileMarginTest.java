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

import org.junit.jupiter.api.Test;

/**
 * Every annotation tile is read with a margin, so small objects cut by a tile edge are judged
 * whole: the margin covers the smallest object kept plus the filters' reach, and the read box
 * stays on the window lattice.
 */
class TileMarginTest {

    @Test
    void theMarginCoversMinimumObjectAndFiltersInWholeStrides() {
        assertThat(TileGrid.margin(33, 23, 290)).isEqualTo(290);
        assertThat(TileGrid.margin(300, 23, 290)).isEqualTo(580);
        assertThat(TileGrid.margin(0, 0, 290)).isZero();
        assertThat(TileHalo.minObjectPx(1.0, 0.1732)).isEqualTo(33);
    }

    @Test
    void everyTileIsReadWithItsMarginOnTheLattice() {
        int window = 290, stride = 290;
        TileGrid grid = TileGrid.create(5000, 4000, window, stride, 1_000_000);
        int margin = TileGrid.margin(33, 23, stride);
        int regionW = 0, regionH = 0;
        for (TileGrid.Box b : grid.tiles()) {
            regionW = Math.max(regionW, b.x() + b.w());
            regionH = Math.max(regionH, b.y() + b.h());
        }
        assertThat(grid.count()).isGreaterThan(1);
        for (TileGrid.Box tile : grid.tiles()) {
            TileGrid.Box read = grid.readBox(tile, margin);
            // On the lattice, so the windows land where an untiled run puts them.
            assertThat(read.x() % stride).isZero();
            assertThat(read.y() % stride).isZero();
            // The margin on every side, except where the region ends.
            assertThat(read.x()).isEqualTo(Math.max(0, tile.x() - margin));
            assertThat(read.y()).isEqualTo(Math.max(0, tile.y() - margin));
            assertThat(read.x() + read.w()).isEqualTo(Math.min(regionW, tile.x() + tile.w() + margin));
            assertThat(read.y() + read.h()).isEqualTo(Math.min(regionH, tile.y() + tile.h() + margin));
        }
    }
}
