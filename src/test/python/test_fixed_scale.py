"""Intensity is never rescaled to an image's own range, and a fit captured by debris says so."""

import logging
import os
import sys

import numpy as np
import pytest

sys.path.insert(
    0,
    os.path.join(os.path.dirname(__file__), "..", "..", "main", "resources", "qupath", "ext", "fiberanalysis"),
)

from fiberlib import segmentation as seg  # noqa: E402


def test_integer_images_use_the_bit_depth_not_their_own_range():
    dim = np.array([[0, 100], [200, 400]], dtype=np.uint16)
    bright = dim.copy()
    bright[0, 0] = 60000  # one debris pixel
    # The same gray level maps to the same value whatever else is in the image.
    assert seg.scale_to_unit(dim)[1, 1] == seg.scale_to_unit(bright)[1, 1] == np.float32(400 / 65535)


def test_a_float_image_outside_0_1_is_refused_not_rescaled():
    nm = np.array([[0.0, 3.5], [6.2, 230.0]], dtype=np.float32)  # retardance in nm
    with pytest.raises(ValueError, match="fixed"):
        seg.scale_to_unit(nm)
    with pytest.raises(ValueError, match="fixed"):
        seg.full_scale(nm)


def test_a_float_image_already_in_0_1_passes_through():
    a = np.array([[0.0, 0.25], [0.5, 1.0]], dtype=np.float32)
    assert np.array_equal(seg.scale_to_unit(a), a)


def _debris_tile():
    rng = np.random.default_rng(0)
    v = rng.normal(300, 60, size=(200, 200)).clip(0)  # background
    v[:, :40] = rng.normal(700, 80, size=(200, 40))  # 20 % fiber
    v[:10, 100:120] = np.linspace(5000, 23000, 200).reshape(10, 20)  # 0.5 % debris, 50-230 nm
    return v.astype(np.uint16)


def test_a_fitted_cut_captured_by_debris_is_logged(caplog):
    v = _debris_tile()
    with caplog.at_level(logging.WARNING):
        t = seg.resolve_threshold(seg.scale_to_unit(v), "otsu", 0, None, 65535.0)
    assert t * 65535 > 5000  # Otsu split the debris off
    assert any("debris" in r.getMessage() for r in caplog.records)


def test_an_ordinary_fit_is_not_logged(caplog):
    v = _debris_tile()
    v[:10, 100:120] = 700
    with caplog.at_level(logging.WARNING):
        t = seg.resolve_threshold(seg.scale_to_unit(v), "otsu", 0, None, 65535.0)
    assert 400 < t * 65535 < 650
    assert not any("debris" in r.getMessage() for r in caplog.records)


def _seg(v, method, ignore_above=0, manual=0):
    return seg.segment_internal(
        v, "Raw intensity", method, manual, ridge_filter="none", sigma_min=1, sigma_max=2, sigma_step=1,
        min_fiber_area_px=0, ignore_above=ignore_above, return_threshold=True,
    )


def test_ignore_above_is_off_by_default():
    assert seg.ignored_pixels(_debris_tile(), "Raw intensity", 0) is None


def test_ignored_pixels_are_left_out_of_the_fit_and_the_mask():
    v = _debris_tile()
    debris = v > 5000
    mask, cut, scale, _ = _seg(v, "otsu", ignore_above=5000)
    assert 400 < cut * scale < 650  # the fit sees tissue and fibers only
    assert not (mask & debris).any()
    manual_mask, _, _, _ = _seg(v, "manual", ignore_above=5000, manual=500)
    assert not (manual_mask & debris).any()


def test_the_analysis_leaves_ignored_pixels_out_of_the_zone():
    from fiberlib import pipeline

    v = _debris_tile()
    n_debris = int((v > 5000).sum())
    common = dict(
        seg_source="internal", seg_channel="Raw intensity", threshold_method="manual", manual_threshold=500,
        zone_mode="whole", window_enabled=False, straightness_enabled=False, morph_enabled=False,
        texture_enabled=False, min_fiber_area_px=0,
    )
    plain = pipeline.analyze(v, **common)["result"]
    ignored = pipeline.analyze(v, ignore_above=5000, **common)["result"]
    assert plain["zone_pixels"] - ignored["zone_pixels"] == n_debris
    assert plain["fiber_in_zone_pixels"] - ignored["fiber_in_zone_pixels"] == n_debris
    assert ignored["ignored_above"] == {"gray_level": 5000.0, "zone_pixels": n_debris}
