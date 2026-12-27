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
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LinearRing;

/**
 * A hole in an annotation is not part of it: the "whole" zone leaves it out, so fiber in the hole is
 * never counted. A tissue outline with a hole once stored 33 % fiber in a window where the tissue
 * inside the outline held 6 %, because the hole was filled.
 */
class AnalysisZoneHolesTest {

    private static final GeometryFactory GF = new GeometryFactory();

    private static LinearRing square(double x0, double y0, double x1, double y1) {
        return GF.createLinearRing(new Coordinate[] {
            new Coordinate(x0, y0),
            new Coordinate(x1, y0),
            new Coordinate(x1, y1),
            new Coordinate(x0, y1),
            new Coordinate(x0, y0)
        });
    }

    /** 100 x 100 with a 40 x 40 hole in the middle. */
    private static Geometry withHole() {
        return GF.createPolygon(square(0, 0, 100, 100), new LinearRing[] {square(30, 30, 70, 70)});
    }

    @Test
    void theWholeZoneLeavesTheHoleOut() {
        Geometry zone = AnalysisZone.geometry(withHole(), "whole", 10);
        assertThat(zone.getArea()).isEqualTo(100 * 100 - 40 * 40);
        assertThat(zone.contains(GF.createPoint(new Coordinate(50, 50)))).isFalse();
    }

    @Test
    void bandsStillRunAlongTheOuterEdge() {
        // Bands measure from the outline's outer edge, as documented: holes are filled first.
        Geometry outside = AnalysisZone.geometry(withHole(), "outside", 10);
        assertThat(outside.contains(GF.createPoint(new Coordinate(50, 50)))).isFalse();
        assertThat(outside.contains(GF.createPoint(new Coordinate(105, 50)))).isTrue();
        Geometry inside = AnalysisZone.geometry(withHole(), "inside", 10);
        assertThat(inside.contains(GF.createPoint(new Coordinate(5, 50)))).isTrue();
        assertThat(inside.contains(GF.createPoint(new Coordinate(28, 50)))).isFalse();
    }
}
