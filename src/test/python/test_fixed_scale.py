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
