"""Numbers the run checks need, measured on the analyzed pixels.

The checks themselves (limits, findings, the message) are in the Java class
RunChecks; this module only measures, so a tiled run can add its tiles up.

Measured per region:
    histogram       the values the threshold was applied to, over the analysis
                    zone (minus ignored pixels and never-imaged blocks), in
                    bins of one gray level (or 1/65535 of a ridge response)
    empty blocks    zone pixels in BLOCK x BLOCK blocks that are 0 in every channel
    clipped         fiber pixels at the data type's maximum
"""
import numpy as np

from . import segmentation as seg

BLOCK = 16
"""Side of a never-imaged block, in pixels."""

RESPONSE_BIN = 1.0 / 65535.0
"""Bin width for a ridge response: the same 65536 steps a 16-bit image has."""


def empty_blocks(image, block=BLOCK):
    """Pixels in whole blocks that are 0 in every channel (never imaged).

    Blocks sit on a grid from the region's top-left corner; a partial block at
    the right or bottom edge is never counted as empty.

    Args:
        image: (H, W) or (H, W, C) array as loaded.
        block: block side in pixels.

    Returns:
        (H, W) bool.
    """
    a = np.asarray(image)
    h, w = a.shape[:2]
    any_ch = a.reshape(h, w, -1).any(axis=2)
    hb, wb = h // block, w // block
    out = np.zeros((h, w), dtype=bool)
    if hb == 0 or wb == 0:
        return out
    nonzero = any_ch[: hb * block, : wb * block].reshape(hb, block, wb, block).any(axis=(1, 3))
    out[: hb * block, : wb * block] = np.repeat(np.repeat(~nonzero, block, axis=0), block, axis=1)
    return out


def measure(image, channel, details, zone, fiber):
    """The run-check inputs of one region.

    Args:
        image:   the source array as loaded.
        channel: the source channel choice.
        details: what :func:`segmentation.segment_internal` filled in, or None
                 when the fiber mask came from elsewhere (no threshold).
        zone:    (H, W) bool, the analysis zone the region owns, without
                 ignored pixels.
        fiber:   (H, W) bool, fiber in that zone.

    Returns:
        dict, JSON-ready: unit, bin_width, cut, counts ([[bin, count], ...]),
        zone_pixels, empty_block_zone_pixels, fiber_pixels, clipped_fiber_pixels,
        data_max.
    """
    zone = np.asarray(zone, dtype=bool)
    fiber = np.asarray(fiber, dtype=bool)
    empty = empty_blocks(image)
    scale = float(seg.full_scale(image))
    gray = seg.pick_channel(image, channel) * np.float32(scale)
    out = {
        "zone_pixels": int(zone.sum()),
        "empty_block_zone_pixels": int((empty & zone).sum()),
        "fiber_pixels": int(fiber.sum()),
        "clipped_fiber_pixels": int((fiber & (gray >= np.float32(scale) - np.float32(0.5))).sum()),
        "data_max": scale,
        "block_px": BLOCK,
    }
    if details is None or "scalar" not in details:
        out.update(unit=None, bin_width=None, cut=None, counts=[])
        return out
    response = bool(details.get("response"))
    factor = float(details["full_scale"])  # gray level per unit of the scalar; 1.0 for a response
    width = RESPONSE_BIN if response else 1.0
    values = np.asarray(details["scalar"], dtype=np.float64)[zone & ~empty] * factor
    bins = np.rint(np.clip(values, 0.0, None) / width).astype(np.int64)
    counts = np.bincount(bins) if bins.size else np.zeros(0, dtype=np.int64)
    nz = np.nonzero(counts)[0]
    out.update(
        unit="response" if response else "gray level",
        bin_width=width,
        cut=float(details["cut"]) * factor,
        counts=[[int(i), int(counts[i])] for i in nz],
    )
    return out
