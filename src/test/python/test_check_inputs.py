"""The run checks are fed the values the threshold was actually applied to."""

import os
import sys

import numpy as np

sys.path.insert(
    0,
    os.path.join(os.path.dirname(__file__), "..", "..", "main", "resources", "qupath", "ext", "fiberanalysis"),
)

from fiberlib import checks, pipeline  # noqa: E402

COMMON = dict(
    seg_source="internal", seg_channel="Raw intensity", threshold_method="manual", manual_threshold=500,
    zone_mode="whole", window_enabled=False, straightness_enabled=False, morph_enabled=False,
    texture_enabled=False, min_fiber_area_px=0,
)


def _tile():
    rng = np.random.default_rng(1)
    v = rng.integers(80, 120, size=(128, 128)).astype(np.uint16)
    v[40:60, :] = 900  # a band of fiber
    return v


def _hist(ci):
    h = np.zeros(max(b for b, _ in ci["counts"]) + 1, dtype=np.int64)
    for b, c in ci["counts"]:
        h[b] = c
    return h


def test_histogram_is_in_gray_levels_with_the_cut_beside_it():
    v = _tile()
    ci = pipeline.analyze(v, **COMMON)["check_inputs"]
    assert ci["unit"] == "gray level" and ci["bin_width"] == 1.0
    assert ci["cut"] == 500.0
    h = _hist(ci)
    assert h.sum() == v.size == ci["zone_pixels"]
    assert h[900] == 20 * 128
    assert np.array_equal(np.nonzero(h)[0][:3], np.unique(v)[:3])
    assert ci["fiber_pixels"] == 20 * 128 and ci["clipped_fiber_pixels"] == 0


def test_ignored_pixels_and_never_imaged_blocks_stay_out():
    v = _tile()
    v[0:32, 96:128] = 0  # four empty 16 px blocks
    v[100, 5] = 30000  # debris, ignored above 5000
    ci = pipeline.analyze(v, ignore_above=5000, **COMMON)["check_inputs"]
    assert ci["empty_block_zone_pixels"] == 32 * 32
    assert ci["zone_pixels"] == v.size - 1
    h = _hist(ci)
    assert h.sum() == v.size - 1 - 32 * 32
    assert len(h) < 30000


def test_saturated_fiber_is_counted_and_an_existing_mask_has_no_histogram():
    v = _tile()
    v[40:45, :] = 65535
    ci = pipeline.analyze(v, **COMMON)["check_inputs"]
    assert ci["clipped_fiber_pixels"] == 5 * 128
    mask = np.zeros(v.shape, dtype=bool)
    mask[40:60, :] = True
    ex = dict(COMMON, seg_source="existing")
    ci2 = pipeline.analyze(v, existing_fiber_mask=mask, **ex)["check_inputs"]
    assert ci2["counts"] == [] and ci2["cut"] is None
    assert ci2["fiber_pixels"] == 20 * 128


def test_a_partial_edge_block_is_never_empty():
    a = np.zeros((20, 20), dtype=np.uint8)
    e = checks.empty_blocks(a)
    assert e[:16, :16].all() and not e[16:, :].any() and not e[:, 16:].any()
    rgb = np.zeros((16, 16, 3), dtype=np.uint8)
    rgb[3, 3, 2] = 1  # one channel lit: imaged
    assert not checks.empty_blocks(rgb).any()


def test_a_hole_in_the_outline_is_not_zone_in_whole_mode():
    # Library call without a zone: the zone comes from the boundary mask. A hole
    # in the outline (drawn to leave something out) stays out of the zone.
    v = _tile()
    v[:, :] = 900  # fiber everywhere
    boundary = np.ones(v.shape, dtype=bool)
    boundary[32:96, 32:96] = False  # the hole
    r = pipeline.analyze(v, boundary_mask=boundary, **COMMON)["result"]
    assert r["zone_pixels"] == v.size - 64 * 64
    assert r["fiber_in_zone_pixels"] == v.size - 64 * 64
