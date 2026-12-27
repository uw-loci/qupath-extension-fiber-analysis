"""Every angle runs counterclockwise from horizontal, 0 to 180 deg, as seen on screen.

A line drawn up and to the right at 30 deg above horizontal reads 30, not 150.
"""

import math
import os
import sys
import types

import numpy as np
import pytest
from PIL import Image
from scipy import ndimage
from skimage.draw import line

HERE = os.path.dirname(__file__)
PKG = os.path.join(HERE, "..", "..", "main", "resources", "qupath", "ext", "fiberanalysis")
sys.path.insert(0, PKG)

from fiberlib import pipeline  # noqa: E402
from fiberlib import straightness as st  # noqa: E402
from fiberlib import wfeatures as wf  # noqa: E402
from fiberlib import windows as win  # noqa: E402

SIZE = 241


def drawn(deg):
    """Parallel lines at ``deg`` counterclockwise on screen (rows grow downward)."""
    m = np.zeros((SIZE, SIZE), dtype=bool)
    a = math.radians(deg)
    c = SIZE // 2
    for off in range(-4, 5):
        ox, oy = -math.sin(a) * off * 8, -math.cos(a) * off * 8
        x0, y0 = c - 110 * math.cos(a) + ox, c + 110 * math.sin(a) + oy
        x1, y1 = c + 110 * math.cos(a) + ox, c - 110 * math.sin(a) + oy
        rr, cc = line(int(round(y0)), int(round(x0)), int(round(y1)), int(round(x1)))
        ok = (rr >= 0) & (rr < SIZE) & (cc >= 0) & (cc < SIZE)
        m[rr[ok], cc[ok]] = True
    return ndimage.binary_dilation(m, iterations=1)


def axial_diff(a, b):
    d = abs(a - b) % 180.0
    return min(d, 180.0 - d)


@pytest.mark.parametrize("deg", [30, 120])
def test_pixel_tangents_and_windows(deg):
    m = drawn(deg)
    sk, ang = st.skeletonize_and_tangents(m)
    assert axial_diff(float(np.nanmedian(ang[sk])), deg) < 2
    g = win.compute_windows(ang, m, SIZE, min_pixels=1)
    assert axial_diff(g["mean_angle_deg"][0, 0], deg) < 2


@pytest.mark.parametrize("deg", [30, 120])
def test_radon_dominant_angle(deg):
    m = drawn(deg)
    r = st.compute_radon_scalar(m.astype(float), m)
    assert axial_diff(r["theta_star_deg"], deg) <= 1.5


@pytest.mark.parametrize("deg", [30, 120])
def test_window_features_angle(deg):
    m = drawn(deg)
    f, _ = wf.window_features(m, SIZE, SIZE, min_pixels=1)
    assert axial_diff(float(f["mean_angle_deg"][0, 0]), deg) < 2


def test_results_record_the_direction():
    img = (drawn(30) * 1000).astype(np.uint16)
    out = pipeline.analyze(
        img, seg_source="internal", seg_channel="Raw intensity", threshold_method="manual",
        manual_threshold=500, zone_mode="whole", window_enabled=True, window_size_um=SIZE,
        pixel_size_um=1.0, straightness_enabled=False, morph_enabled=False, texture_enabled=False,
        min_fiber_area_px=0,
    )
    assert out["result"]["angle_convention"] == "counterclockwise from horizontal, 0 to 180 deg"


def test_density_map_pixel_and_window_angles(tmp_path):
    script = os.path.join(PKG, "scripts", "density_tile.py")
    img = (drawn(30) * 200).astype(np.uint8)
    png = tmp_path / "t.png"
    Image.fromarray(img).save(png)
    for mode in ("window", "pixel"):
        npz = tmp_path / f"{mode}.npz"
        task = types.SimpleNamespace(outputs={})
        g = {
            "__name__": "__appose__", "task": task, "region_image_path": str(png),
            "region_w": SIZE, "region_h": SIZE, "pixel_size_um": 1.0, "window_px": 80, "stride_px": 40,
            "seg_channel": "Raw intensity", "threshold_method": "manual", "manual_threshold": 120,
            "ridge_filter": "none", "sigma_min": 1.0, "sigma_max": 2.0, "sigma_step": 1.0,
            "min_fiber_area_px": 0, "output_npz_path": str(npz), "density_mode": mode,
        }
        with open(script) as fh:
            exec(compile(fh.read(), script, "exec"), g)
        assert task.outputs.get("ok") == "1", task.outputs.get("error")
        a = np.load(npz)["mean_angle_deg"]
        assert axial_diff(float(np.nanmedian(a)), 30) < 3, mode
