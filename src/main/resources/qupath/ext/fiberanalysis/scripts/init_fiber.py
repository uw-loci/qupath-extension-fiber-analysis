"""
Appose worker initialization for Fiber Analysis.

Called once via pythonService.init() when the Python subprocess starts. Sets
up persistent globals that remain available across all task() calls.

CRITICAL: All output goes to sys.stderr, NOT sys.stdout. Appose uses stdout
for its JSON-based IPC protocol.

Inputs from the Java side (prepended to this script body):
    fiberlib_dir  : str, absolute path to the directory CONTAINING the
                    `fiberlib` package on disk (so sys.path append finds
                    `fiberlib`). Provided by ApposeFiberService.initialize().
"""
import sys
import os
import logging
import threading
import time

logging.basicConfig(
    level=logging.INFO,
    stream=sys.stderr,
    format="%(asctime)s - %(name)s - %(levelname)s - %(message)s",
)
logger = logging.getLogger("fiber.appose")

try:
    # Non-interactive matplotlib backend before any pyplot import.
    import matplotlib
    matplotlib.use("Agg")

    # Make the unpacked fiberlib package importable.
    if "fiberlib_dir" in globals() and fiberlib_dir not in sys.path:
        sys.path.insert(0, fiberlib_dir)
        logger.info("Added fiberlib_dir to sys.path: %s", fiberlib_dir)

    import numpy
    import scipy
    import skimage
    import fiberlib
    from fiberlib import _version as _fl_version

    fiberlib_version = getattr(_fl_version, "__version__", "unknown")
    logger.info("Fiber Analysis packages loaded successfully")
    logger.info("  fiberlib:     %s", fiberlib_version)
    logger.info("  numpy:        %s", numpy.__version__)
    logger.info("  scipy:        %s", scipy.__version__)
    logger.info("  scikit-image: %s", skimage.__version__)

    init_error = None

except Exception as e:
    logger.error("Failed to initialize fiberlib: %s", e, exc_info=True)
    fiberlib_version = "unknown"
    init_error = str(e)
