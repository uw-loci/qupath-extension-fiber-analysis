# Fiber Analysis developer glossary

One name per concept in new code, comments and docs. The project-wide rules are in
`agents/extension-team/shared/NAMING_AND_CONCEPTS.md` (QPSC monorepo); this file adds the terms
specific to Fiber Analysis and lists the names that must not change. The *replaces* column lists
spellings still found in the code; rename them only when the file is being changed for another
reason. Nothing in the last section is ever renamed.

## Terms

| Concept | Use | Replaces |
|---|---|---|
| Search area | which annotations a run analyzes (`selected`, `all`, `class`) | "scope", "targets" |
| Zone | the part of an annotation analyzed: `whole`, `inside`, `outside` or `both`, with a border zone width in um | "region" (a region is what is read) |
| Region | the rectangle read from the image for one annotation or tile, in full-resolution pixels | "zone", "window" |
| Window | one square of the measurement grid inside a region; size in um, overlap in percent | "tile", "patch" |
| Core | the central part of a window that belongs to no neighbor; one classified detection | "cell" |
| Tile | one piece of a region too large to read at once; tiles are merged before results are written | "window" |
| Segmentation source | `internal` (the extension thresholds a channel) or `existing` (a pixel classifier, an object class or a mask file) | "mask mode" |
| Threshold / cut | the normalized intensity fibers are cut at; `ThresholdIdentity` says how it was obtained and what it applies to | "level" |
| Calibration | a project-wide threshold fitted once from chosen images (`calibration_<name>.json`) | "preset" |
| Image pixel size | the calibration of the image itself. Unknown stays unknown: a run that asks for it refuses the image (`MissingPixelSizeException`) | a default pixel size |
| Pixel size override | a pixel size the user typed, used only when "Use image pixel size" is unticked | "fallback" |
| Analysis downsample | the factor the region is read at; the analyzed pixel size is image pixel size x downsample | "scale" |
| Length in um | `Um` suffix on our identifiers (`pixelSizeUm`, `borderZoneUm`); QuPath API names stay | `...Microns` |
| Density map | a per-image OME-TIFF of fiber measures on a grid, with one channel per measure (`DensityChannelSpec`) | "heatmap" (a heatmap is a picture in a run folder) |
| Density channels entry | a project entry that shows an image with its density map as extra channels | "overlay entry" |
| Run | one execution with a run ID, a params hash and a run folder | "job" |
| Params hash | the same for the same settings; a run ID is new every run | "config id" |
| Canceled | `canceled` in prose, UI text and new identifiers; existing `cancelled` identifiers stay until their file is rewritten | `cancelled` in text |
| Color | `color` in prose, UI text and new identifiers | `colour` |

## Look-alikes that stay separate

| Pair | Difference |
|---|---|
| window / tile / region | unit of measurement / unit of reading a large region / what one annotation needs read |
| zone / search area | part of each annotation / which annotations |
| threshold method / threshold | how the cut is chosen (manual, Otsu, triangle, project calibration) / the number |
| pixel size override / image pixel size | typed by the user / read from the image |
| params.json / results.json | what was asked for / what was measured |
| Run dialog settings / model settings | a trained window classifier carries its own window size, overlap, radii and segmentation; Apply never uses the Run dialog's |

## Never change

These are contracts with saved preferences, projects, files on disk, users' scripts or the bundled
Python (`fiberlib` and `scripts/*.py`). A rename breaks one of them. Add to them, do not rename or
remove.

- **Preference keys**: the 69 keys created in `preferences/FiberAnalysisPreferences` with the
  prefix `fiberanalysis.` (for example `env.baseDir`, `env.lastBuiltDir`, `searchArea`,
  `borderZoneUm`, `useImagePixelSize`, `pixelSizeOverrideUm`, `analysisDownsample`,
  `segSource`, `thresholdMethod`, `windowSizeUm`, `windowOverlapPercent`, `glcmDistancesUm`,
  `outputDir`), and the words stored in them (`selected` / `all` / `class`, `whole` / `inside` /
  `outside` / `both`, `internal` / `existing`, the threshold-method names). The shared key
  `appose.gpuDevice` belongs to `service/ApposeGpu`.
- **Run parameters**: the component names of the `FiberAnalysisParams` record are the keys of
  `params.json` (read back by `FiberAnalysisBatchDialog.loadParamsFromJson`). `DensityMapJobSpec` JSON
  (`<image>_density_params.json`, read by `DensityMapJobSpec.fromJson`) and the calibration JSON
  (`use_image_pixel_size`, `pixel_size_override_um`, ...) likewise. Old files must keep loading.
- **Entry metadata keys** (`ThresholdIdentity`, `DensityChannelAttacher`):
  `Fiber threshold (annotations)`, `Fiber threshold (density map)`, `Fiber analysis`,
  `Fiber source image`, `Fiber map`.
- **Object metadata keys**: `run_id`, `params_hash`, `annotation_index`
  (`CollagenObjectBuilder`), `fiber_analysis.threshold`, `fiber_analysis.run_id`,
  `fiber_analysis.params_hash`, `fiber_analysis.classifier_id`, `fiber_analysis.overrides`,
  `fiber_analysis.provisional`.
- **Measurement names** written to objects: those built in Java (`Area um^2`, `Area px^2`,
  `Parent annotation index`, `FiberAnalysis params hash (num)`, `Window grid x`,
  `Window grid y`, `Max probability`, `Margin (top1 - top2)`, `Novelty p`, `Abstained`,
  `Overridden`, `Provisional`, `P(<class>)`, `Lacunarity (box ...)`, and the `Density: ` prefix
  of sampled map values) and every measurement name returned by `fiberlib`, which Java writes
  through unchanged. Users' saved scripts, exported tables and downstream statistics key on
  these strings.
- **`PathClass` names** we create: `FiberAnalysis-Window`, and the preview marker class
  `Fiber-Preview-Region` (`FiberSegmentationPreviewWindow`), which runs skip by name.
- **Files and folders**: run folder `<base>/<yyyyMMdd_HHmmss>_<hash8>/` with `params.json`,
  `params.txt`, `rerun.groovy`, `run_notes.txt`, `threshold.json`, `existing_mask.json` and
  per-annotation folders holding `results.json`; `<project>/fiber-analysis/density-maps/`
  with `<image>_density.ome.tif`, `<image>_density_params.json`, `_params.txt` and
  `_rerun.groovy`; `<project>/fiber-analysis/calibration_<name>.json` and
  `calibration_<name>_rerun.groovy`.
- **Classes and methods the rerun scripts call** (`rerun/*.groovy.template`; copies are already
  in users' run folders): `FiberAnalysisBatchDialog.loadParamsFromJson(Path)`,
  `FiberAnalysisParams`, `new FiberAnalysisWorkflow(null)` and
  `runForAnnotations(params, annotations, imageData, null)`, `RerunAnnotations.select(...)`,
  `new FiberDensityMapWorkflow()` and `runForEntries(...)`,
  `FiberDensityMapWorkflow.DensityMapJobSpec.fromJson(File)`,
  `FiberCalibrationRunner.run(project, cfg, null)` with `CalibrationConfig` and
  `CalibrationResult`. They are in `analysis/`, not in a `scripting/` package, and are frozen
  all the same.
- **Appose keys and script names**: the task inputs and outputs exchanged with
  `scripts/run_fiber_analysis.py`, `density_tile.py`, `calibrate_threshold.py`,
  `fit_glcm_range.py`, `preview_segmentation.py`, `window_features.py`, `window_context.py`,
  `train_window_classifier.py`, `apply_window_classifier.py`, `init_fiber.py`. Java and Python
  change together, in one commit, with the `fiberlib` version dance when `fiberlib` changes.
- **Environment name** `qupath-fiber-analysis` (a rename orphans the folder on every user's
  disk); `pixi.toml` and `pixi.lock`.
- **Service entries** in `META-INF/services`: `qupath.ext.fiberanalysis.FiberAnalysisExtension`
  and the image-server builder `qupath.ext.fiberanalysis.analysis.DensityChannelsServerBuilder`
  (density channels entries in saved projects are reopened through it).
- **Files shared by copy** with the other Appose extensions (`service/ApposeEnvLocation`,
  `ApposeSupport`, `ApposeTaskRunner`, `ApposeArrays`, `ApposeGpu`, their tests and the fake
  worker): changed in every copy at once with `tools/check_appose_copies.py`, never here alone.

No other repository imports a Fiber Analysis class.
