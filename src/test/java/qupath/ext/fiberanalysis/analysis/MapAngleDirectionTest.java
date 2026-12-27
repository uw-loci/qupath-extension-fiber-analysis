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

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Maps written before fiberlib 0.4.13 hold clockwise angles; they are read counterclockwise, like
 * every map written now, so old and new maps draw and sample alike.
 */
class MapAngleDirectionTest {

    private static final List<DensitySidecar.ChannelInfo> CHANNELS = List.of(
            new DensitySidecar.ChannelInfo(0, "Mean angle (deg)", "deg", 180),
            new DensitySidecar.ChannelInfo(1, "Order parameter", null, 0));

    private static DensityMapInfo info(boolean counterclockwise) {
        return new DensityMapInfo(
                DensityLattice.blocks(4, 4, 10),
                40,
                40,
                0.5,
                false,
                "img",
                null,
                null,
                null,
                CHANNELS,
                counterclockwise);
    }

    @Test
    void aNewMapSaysSoAndAnOldOneDoesNot() {
        String desc = SidecarDescription.format(info(true), DensityChannelSpec.defaultChannels());
        assertThat(desc).contains(SidecarDescription.ANGLES_LINE);
        assertThat(SidecarDescription.parseInfo(desc).anglesCounterclockwise()).isTrue();
        String old = desc.replace(SidecarDescription.ANGLES_LINE + "\n", "");
        assertThat(SidecarDescription.parseInfo(old).anglesCounterclockwise()).isFalse();
    }

    @Test
    void anOldMapsAnglesAreTurnedAndNothingElse() {
        float[] angles = {30f, 0f, Float.NaN, 150f, 90f};
        DensityMapReader.of(null, info(false)).turnCounterclockwise(angles, 0);
        assertThat(angles).containsExactly(150f, 0f, Float.NaN, 30f, 90f);

        float[] order = {0.3f, 0.9f};
        DensityMapReader.of(null, info(false)).turnCounterclockwise(order, 1);
        assertThat(order).containsExactly(0.3f, 0.9f);

        float[] fresh = {30f, 150f};
        DensityMapReader.of(null, info(true)).turnCounterclockwise(fresh, 0);
        assertThat(fresh).containsExactly(30f, 150f);
    }
}
