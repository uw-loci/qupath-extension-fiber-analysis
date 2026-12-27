"""fiberlib.pipeline -- the fiber-analysis orchestration as a callable library.

This is the single source of truth for the end-to-end pipeline (segmentation ->
dilated zone -> per-pixel fiber angles -> moving windows -> straightness /
morphometric / texture families -> result dict + optional sidecars). It is pure
Python: it takes in-memory numpy arrays plus plain keyword parameters and returns
a dict, with no dependency on Appose or QuPath.

The Appose task script (`scripts/run_fiber_analysis.py`) is a thin wrapper that
unpacks the injected globals / loads the PNGs from disk, calls `analyze(...)`,
and ships `result` back over `task.outputs`. Anything that wants the analysis
outside QuPath -- tests, the collagen-phantom tooling, batch scripts -- imports
`fiberlib` and calls `analyze` directly.

Parameter names deliberately match the Appose input names so the two paths stay
in lockstep.
"""

from __future__ import annotations

import datetime
import logging
import os
import sys
import uuid
from collections import OrderedDict

import numpy as np

from . import checks as chk
from .straightness import ANGLE_CONVENTION
from . import dilation as dil
from . import io as fio
from . import morphometrics as morph
from . import render as rndr
from . import segmentation as seg
from . import straightness as straight
from . import texture as tex
from . import windows as win

logger = logging.getLogger("fiberlib.pipeline")


# ---- small helpers ----------------------------------------------------------


def parse_int_list(s):
    """Parse a comma-separated string (or list) of ints. Robust to whitespace."""
    if isinstance(s, (list, tuple)):
        return [int(x) for x in s]
    return [int(tok.strip()) for tok in str(s).split(",") if tok.strip()]


def rgb_to_value(rgb):
    """Cheap value-channel extraction (max of RGB), returned as float32 in [0,1].

    Scales by dtype rather than assuming 8-bit. Dividing a uint16 image by 255
    left the "value" 257x too large, which the texture path then papered over
    by dividing by 255 a second time -- 255*255 is 65025, not 65535, so the
    result was ~0.8% off and depended on both bugs staying in place.
    """
    from . import segmentation as _seg

    return _seg.scale_to_unit(rgb).max(axis=-1)


def sanitize_json(obj):
    """Strip ndarrays and coerce numpy scalars / NaN for JSON serialization."""
    if isinstance(obj, dict):
        return {
            k: sanitize_json(v) for k, v in obj.items() if not isinstance(v, np.ndarray)
        }
    if isinstance(obj, list):
        return [sanitize_json(v) for v in obj]
    if isinstance(obj, np.ndarray):
        return None
    if isinstance(obj, (np.integer,)):
        return int(obj)
    if isinstance(obj, (np.floating,)):
        f = float(obj)
        return None if (np.isnan(f) or np.isinf(f)) else f
    if isinstance(obj, float):
        return None if (obj != obj or obj in (float("inf"), float("-inf"))) else obj
    return obj


def analyze(
    image,
    *,
    boundary_mask=None,
    zone_mask=None,
    existing_fiber_mask=None,
    existing_mask_path=None,
    existing_mask_full_w=0,
    existing_mask_full_h=0,
    analysis_downsample=1.0,
    # Search area
    pixel_size_um=1.0,
    border_zone_width_um=30.0,
    zone_mode="outside",
    # Segmentation
    seg_source="internal",
    seg_channel="Value (HSV)",
    threshold_method="otsu",
    manual_threshold=128,
    manual_response_threshold=0.1,
    ridge_filter="none",
    sigma_min=1.0,
    sigma_max=4.0,
    sigma_step=1.0,
    min_fiber_area_px=20,
    invert_intensity=False,
    rolling_ball_radius=0,
    ignore_above=0,
    project_threshold_norm=None,
    # Window analysis
    window_enabled=True,
    window_size_um=50.0,
    window_overlap_percent=0.0,
    min_window_coverage_percent=0.0,
    # Straightness
    straightness_enabled=True,
    tortuosity_on=True,
    radon_on=False,
    min_branch_um=5.0,
    # Morphometrics
    morph_enabled=True,
    morph_branch=True,
    morph_endpoints=True,
    morph_length=True,
    morph_curvature=True,
    morph_hdm=True,
    morph_lac=True,
    morph_fd=True,
    morph_gaps=True,
    lac_box_sizes_px=(4, 8, 16, 32, 64),
    fractal_box_sizes_px=(2, 4, 8, 16, 32, 64, 128),
    # Texture
    texture_enabled=True,
    quant_levels=16,
    glcm_gray_min=0,
    glcm_gray_max=0,
    glcm_distances_px=(1, 2, 3),
    texture_contrast=True,
    texture_correlation=True,
    texture_energy=True,
    texture_homogeneity=True,
    texture_entropy=False,
    texture_dissimilarity=False,
    glcm_per_distance=False,
    # Boundary bbox fallback (region-local pixel coords)
    bbox_x=0,
    bbox_y=0,
    bbox_w=None,
    bbox_h=None,
    region_offset_x=0,
    region_offset_y=0,
    extension_version="unknown",
    # Output (sidecars only written when output_dir is set)
    output_dir=None,
    emit_fiber_mask_png=False,
    emit_straightness_png=False,
    emit_glcm_png=False,
    emit_morph_summary=False,
    emit_json_sidecar=False,
    emit_npz=False,
    core_x=None,
    core_y=None,
    core_w=None,
    core_h=None,
):
    """Run the fiber-analysis pipeline on one region.

    Parameters
    ----------
    image:
        Region image as a numpy array -- grayscale (H, W) or RGB (H, W, 3+).
    boundary_mask:
        Optional bool array (H, W), True inside the annotation. If None, the
        bbox (bbox_x/y/w/h, defaulting to the whole region) is used.
    zone_mask:
        Optional bool array (H, W), the analysis zone itself. Supplied when
        the region is one tile of a larger annotation, whose zone cannot be
        measured from the part of the outline the tile sees. If None, the
        zone is computed from ``boundary_mask``.
    existing_fiber_mask / existing_mask_path:
        Used when seg_source == 'existing': a bool array, or a mask file
        (.png/.tif/.npy/.npz). The file is the mask of this region unless
        existing_mask_full_w/h are > 0, in which case it is a mask of the
        whole image (any uniform scale) and the region is cut from it at
        region_offset_x/y and analysis_downsample.

    Returns
    -------
    dict with keys:
        result       : the JSON-friendly summary dict (provenance, coverage,
                       straightness / morphometrics / texture families)
        window_grid  : per-window arrays (or None when window analysis is off)
        fiber_mask   : full-region segmented fiber mask (bool)
        analysis_mask: fiber mask intersected with the dilated zone (bool)
        skeleton     : skeleton of the analysis mask (bool)
    """
    try:
        from ._version import __version__ as fiberlib_version
    except Exception:
        fiberlib_version = "unknown"

    # ---- Region image as RGB ----
    image = np.asarray(image)
    if image.ndim == 2:
        image_rgb = np.stack([image, image, image], axis=-1)
    elif image.ndim == 3 and image.shape[2] >= 3:
        image_rgb = image[..., :3]
    else:
        raise ValueError(f"Unexpected image shape: {image.shape}")
    rh, rw = image_rgb.shape[:2]
    logger.info("Region: shape=%s dtype=%s", image_rgb.shape, image_rgb.dtype)

    # ---- Parameter normalization (mirrors the Appose script) ----
    bx = int(bbox_x)
    by = int(bbox_y)
    bw = int(bbox_w) if bbox_w is not None else rw
    bh = int(bbox_h) if bbox_h is not None else rh

    px_um = float(pixel_size_um)

    def _core_slice(shape):
        """Rectangle this call is solely answerable for, as a boolean mask.

        A tiled run overlaps its tiles by one window so the window lattice
        survives the split. Every tile therefore SEES part of its neighbour,
        and a scalar summed over whole tiles counts each seam twice. The caller
        hands each tile the disjoint rectangle it owns; the additive scalars
        below are restricted to it, so the per-tile parts sum to the region
        exactly rather than approximately.

        Scaling the whole-tile total by an area fraction instead is only valid
        when the measured quantity is spread evenly over the tile rectangle,
        which a polygon annotation emphatically is not.

        Defaults to the whole image, which is what an untiled run wants.
        """
        h, w = shape[:2]
        if core_w is None or core_h is None:
            return None
        x0 = max(0, int(core_x or 0))
        y0 = max(0, int(core_y or 0))
        x1 = min(w, x0 + int(core_w))
        y1 = min(h, y0 + int(core_h))
        if x1 <= x0 or y1 <= y0:
            logger.warning(
                "core rect (%s,%s,%s,%s) does not intersect the %dx%d region -- ignoring it",
                core_x, core_y, core_w, core_h, w, h,
            )
            return None
        m = np.zeros((h, w), dtype=bool)
        m[y0:y1, x0:x1] = True
        return m
    border_um = float(border_zone_width_um)
    zone = str(zone_mode)

    seg_src = str(seg_source)
    seg_chan = str(seg_channel)
    thr_method = str(threshold_method).lower()
    manual_thr = int(manual_threshold)
    manual_resp = float(manual_response_threshold)
    rf = str(ridge_filter).lower()
    smin = float(sigma_min)
    smax = float(sigma_max)
    sstep = float(sigma_step)
    min_area = int(min_fiber_area_px)
    existing_mask = str(existing_mask_path or "")
    invert_intensity_v = bool(invert_intensity)
    rolling_ball_radius_v = int(rolling_ball_radius)
    ignore_above_v = float(ignore_above or 0)
    project_threshold_norm_v = project_threshold_norm
    if project_threshold_norm_v is not None:
        try:
            project_threshold_norm_v = float(project_threshold_norm_v)
        except (TypeError, ValueError):
            project_threshold_norm_v = None

    win_on = bool(window_enabled)
    win_um = float(window_size_um)
    win_overlap_pct = float(window_overlap_percent)
    min_window_cov_pct = float(min_window_coverage_percent)

    st_on = bool(straightness_enabled)
    tort_on = bool(tortuosity_on)
    rad_on = bool(radon_on)
    min_branch_um_v = float(min_branch_um)

    morph_on = bool(morph_enabled)
    morph_flags = {
        "branch": bool(morph_branch),
        "endpoints": bool(morph_endpoints),
        "length": bool(morph_length),
        "curvature": bool(morph_curvature),
        "hdm": bool(morph_hdm),
        "lac": bool(morph_lac),
        "fd": bool(morph_fd),
        "gaps": bool(morph_gaps),
    }
    lac_boxes = (
        parse_int_list(lac_box_sizes_px)
        if lac_box_sizes_px is not None
        else [4, 8, 16, 32, 64]
    )
    fd_boxes = (
        parse_int_list(fractal_box_sizes_px)
        if fractal_box_sizes_px is not None
        else [2, 4, 8, 16, 32, 64, 128]
    )

    tex_on = bool(texture_enabled)
    qlevels = int(quant_levels)
    gray_min = float(glcm_gray_min)
    gray_max = float(glcm_gray_max)
    glcm_dists = (
        parse_int_list(glcm_distances_px)
        if glcm_distances_px is not None
        else [1, 2, 3]
    )
    tex_props = OrderedDict(
        contrast=bool(texture_contrast),
        correlation=bool(texture_correlation),
        energy=bool(texture_energy),
        homogeneity=bool(texture_homogeneity),
        entropy=bool(texture_entropy),
        dissimilarity=bool(texture_dissimilarity),
    )

    out_dir = str(output_dir) if output_dir else None
    if out_dir:
        os.makedirs(out_dir, exist_ok=True)
    emit_mask = bool(emit_fiber_mask_png) and out_dir is not None
    emit_str = bool(emit_straightness_png) and out_dir is not None
    emit_glcm = bool(emit_glcm_png) and out_dir is not None
    emit_morph_sum = bool(emit_morph_summary) and out_dir is not None
    emit_json = bool(emit_json_sidecar) and out_dir is not None
    emit_npz_v = bool(emit_npz) and out_dir is not None

    # ---- Provenance: parameter echo, versions, run-id, timestamp ----
    pe = OrderedDict()
    pe["border_zone_width_um"] = border_um
    pe["zone_mode"] = zone
    pe["pixel_size_um"] = px_um
    pe["seg_source"] = seg_src
    if seg_src == "existing":
        if existing_mask:
            pe["existing_mask_path"] = existing_mask
    else:
        pe["seg_channel"] = seg_chan
        pe["threshold_method"] = thr_method
        if thr_method == "manual":
            if str(ridge_filter).lower() in seg._RIDGE_FILTERS:
                pe["manual_response_threshold"] = manual_resp
            else:
                pe["manual_threshold"] = manual_thr
        if thr_method == "project_otsu" and project_threshold_norm_v is not None:
            pe["project_threshold_norm"] = project_threshold_norm_v
        if invert_intensity_v:
            pe["invert_intensity"] = True
        if rolling_ball_radius_v > 0:
            pe["rolling_ball_radius"] = rolling_ball_radius_v
        if ignore_above_v > 0:
            pe["ignore_above"] = ignore_above_v
        pe["ridge_filter"] = rf
        if rf != "none":
            pe["sigma_min"] = smin
            pe["sigma_max"] = smax
            pe["sigma_step"] = sstep
        pe["min_fiber_area_px"] = min_area
    pe["window_enabled"] = win_on
    if win_on:
        pe["window_size_um"] = win_um
        pe["window_overlap_percent"] = win_overlap_pct
        if min_window_cov_pct > 0:
            pe["min_window_coverage_percent"] = min_window_cov_pct
    pe["straightness_enabled"] = st_on
    if st_on:
        pe["tortuosity_on"] = tort_on
        pe["radon_on"] = rad_on
        if tort_on:
            pe["min_branch_um"] = min_branch_um_v
    pe["morph_enabled"] = morph_on
    if morph_on:
        pe["morph_branch"] = morph_flags["branch"]
        pe["morph_endpoints"] = morph_flags["endpoints"]
        pe["morph_length"] = morph_flags["length"]
        pe["morph_curvature"] = morph_flags["curvature"]
        pe["morph_hdm"] = morph_flags["hdm"]
        pe["morph_lac"] = morph_flags["lac"]
        pe["morph_fd"] = morph_flags["fd"]
        pe["morph_gaps"] = morph_flags["gaps"]
        if morph_flags["lac"]:
            pe["lac_box_sizes_px"] = list(lac_boxes)
        if morph_flags["fd"]:
            pe["fractal_box_sizes_px"] = list(fd_boxes)
    pe["texture_enabled"] = tex_on
    if tex_on:
        pe["quant_levels"] = qlevels
        pe["glcm_gray_min"] = gray_min
        pe["glcm_gray_max"] = gray_max
        pe["glcm_distances_px"] = list(glcm_dists)
        pe["texture_props"] = [k for k, on in tex_props.items() if on]
        pe["glcm_per_distance"] = bool(glcm_per_distance)
    pe["emit_fiber_mask_png"] = emit_mask
    pe["emit_straightness_png"] = emit_str
    pe["emit_glcm_png"] = emit_glcm
    pe["emit_morph_summary"] = emit_morph_sum
    pe["emit_json_sidecar"] = emit_json
    pe["emit_npz"] = emit_npz_v
    parameters_echo = pe

    try:
        import scipy

        scipy_version = scipy.__version__
    except Exception:
        scipy_version = "unknown"
    try:
        import skimage

        skimage_version = skimage.__version__
    except Exception:
        skimage_version = "unknown"

    versions_block = OrderedDict(
        [
            ("fiberlib", fiberlib_version),
            ("extension", str(extension_version)),
            ("python", sys.version.split()[0]),
            ("numpy", np.__version__),
            ("scipy", scipy_version),
            ("scikit_image", skimage_version),
        ]
    )

    run_block = OrderedDict(
        [
            ("timestamp_utc", datetime.datetime.now(datetime.timezone.utc).isoformat()),
            ("run_id", str(uuid.uuid4())),
        ]
    )

    # ---- Boundary mask: supplied array, else bbox fallback ----
    if boundary_mask is not None:
        boundary_mask = np.asarray(boundary_mask)
        if boundary_mask.ndim == 3:
            boundary_mask = boundary_mask[..., 0]
        thr = 127 if boundary_mask.max() > 1 else 0.5
        boundary_mask = boundary_mask > thr
        if boundary_mask.shape != (rh, rw):
            raise ValueError(
                f"boundary_mask shape {boundary_mask.shape} != region ({rh}, {rw})"
            )
        logger.info("Boundary mask: %d inside pixels", int(boundary_mask.sum()))
    else:
        boundary_mask = np.zeros((rh, rw), dtype=bool)
        y0 = max(0, by)
        y1 = min(rh, by + bh)
        x0 = max(0, bx)
        x1 = min(rw, bx + bw)
        if y1 > y0 and x1 > x0:
            boundary_mask[y0:y1, x0:x1] = True
        logger.info("Using bbox boundary mask (default whole-region when unset)")

    # ---- Dilated zone (before segmentation: Otsu / triangle fit inside it) ----
    # A caller that knows the whole outline (the Java side, for every tile)
    # supplies the zone; otherwise it is computed from the boundary mask.
    if zone_mask is not None:
        zone_mask = np.asarray(zone_mask).astype(bool)
        if zone_mask.shape != (rh, rw):
            raise ValueError(f"zone_mask shape {zone_mask.shape} != region ({rh}, {rw})")
    else:
        dilation_px = max(1, int(round(border_um / px_um)))
        zone_mask = dil.compute_border_zone_mask(
            # "whole" is the annotation as drawn, holes left out; the bands run
            # along the outer edge, so they fill holes first.
            boundary_mask, dilation_px, mode=zone, fill_holes=zone not in ("whole", "annotation")
        )["zone_mask"]

    # ---- Pixels above the user's fixed ceiling (debris) leave the analysis ----
    ignored = None
    if seg_src != "existing":
        ignored = seg.ignored_pixels(image_rgb, seg_chan, ignore_above_v)
        if ignored is not None:
            ignored = ignored & zone_mask  # what leaves the zone is what is reported
            zone_mask = zone_mask & ~ignored

    # ---- Segmentation ----
    seg_details = None
    if seg_src == "existing":
        if existing_fiber_mask is not None:
            fiber_mask = np.asarray(existing_fiber_mask).astype(bool)
            if fiber_mask.shape != (rh, rw):
                raise ValueError(
                    f"existing_fiber_mask shape {fiber_mask.shape} != region ({rh}, {rw})"
                )
        elif existing_mask and os.path.exists(existing_mask):
            crop = None
            if int(existing_mask_full_w or 0) > 0 and int(existing_mask_full_h or 0) > 0:
                crop = {
                    "full_w": int(existing_mask_full_w),
                    "full_h": int(existing_mask_full_h),
                    "offset_x": float(region_offset_x),
                    "offset_y": float(region_offset_y),
                    "downsample": float(analysis_downsample or 1.0),
                }
            fiber_mask = seg.load_existing_mask(existing_mask, image_rgb.shape[:2], crop=crop)
        else:
            raise FileNotFoundError(
                "Use existing fiber mask is selected but no mask was given"
                + (f": the mask file {existing_mask!r} does not exist" if existing_mask else "")
            )
    else:
        seg_details = {}
        fiber_mask = seg.segment_internal(
            image=image_rgb,
            channel=seg_chan,
            threshold_method=thr_method,
            manual_threshold=manual_thr,
            manual_response_threshold=manual_resp,
            ridge_filter=rf,
            sigma_min=smin,
            sigma_max=smax,
            sigma_step=sstep,
            min_fiber_area_px=min_area,
            invert_intensity=invert_intensity_v,
            rolling_ball_radius=rolling_ball_radius_v,
            project_threshold_norm=project_threshold_norm_v,
            fit_mask=zone_mask,
            ignore_above=ignore_above_v,
            details=seg_details,
        )
    logger.info(
        "Fiber mask: %d pixels (%.2f%% coverage)",
        int(fiber_mask.sum()),
        100.0 * float(fiber_mask.sum()) / fiber_mask.size,
    )

    analysis_mask = fiber_mask & zone_mask
    logger.info(
        "Zone: %d px, fiber-in-zone: %d px",
        int(zone_mask.sum()),
        int(analysis_mask.sum()),
    )

    # ---- Fiber-angle map (geometric: tangent of the skeleton) ----
    skeleton, fiber_angles_deg = straight.skeletonize_and_tangents(analysis_mask)

    _scalar_cache = []
    _fibers_cache = []

    def _value_scalar():
        """rgb_to_value(image_rgb), computed once for Radon and texture."""
        if not _scalar_cache:
            _scalar_cache.append(rgb_to_value(image_rgb))
        return _scalar_cache[0]

    def _fibers():
        """trace_fibers(skeleton), traced once for straightness and curvature."""
        if not _fibers_cache:
            _fibers_cache.append(straight.trace_fibers(skeleton))
        return _fibers_cache[0]

    # One distance transform of the fiber mask serves the annotation and the
    # per-window gap statistics; they differ only in which centres count.
    gap_dist = morph.gap_distance(fiber_mask) if (morph_on and morph_flags["gaps"]) else None

    # ---- Window grid (axial circular stats) ----
    window_grid = None
    if win_on:
        window_px = max(2, int(round(win_um / px_um)))
        overlap_frac = max(0.0, min(0.95, win_overlap_pct / 100.0))
        stride_px = max(1, int(round(window_px * (1.0 - overlap_frac))))
        window_grid = win.compute_windows(
            fiber_angles_deg, analysis_mask, window_px, stride_px=stride_px
        )
        window_grid["window_um"] = float(win_um)
        # Per-window HDM: fiber in zone / zone pixels in the window, the same
        # ratio as the annotation-level hdm_coverage. Through fiberlib 0.3.11
        # it divided by the window area instead, which made it exactly
        # fiber_coverage_percent / 100.
        zone_px = win.window_counts(zone_mask, window_px, stride_px, window_grid["grid_shape"])
        with np.errstate(divide="ignore", invalid="ignore"):
            window_grid["hdm"] = np.where(
                zone_px > 0, window_grid["n_pixels"] / np.maximum(zone_px, 1), np.nan
            )
        logger.info(
            "Windows: %s grid, window=%dpx stride=%dpx",
            window_grid["grid_shape"],
            window_px,
            stride_px,
        )

    # ---- Build result dict ----
    result = OrderedDict()
    result["versions"] = versions_block
    result["run"] = run_block
    result["parameters"] = parameters_echo

    result["region"] = {
        "width": rw,
        "height": rh,
        "offset_x": int(region_offset_x),
        "offset_y": int(region_offset_y),
    }
    result["pixel_size_um"] = px_um
    result["angle_convention"] = ANGLE_CONVENTION
    result["border_zone_width_um"] = border_um
    result["zone_mode"] = zone
    # Additive scalars count only the owned core; ratios below stay whole-tile,
    # because a ratio is already normalised and does not double-count.
    core = _core_slice(fiber_mask.shape)
    _c = (lambda m: m & core) if core is not None else (lambda m: m)
    fiber_px_v = int(_c(fiber_mask).sum())
    zone_px_v = int(_c(zone_mask).sum())
    fiber_in_zone_v = int(_c(analysis_mask).sum())
    region_px_v = int(core.sum()) if core is not None else int(rh * rw)
    result["fiber_pixels"] = fiber_px_v
    result["zone_pixels"] = zone_px_v
    result["fiber_in_zone_pixels"] = fiber_in_zone_v
    result["region_pixels"] = region_px_v
    if ignored is not None:
        result["ignored_above"] = {"gray_level": ignore_above_v, "zone_pixels": int(_c(ignored).sum())}
    result["fiber_coverage_zone_percent"] = (
        100.0 * fiber_in_zone_v / zone_px_v if zone_px_v > 0 else None
    )
    result["fiber_coverage_region_percent"] = (
        100.0 * fiber_px_v / region_px_v if region_px_v > 0 else None
    )
    result["zone_area_um2"] = float(zone_px_v) * (px_um * px_um)
    # Inputs of the run checks; returned beside the result, not written to results.json.
    check_inputs = chk.measure(image_rgb, seg_chan, seg_details, _c(zone_mask), _c(analysis_mask))
    seg_details = None
    result["fiber_in_zone_area_um2"] = float(fiber_in_zone_v) * (px_um * px_um)

    # ---- Family: straightness ----
    if st_on:
        s_block = OrderedDict()
        if tort_on:
            tort = straight.compute_skeleton_tortuosity(
                analysis_mask,
                window_grid=window_grid,
                min_branch_px=max(1, int(round(min_branch_um_v / px_um))),
                skeleton=skeleton,
                fibers=_fibers(),
            )
            # chord/arc summary statistics over fibers traced through
            # crossings. See straightness.compute_skeleton_tortuosity for
            # what each one is and why the length-weighted mean and the
            # 10th percentile respond more strongly than the plain mean.
            for _k in (
                "mean_tortuosity",
                "mean_straightness_len",
                "straightness_p10",
                "straightness_median",
                "straightness_sd",
                "wavy_fraction",
                "median_fiber_len_px",
            ):
                s_block[_k] = float(tort.get(_k, float("nan")))
            s_block["n_segments"] = int(tort.get("n_segments", 0))
            if window_grid is not None and "per_window_tortuosity" in tort:
                window_grid["tortuosity"] = tort["per_window_tortuosity"]
            if window_grid is not None and "per_window_n_fibers" in tort:
                window_grid["n_fibers"] = tort["per_window_n_fibers"]
        if rad_on:
            scalar = _value_scalar()
            radon_out = straight.compute_radon_scalar(scalar, analysis_mask)
            # compute_radon_scalar measures the rho FWHM in pixels and leaves
            # the conversion to its caller, which is here. Without this the
            # key ships a pixel count under a _um name.
            radon_out["fwhm_rho_um"] = float(radon_out["fwhm_rho_um"]) * px_um
            s_block["radon"] = {k: float(v) for k, v in radon_out.items()}
        result["straightness"] = s_block

    # ---- Family: morphometrics ----
    if morph_on:
        m_block = OrderedDict()
        if morph_flags["hdm"]:
            m_block["hdm_coverage"] = float(morph.hdm(analysis_mask, zone_mask))
        if morph_flags["length"]:
            m_block["total_length_px"] = int(morph.total_length_px(_c(skeleton)))
            m_block["total_length_um"] = float(m_block["total_length_px"] * px_um)
        if morph_flags["branch"] or morph_flags["endpoints"]:
            bp, ep = morph.branch_endpoint_counts(skeleton)
            if morph_flags["branch"]:
                m_block["branch_points"] = int(bp)
            if morph_flags["endpoints"]:
                m_block["endpoints"] = int(ep)
        if morph_flags["curvature"]:
            m_block["mean_curvature_per_um"] = float(
                morph.mean_curvature(
                    skeleton, segment_len_px=max(2, int(round(2.0 / px_um))), fibers=_fibers()
                )
                / max(px_um, 1e-9)
            )
        if morph_flags["fd"]:
            m_block["fractal_dimension"] = float(
                morph.fractal_dimension(skeleton, fd_boxes)
            )
        if morph_flags["lac"]:
            lac = morph.lacunarity(analysis_mask, lac_boxes)
            m_block["lacunarity_mean"] = (
                float(np.nanmean(list(lac.values()))) if lac else float("nan")
            )
            m_block["lacunarity_per_box"] = {int(k): float(v) for k, v in lac.items()}
        if morph_flags["gaps"]:
            # Counted in the owned core only, so a tiled run counts each gap
            # once; the Java merge combines tiles by gap_count and maximum.
            gap = morph.gap_analysis(fiber_mask, _c(zone_mask), dist=gap_dist)
            m_block["gap_mean_um"] = float(gap["mean_gap_px"] * px_um)
            m_block["gap_max_um"] = float(gap["max_gap_px"] * px_um)
            m_block["gap_count"] = int(gap["n_gaps"])
        result["morphometrics"] = m_block

    _fibers_cache.clear()  # the traced fibers are not needed past this point

    # ---- Family: texture (GLCM) ----
    if tex_on:
        scalar = _value_scalar()
        scale = seg.full_scale(image_rgb)
        # glcm_gray_max 0 is the full scale.
        value_range = (0.0, 1.0)
        if gray_max > 0:
            if gray_max <= gray_min or gray_min < 0 or gray_max > scale:
                raise ValueError(
                    f"GLCM gray range {gray_min:g} to {gray_max:g} does not fit this image,"
                    f" whose gray levels run 0 to {scale:g}"
                )
            value_range = (gray_min / scale, gray_max / scale)
        tex_block = tex.compute_glcm_window(
            image_scalar=scalar,
            fiber_mask=analysis_mask,
            window_grid=window_grid,
            quant_levels=qlevels,
            distances_px=glcm_dists,
            props=[k for k, on in tex_props.items() if on],
            per_distance=bool(glcm_per_distance),
            value_range=value_range,
        )
        result["texture"] = {
            "props": [k for k, on in tex_props.items() if on],
            "distances_px": list(glcm_dists),
            "quant_levels": int(qlevels),
            "gray_min": gray_min if gray_max > 0 else 0.0,
            "gray_max": gray_max if gray_max > 0 else scale,
            **tex.level_use(scalar, analysis_mask, qlevels, value_range, scale),
            "mean_per_prop": {
                k: float(np.nanmean(v))
                for k, v in tex_block.get("per_window", {}).items()
            },
        }
        if window_grid is not None:
            window_grid["texture"] = tex_block.get("per_window", {})
            if "per_window_by_distance" in tex_block:
                window_grid["texture_by_distance"] = tex_block["per_window_by_distance"]

    # ---- Per-window morphometric arrays ----
    if morph_on and window_grid is not None:
        pw_morph = morph.per_window_morphometrics(
            skeleton=skeleton,
            fiber_mask=analysis_mask,
            window_px=int(window_grid["window_px"]),
            stride_px=int(window_grid["stride_px"]),
            grid_shape=window_grid["grid_shape"],
            lac_boxes=lac_boxes,
            fd_boxes=fd_boxes,
            segment_len_px=max(2, int(round(2.0 / px_um))),
            flags=morph_flags,
            zone_mask=zone_mask,
            gap_fiber_mask=fiber_mask,
            gap_dist=gap_dist,
        )
        if "total_length_px" in pw_morph:
            pw_morph["total_length_um"] = pw_morph["total_length_px"] * px_um
        if "mean_curvature_per_px" in pw_morph:
            pw_morph["mean_curvature_per_um"] = pw_morph["mean_curvature_per_px"] / max(
                px_um, 1e-9
            )
        if "gap_mean_px" in pw_morph:
            pw_morph["gap_mean_um"] = pw_morph["gap_mean_px"] * px_um
        if "gap_max_px" in pw_morph:
            pw_morph["gap_max_um"] = pw_morph["gap_max_px"] * px_um
        window_grid["morphometrics"] = pw_morph

    # ---- Coverage gate ----
    if window_grid is not None and min_window_cov_pct > 0:
        n_pix_grid = window_grid.get("n_pixels")
        win_px = int(window_grid.get("window_px", 0))
        window_area_px = float(win_px) * float(win_px) if win_px > 0 else 0.0
        if n_pix_grid is not None and window_area_px > 0:
            coverage_grid = 100.0 * n_pix_grid.astype(np.float64) / window_area_px
            invalid = coverage_grid < min_window_cov_pct
            window_grid["_invalid_below_coverage"] = invalid
            for key, arr in list(window_grid.items()):
                if key in (
                    "_invalid_below_coverage",
                    "window_px",
                    "stride_px",
                    "window_um",
                    "grid_shape",
                ):
                    continue
                if (
                    isinstance(arr, np.ndarray)
                    and arr.shape == invalid.shape
                    and arr.dtype.kind == "f"
                ):
                    arr[invalid] = np.nan
            tex_blocks = [window_grid.get("texture")]
            by_d = window_grid.get("texture_by_distance")
            if isinstance(by_d, dict):
                tex_blocks += list(by_d.values())
            for tex_block in tex_blocks:
                if not isinstance(tex_block, dict):
                    continue
                for k, v in tex_block.items():
                    if (
                        isinstance(v, np.ndarray)
                        and v.shape == invalid.shape
                        and v.dtype.kind == "f"
                    ):
                        v[invalid] = np.nan
            morph_block_g = window_grid.get("morphometrics")
            if isinstance(morph_block_g, dict):
                for k, v in morph_block_g.items():
                    if (
                        isinstance(v, np.ndarray)
                        and v.shape == invalid.shape
                        and v.dtype.kind == "f"
                    ):
                        v[invalid] = np.nan
            logger.info(
                "Coverage gate: %d/%d windows dropped at <%.1f%% coverage",
                int(invalid.sum()),
                int(invalid.size),
                min_window_cov_pct,
            )

    # ---- Sidecars (only when an output_dir is provided) ----
    if out_dir:
        if window_grid is not None:
            windows_json = os.path.join(out_dir, "windows.json")
            meta_for_windows = OrderedDict(
                [
                    ("versions", versions_block),
                    ("run", run_block),
                    ("parameters", parameters_echo),
                    ("angle_convention", ANGLE_CONVENTION),
                ]
            )
            fio.save_windows_json(
                window_grid,
                windows_json,
                meta=meta_for_windows,
                pixel_size_um=px_um,
            )
        if emit_npz_v and window_grid is not None:
            npz_path = os.path.join(out_dir, "window_metrics.npz")
            npz_arrays = {
                k: v for k, v in window_grid.items() if isinstance(v, np.ndarray)
            }
            tex_npz = window_grid.get("texture")
            if isinstance(tex_npz, dict):
                for k, v in tex_npz.items():
                    if isinstance(v, np.ndarray):
                        npz_arrays[f"texture_{k}"] = v
            morph_npz = window_grid.get("morphometrics")
            if isinstance(morph_npz, dict):
                for k, v in morph_npz.items():
                    if isinstance(v, np.ndarray):
                        npz_arrays[f"morph_{k}"] = v
            if npz_arrays:
                fio.save_window_metrics_npz(npz_arrays, npz_path)

        # ---- Overlays (PNGs) ----
        if emit_mask:
            rndr.render_fiber_mask(
                analysis_mask, os.path.join(out_dir, "fiber_mask_overlay.png")
            )
        if (
            emit_str
            and st_on
            and window_grid is not None
            and "tortuosity" in window_grid
        ):
            rndr.render_window_heatmap(
                window_grid["tortuosity"],
                window_grid,
                os.path.join(out_dir, "straightness_overlay.png"),
                rh,
                rw,
                cmap_name="viridis",
            )
        if (
            emit_glcm
            and tex_on
            and window_grid is not None
            and "texture" in window_grid
        ):
            tex_per_window = window_grid["texture"]
            for prop_name, arr in tex_per_window.items():
                if arr is None:
                    continue
                try:
                    rndr.render_window_heatmap(
                        arr,
                        window_grid,
                        os.path.join(out_dir, f"texture_{prop_name}_overlay.png"),
                        rh,
                        rw,
                        cmap_name="magma",
                    )
                except Exception as exc:
                    logger.warning(
                        "Could not render texture overlay for %s: %s", prop_name, exc
                    )

        if emit_morph_sum and "morphometrics" in result:
            summary_path = os.path.join(out_dir, "morphometrics_summary.txt")
            with open(summary_path, "w", encoding="ascii") as fh:
                for k, v in result["morphometrics"].items():
                    if isinstance(v, dict):
                        fh.write(f"{k}:\n")
                        for kk, vv in v.items():
                            fh.write(f"  {kk}: {vv}\n")
                    else:
                        fh.write(f"{k}: {v}\n")

        # Morph heatmaps follow the morphometrics and window settings alone, not
        # the fiber-mask overlay checkbox.
        if morph_on and window_grid is not None:
            # Build a per-window "is this window inside the analysis zone?"
            # boolean grid the same way GLCM gates its per-window arrays --
            # any zone-mask pixel in the cell means the window is in-bounds.
            # Without this, ring-shaped annotations render the bounding-box
            # corners as 0-valued viridis (dark purple) instead of the
            # transparent the user expects, because n_pixels / n_fibers are
            # integer arrays that stay at 0 outside the ring.
            wpx = int(window_grid["window_px"])
            spx = int(window_grid["stride_px"])
            hw, ww = window_grid["grid_shape"]
            zone_included = np.zeros((hw, ww), dtype=bool)
            for iy in range(hw):
                y0 = iy * spx
                y1 = min(zone_mask.shape[0], y0 + wpx)
                if y1 <= y0:
                    continue
                for ix in range(ww):
                    x0 = ix * spx
                    x1 = min(zone_mask.shape[1], x0 + wpx)
                    if x1 <= x0:
                        continue
                    if zone_mask[y0:y1, x0:x1].any():
                        zone_included[iy, ix] = True

            # Windows below the coverage gate are transparent in every heatmap,
            # including the ones built from integer counts (n_pixels, n_fibers),
            # which the gate above cannot set to NaN in place.
            below_gate = window_grid.get("_invalid_below_coverage")
            if below_gate is not None and below_gate.shape == zone_included.shape:
                zone_included &= ~below_gate

            def _zone_masked(arr):
                """Float copy of arr, NaN outside the zone and below the coverage gate."""
                if arr is None:
                    return None
                a = np.asarray(arr, dtype=np.float32).copy()
                if a.shape != zone_included.shape:
                    return a
                a[~zone_included] = np.nan
                return a

            n_pix_masked = _zone_masked(window_grid.get("n_pixels"))
            rndr.render_morphometrics_overlay(
                {**window_grid, "n_pixels": n_pix_masked},
                os.path.join(out_dir, "morphometrics_overlay.png"),
                rh,
                rw,
            )

            morph_per_window = OrderedDict()
            if "n_pixels" in window_grid and window_grid["n_pixels"] is not None:
                n_pix_grid = window_grid["n_pixels"]
                window_area_px = float(window_grid["window_px"]) ** 2
                if window_area_px > 0:
                    cov = 100.0 * n_pix_grid.astype(float) / window_area_px
                    morph_per_window["fiber_coverage_percent"] = _zone_masked(cov)
                    morph_per_window["hdm"] = _zone_masked(window_grid["hdm"])
            if "n_fibers" in window_grid and window_grid["n_fibers"] is not None:
                morph_per_window["ridge_count"] = _zone_masked(window_grid["n_fibers"])
            morph_extra = window_grid.get("morphometrics")
            if isinstance(morph_extra, dict):
                for k, arr in morph_extra.items():
                    if isinstance(arr, np.ndarray):
                        morph_per_window[k] = _zone_masked(arr)
            for prop_name, arr in morph_per_window.items():
                if arr is None:
                    continue
                try:
                    rndr.render_window_heatmap(
                        arr,
                        window_grid,
                        os.path.join(out_dir, f"morph_{prop_name}_overlay.png"),
                        rh,
                        rw,
                        cmap_name="viridis",
                    )
                except Exception as exc:
                    logger.warning(
                        "Could not render morph overlay for %s: %s", prop_name, exc
                    )

        if emit_json:
            fio.save_results_json(result, os.path.join(out_dir, "results.json"))

    logger.info("Fiber analysis complete")
    return {
        "result": result,
        "window_grid": window_grid,
        "fiber_mask": fiber_mask,
        "analysis_mask": analysis_mask,
        "skeleton": skeleton,
        "check_inputs": check_inputs,
    }
