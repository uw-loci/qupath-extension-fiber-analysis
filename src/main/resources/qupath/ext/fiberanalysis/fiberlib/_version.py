"""Single source of truth for the bundled fiberlib version.

Bumped in lockstep with REQUIRED_FIBERLIB_VERSION in ApposeFiberService.java
WHENEVER any fiberlib/*.py file changes. The Java side caches the unpacked
fiberlib/ directory on disk and re-extracts only when this version differs
from the one stored in <env>/fiberlib_pkg/fiberlib/_installed_version.txt --
forgetting the bump means users keep running stale Python.

0.2.0 (2026-05-27):
  - segmentation.py: invert_intensity, rolling_ball_radius, project_otsu
    threshold method, project_threshold_norm kwarg on segment_internal
  - io.py: per-window fiber_coverage_percent
  - render.py: magenta fiber-mask overlay (was light grey, effectively invisible)

0.2.1 (2026-05-27):
  - segmentation.py apply_ridge_filter: black_ridges=False default (was
    silently defaulting to True via scikit-image, which made Frangi /
    Sato / Meijering hunt the dark GAPS between bright fibers instead of
    the fibers themselves). Tied to invert_intensity so DAB workflows
    still get black_ridges=True.
  - segmentation.py pick_channel: proper bit-depth-aware normalisation
    (16-bit grayscale was being divided by 255, producing values up to
    257 instead of ~1.0 -- broke downstream Otsu / Frangi sigma
    expectations).
"""

__version__ = "0.4.14"

# 0.2.2 (2026-05-27):
#   - io.py: per-window `included` flag (False when the parent script set
#     `_invalid_below_coverage[iy, ix]` due to the min-window-coverage gate).
#     Below-threshold cells now write a stub entry with no metrics; the
#     Java side filters PathObject creation accordingly.
#
# 0.2.3 (2026-05-27):
#   - morphometrics.py: new per_window_morphometrics() function. Returns
#     per-window arrays for total_length_px, branch_points, endpoints,
#     mean_curvature_per_px, fractal_dimension, lacunarity_box_<N> +
#     lacunarity_mean, gap_mean_px / gap_max_px. Replaces the previous
#     "only HDM / coverage / ridge count have per-window heatmaps"
#     editorial -- the user chooses window size + overlap, so we emit
#     per-window everything that can be expressed per window and let
#     them decide what is meaningful at their scale.
#   - io.py: flattens window_grid["morphometrics"] sub-dict into each
#     window entry so pd.json_normalize(windows) sees them as flat
#
# 0.2.4 (2026-05-31):
#   - NEW pipeline.py: the full orchestration is now a callable library
#     function `fiberlib.analyze(image, ...)` (numpy in -> result dict out),
#     with no Appose/QuPath dependency. __init__.py re-exports analyze +
#     sanitize_json. scripts/run_fiber_analysis.py became a thin wrapper that
#     unpacks the Appose globals, loads the PNGs, and calls analyze(). No
#     behavior change to the QuPath path; this just makes the same pipeline
#     importable for tests / batch / the collagen-phantom tooling. A repo-root
#     pyproject.toml makes `pip install -e .` expose `import fiberlib`.
#     columns next to n_fiber_px / tortuosity_median.
#
# 0.2.5 (2026-06-07):
#   - pipeline.py morph rendering: NaN-mask per-window arrays against a
#     `zone_included` boolean grid (any zone_mask pixel in the window cell)
#     before handing them to render_window_heatmap. Fixes ring annotations
#     (e.g. tumor circles with N-um border zone) where the morph heatmaps
#     were papering the full bounding box with 0-valued viridis dark-purple
#     in the corners, suggesting "value=0 there" when actually "outside the
#     analysis zone". GLCM rendered correctly because its per-window arrays
#     are NaN-initialised and only filled where fiber_mask has signal; morph
#     uses raw integer n_pixels / n_fibers grids which stay 0 in empty
#     corners. The same zone gate now applies to the legacy
#     morphometrics_overlay.png (HDM) too.
#
# 0.2.6 (2026-09-10):
#   - segmentation.py segment_internal: the per-region min-max stretch now runs
#     ONLY when a ridge filter produced a response. It previously ran always,
#     including with ridge_filter='none', which undid the absolute bit-depth
#     scaling pick_channel had just applied. A manual threshold was therefore a
#     percentile of each region's own dynamic range, not a gray level: the same
#     setting of 128 cut at raw 32896, 6124 and 6012 in three 16-bit regions
#     differing only in range. Manual is now an absolute cut in the source
#     image's own gray levels (4500 cuts at 4500, every region, every image).
#     Otsu / triangle are unaffected -- a min-max stretch is affine, so it moved
#     their threshold without moving the partition. threshold_scalar takes the
#     divisor as manual_full_scale; new full_scale() mirrors scale_to_unit.
#     Rolling-ball no longer rescales by its own max on the absolute path.
#   - scripts/calibrate_threshold.py: same change, and it matters more here --
#     min-max stretching EACH region before pooling the histogram gave every
#     region its own scale, which is precisely the per-region adaptivity the
#     project calibration exists to remove. The pooled histogram is now a real
#     project-wide absolute one when no ridge filter is in play.
#   - segmentation.py: resolved threshold logged at INFO for every method, so
#     an otsu / triangle / project_otsu run records what it actually cut at.
#
# 0.2.7 (2026-09-10):
#   - segmentation.py: _scale_to_unit is now public scale_to_unit, because two
#     other modules needed it and had each grown their own wrong version.
#   - pipeline.py rgb_to_value: scaled by dtype instead of dividing by 255
#     unconditionally -- the same defect pick_channel's docstring says was fixed
#     in 0.2.1, still live here. On a uint16 region it returned values up to
#     257, and texture.quantise then divided by 255 a SECOND time to bring them
#     back. 255*255 is 65025, not 65535, so GLCM ran on values ~0.8% low and
#     only worked at all because both bugs were present.
#   - texture.py quantise: trusts its documented [0,1] input and only clips.
#     Also drops a dead `whole` assignment.

# (0.2.8 through 0.3.2 -- the tiling / owned-core, whole-zone, channel-picker
#  and project-calibration work -- were shipped without an entry here. Noted
#  rather than reconstructed after the fact.)
#
# 0.3.3 (2026-10-05):
#   The whole orientation family was measuring nothing. Three independent
#   defects, all found by running the synthetic phantoms in
#   tools/collagen-phantom-creation and comparing against the generator's
#   own inputs.
#
#   - straightness.skeletonize_and_tangents: the per-pixel tangent was taken
#     from the gradient AT the skeleton pixel. The skeleton lies on the ridge
#     crest of the smoothed mask, where the gradient vanishes by construction
#     -- measured magnitude 0.001 on-skeleton against 0.145 one pixel out on
#     the flank -- so arctan2(gx, -gy) collapsed to arctan2(0, 0) == 0 and
#     every fiber read as horizontal. On the known-angle phantoms the mean
#     absolute error was 26.3 deg and 90 deg read as 0. Replaced with a
#     structure tensor integrated over tensor_sigma, using a Scharr gradient
#     (np.gradient biases 30 and 60 deg toward 45 by about 2 deg): mean
#     absolute error 0.07 deg, worst case 0.16 deg. This feeds mean_angle_deg
#     and order_parameter, so both were affected.
#   - straightness.skeletonize_and_tangents: the angle field is now dense over
#     the fiber mask instead of skeleton-only. windows.compute_windows gates a
#     window on min_pixels, defaulting to 10% of the window AREA -- a
#     threshold inherited from ppm_library, where the orientation map is
#     dense. A one-pixel-wide skeleton can never reach it, so the axial stats
#     were silently dropped: 7,891 of the 7,935 scored windows on the
#     MH_Colon run carried a null mean_angle_deg and order_parameter.
#   - straightness.compute_radon_scalar: the angular profile was
#     sino.sum(axis=0). The Radon transform conserves mass, so every column of
#     the sinogram sums to the same total and that profile is constant in
#     theta by construction (measured CV 0.04% raw, 0.6% after chord
#     normalisation). It pinned ai at 0.1018 against an isotropic floor of
#     exactly 0.1, entropy at 7.4918 against a log2(180) ceiling of 7.4919,
#     and fwhm_theta_deg at 180.0 for every image ever analysed, and left
#     theta_star_deg reading the argmax of numerical noise -- errors of 63 to
#     89 deg, with true 30, 45 and 60 all returning about 148. Orientation
#     lives in how CONCENTRATED each projection is, so the profile is now the
#     per-angle variance over rho, guarded to |rho| <= 0.8R because the
#     chord normalisation divides by a quantity that goes to zero at the rim.
#     theta_star_deg is also converted into image-angle convention (0
#     horizontal), matching mean_angle_deg; skimage peaks at 90 - A for a
#     fiber at image angle A. pmr is now the peak-to-mean of the angular
#     profile rather than of the raw sinogram.
#
#   Validated against tools/collagen-phantom-creation: theta_star_deg and
#   per-window mean_angle_deg exact to 0.2 deg on the known-angle series, and
#   ai / entropy / pmr / fwhm_theta_deg / order_parameter each rank the
#   alignment sweep at Spearman |rho| >= 0.93 against the generator's order
#   parameter (1.0000 down to 0.0203). Nine regression tests added; all nine
#   fail against the 0.3.2 code, and the old test_windows_axial_stats was
#   removed because it asserted only that the order parameter was HIGH --
#   which a collapsed angle field satisfies perfectly, every window agreeing
#   on the same wrong value.

# 0.3.4 (2026-10-05):
#   Fiber tracing. The skeleton of overlapping collagen is a network, not a
#   set of separate fibers, and the code was measuring the pieces between
#   crossings.
#
#   - straightness: branch points were found with a raw 8-neighbour count.
#     A rasterised diagonal runs as a staircase, and a staircase corner has
#     three neighbours while being topologically ordinary, so every corner
#     read as a branch. Measured on the waviness phantoms, 65% to 97% of the
#     branch points found that way are corners; wav-00 -- straight horizontal
#     fibers with 69 real junctions -- reported 2,245. New crossing_numbers()
#     (Rutovitz) and junction_mask() do the test properly, and walk_segments
#     no longer cuts a fiber at its own rasterisation. Endpoints keep the
#     neighbour-count test, which is correct for them and which the crossing
#     number is not.
#   - morphometrics.branch_endpoint_counts: same fix. branch_points is a
#     shipped measurement and was inflated by between 2x and 30x.
#   - straightness.trace_fibers: NEW. Follows a fiber through a junction by
#     choosing the continuation whose direction best matches the one
#     arriving, refusing joins sharper than MAX_LINK_TURN_DEG. Even with
#     correct junctions there are ~22 real crossings per fiber on these
#     phantoms, so cutting at every one measured fragments: at wav-55 the
#     median piece was 28 px against a drawn length of 160. Linking roughly
#     doubles the median traced length (wav-12: 38 -> 92 px) and widens the
#     straightness response to waviness by a third (p10 range 0.339 ->
#     0.450). compute_skeleton_tortuosity and morphometrics.mean_curvature
#     both now run on traced fibers.
#   - compute_skeleton_tortuosity: new summary statistics beside the existing
#     mean -- mean_straightness_len (length-weighted; a 3-px stub no longer
#     counts as much as a 300-px fiber), straightness_p10 / _median / _sd,
#     wavy_fraction, and median_fiber_len_px, which is the number that says
#     whether the rest describe fibers or fragments. The order statistics are
#     marked UNCOMBINABLE across tiles, because a mean of medians is not a
#     median.
#
#   mean_tortuosity keeps its name although it computes chord/arc, which is
#   CT-FIRE's STRAIGHTNESS (1.0 straight, falling as a fiber waves) and not
#   tortuosity. The name is already in shipped results.json files and QuPath
#   measurement tables; renaming it is a separate, deliberate break.
#
#   Validated against tools/collagen-phantom-creation: straightness mean,
#   length-weighted mean, p10, wavy_fraction and curvature all rank BOTH the
#   waviness series and the jaggedness series at Spearman |rho| = 1.000. The
#   jaggedness series had never been tested.

# 0.3.5 (2026-10-10):
#   Groundwork for the window region classifier. No model yet; this is the
#   feature side only.
#
#   - morphometrics.per_window_morphometrics: the per-window branch mask used
#     a raw neighbour count while the per-annotation branch_endpoint_counts
#     had been corrected in 0.3.4 to the Rutovitz crossing number, so the two
#     reported different numbers for the same skeleton. Measured on wav-25:
#     the per-window rule gave 7,296 branches against the correct 2,493, a
#     2.9x inflation. Both now use junction_mask for branches and a neighbour
#     count for endpoints, and a regression test asserts the per-window counts
#     sum to the per-annotation total over a tiled region.
#   - NEW wfeatures.py: the poolable feature bank. A feature that is a fixed
#     function of additive per-pixel accumulators over the window is four
#     lookups into a summed-area table, so the whole bank costs
#     O(tile_pixels) -- independent of stride. Measured on a 2048x2048
#     phantom at a 289 px window: 64 windows and 9,801 windows both take
#     about 3.5 s. A 6 um label grid therefore costs the same as a 100 um
#     one, which is what makes a fine classifier map affordable.
#
#     Summed-area tables rather than uniform_filter, for two reasons: the SAT
#     is exact about where the window sits, and compute_windows anchors at the
#     top-left (iy*stride) while a filter centres, so an origin mistake would
#     shift the whole map by half a window with every number still plausible;
#     and the SAT is evaluated only at the window corners rather than at every
#     pixel. One table is built at a time and freed. All accumulation is
#     float64: a float32 running sum over 1.6e7 ones has an eps of 2.
#
#     The bank fixes three feature defects in passing. Straightness and
#     curvature are painted onto every pixel of their fiber and pooled, giving
#     a LENGTH-WEIGHTED mean instead of binning each fiber into one window by
#     its centroid -- which left most windows empty once the stride got small.
#     Counts are emitted as densities per um2, so a feature does not change
#     meaning when the window size changes. Windows clamped at the region edge
#     are emitted and flagged `partial` with their true smaller support as the
#     denominator, closing the trailing strip that floor division leaves in no
#     window at all; predict on them, never train on them.
#
#     mean_angle_deg is computed but listed in EXCLUDED_FROM_MODEL: absolute
#     axial orientation is a property of how the section was mounted, so a
#     model that sees it will memorise it and fail on the next slide.
#
#   Validated by test_wfeatures_pooling.py: pooled counts are bit-exact
#   against windows.compute_windows across seven geometries including a
#   one-pixel stride, and the order parameter agrees to 3.4e-15 when the
#   reference is given a float64 angle field. Against the float32 field it
#   actually ships, the two differ by 1e-7 and the pooled one is the more
#   accurate; that gap is pinned by its own test so a future real discrepancy
#   is not waved away as "just float32".

# 0.3.6 (2026-10-10):
#   P1 of the region classifier: the validity layer. Still no model -- this is
#   the machinery that decides whether a model may be fitted and whether its
#   score means anything.
#
#   - NEW wsplits.py: leave-one-slide-out and grouped k-fold, plus the
#     pre-training viability gate. The split unit is the SLIDE and a random
#     split over windows is not offered, because overlapping windows share
#     most of their pixels, windows in one annotation share one labelling
#     decision, and fields on one slide share thickness, staining and
#     illumination. random_window_split() exists only to quantify the
#     optimism that would buy, and says so in its own docstring.
#   - NEW wvalidate.py: grouped cross-validation with a mandatory
#     per-held-out-slide table, a cluster bootstrap over slides, a
#     permutation null that shuffles whole annotations within their own
#     slide, the leakage gap, and three baselines including a single-feature
#     threshold chosen inside the training folds.
#
#   Both are numpy-only on purpose. scikit-learn is not in this environment
#   and these splitters are a few lines each, so keeping the validity layer
#   dependency-free means it runs in CI in milliseconds against a synthetic
#   table with no images. scikit-learn arrives with the model, later.
#
#   Metrics beyond balanced accuracy are deliberately NOT computed here.
#   Python emits confusion counts; the Java side turns them into the full
#   battery through the confusion-matrix extension, so there is one
#   implementation of kappa rather than two that must be kept agreeing.
#
#   Measured on the synthetic fixtures in test_wvalidate_stats.py, which have
#   no images at all:
#     - On data whose ONLY signal is slide identity, a random window split
#       reports balanced accuracy 1.000 and the slide-grouped split 0.250.
#       That 0.750 gap is what a naive cross-validation would have claimed.
#       On a genuinely generalising signal the same gap is 0.000.
#     - On slides that separate to different degrees (per-slide accuracy 0.52
#       to 1.00), resampling windows gives [0.696, 0.771] and resampling
#       slides gives [0.594, 0.872] -- 3.7x wider. The narrow interval
#       excludes most of the per-slide performance it claims to summarise.
#     - The permutation null rejects real signal (p < 0.05) and spares pure
#       noise, and can never report exactly zero.
#
#   The viability gate blocks rather than warns when grouped validation is
#   impossible: fewer than 3 slides, a class on fewer than 2 slides, a class
#   under 30 windows. It excludes and NAMES features rather than imputing
#   them -- a constant column, one missing in more than 20% of windows
#   (tortuosity_median was null in 7,891 of 7,935 windows on the real
#   MH_Colon run), and an exact duplicate, which is what hdm is of
#   fiber_coverage_percent in every sidecar written to date. A test asserts
#   every blocking message states a number and is long enough to act on.

# 0.3.7 (2026-10-10):
#   P2: the phantom suite, end to end on synthetic collagen with known
#   classes. harness/phantom_classifier_suite.py, seven tasks, all passing.
#
#   - wvalidate.permutation_importance: out-of-fold permutation importance,
#     measured on held-out slides. Impurity importance is computed on the
#     training data, is biased toward continuous features and scores pure
#     noise above zero; under collinearity it also splits arbitrarily between
#     duplicate columns. The docstring records the mirror-image failure of
#     the permutation version, because the suite then walked straight into it.
#
#   Results at six seeds, 768 px, nearest-centroid (P2 tests the FEATURES and
#   the validation machinery, not a model; the real estimator arrives in P3
#   and slots into the same harness):
#
#     T0  negative control   0.513  [0.426, 0.601]  p = 1.0000
#     T1  alignment          0.811  [0.770, 0.845]  p = 0.0099
#     T2  shape              0.968  [0.959, 0.981]  p = 0.0099
#     T3  thickness          1.000  [1.000, 1.000]  p = 0.0792
#     T4  realistic          0.959  [0.930, 0.988]  p = 0.0099
#     T5  TACS-2 vs 3        0.682  [0.624, 0.742]  p = 0.0792
#     T5b TACS, shape gone   0.573  [0.555, 0.587]  p = 0.0792
#
#   The must-fail test took three attempts, all wrong the same way: assuming
#   feature families are independent when the geometry couples them.
#
#     TACS-2 vs TACS-3 was supposed to be unlearnable, since TACS class is
#     defined relative to the tumour boundary and no feature encodes a
#     boundary-relative angle. It separated at 0.682. Not a leak: a fiber
#     tangential to a circle of radius r HAS curvature 1/r while a radial
#     fiber is straight, so tangency leaves a rotation-invariant signature.
#     Measured over four seeds, straightness 0.8115-0.8285 for TACS-2 against
#     0.8445-0.8701 for TACS-3, no overlap.
#
#     Ablating the shape family was then supposed to make it unlearnable. It
#     still separated at 0.573, led by branch_to_endpoint_ratio: radial
#     fibers CONVERGE on the tumour, so radiality changes local density and
#     crossing frequency too.
#
#     T2 was supposed to show that an orientation feature must not lead a
#     shape task. A crimped fiber sweeps through angles inside the window, so
#     the order parameter responds to waviness directly.
#
#   T0 is the sound control: two phantom sets from identical generator
#   parameters differing only in seed, labelled arbitrarily. No signal by
#   construction, so any separation is a pipeline defect and cannot be
#   explained away by geometry. It sits at 0.513 with p = 1.0000.
#
#   Two defects in the harness itself, both found by running it:
#     - It printed balanced accuracy 0.917 for a task its own viability gate
#       had just BLOCKED. A block now stops the task and emits no score.
#     - The phantom cache key ignored the generator arguments, so changing a
#       parameter silently reused the previous render and the fix appeared to
#       do nothing. The key now hashes the arguments.
#
#   Known limitation, documented rather than hidden: the permutation null is
#   underpowered on the two-class tasks, which have one annotation per class
#   per seed, so permuting within a seed is a coin flip. T3 separates
#   perfectly on every held-out seed and still reports p = 0.079. Read p on
#   those tasks as "not informative", not "not significant".

# 0.3.8 (2026-10-10):
#   P3, first half: the model layer. scikit-learn enters the environment,
#   pinned to 1.9.* to match QP-CAT, with joblib. pixi.toml and pixi.lock
#   move together (pre-push phase 1d enforces it); the numpy <2.0 pin held at
#   1.26.4. CI's pip line and import check gained scikit-learn too, or the
#   new tests would have been skipped there rather than run.
#
#   - NEW wmodel.py, the ONLY module in fiberlib that imports scikit-learn,
#     so the feature bank and the whole validity layer stay runnable without
#     it. HistGradientBoosting by default because it routes NaN natively, and
#     "this measurement is undefined here" is both common and informative --
#     tortuosity_median was null in 7,891 of 7,935 windows on the real run.
#     A RandomForest cannot, so when one is asked for the median is imputed
#     AND a <feature>_isnan indicator appended, keeping the fill visible to
#     the model and to the reader.
#
#   Most of the module is refusal, and that is the point:
#     - A feature-set mismatch is refused and CANNOT be overridden, including
#       the same features in a different order. A model scores columns by
#       position, so a reorder reads one measurement as another and nothing
#       about the output looks wrong.
#     - A pixel-size difference above 2% is refused. This is the subtle one:
#       matching the window size in MICRONS is not sufficient, because
#       lacunarity, gap statistics and texture are computed over box sizes in
#       PIXELS. A 100 um window is 289 px at 0.3464 um/px and 200 px at 0.5,
#       and the same feature name then means a different measurement.
#     - Different segmentation settings are refused; the fiber mask defines
#       every feature.
#     - A newer schema is refused rather than guessed at, and a different
#       scikit-learn version is refused rather than trusting an unpickle that
#       merely did not raise.
#     - The validation verdict is written INTO the artifact, so a model that
#       failed its own checks says so wherever it travels rather than only in
#       the dialog that was dismissed.
#
#   Probability columns are indexed by GLOBAL class, not by the classes that
#   happened to appear in a training fold -- a fold missing a class would
#   otherwise shift every column after it and attribute probabilities to the
#   wrong classes with nothing visibly wrong.
#
#   Calibration, abstention and the risk-coverage curve are here too. Novelty
#   is a Mahalanobis chi-square p and explicitly NOT a posterior: a
#   closed-set softmax has to put its mass on a class it knows, so it is
#   confidently wrong on tissue it has never seen, and novelty is the only
#   signal that catches it. It returns NaN rather than a confident number
#   when the covariance is singular. calibration_note() always states that a
#   calibrated probability is calibrated against the TRAINING class mix,
#   which is the most likely way a probability map misleads.
#
#   The phantom harness gained --model, so the identical seven tasks can be
#   re-scored with the real estimator, and --perms / --imp-repeats, because
#   the permutation null is n_perm * n_folds model fits and dominates
#   everything else once the estimator is not a matrix multiply.
#
#   29 tests, most of them about what the layer declines to do. 100 Python
#   tests in total.

# 0.3.10 (2026-10-14):
#   - intensity.py (new): threshold-free channels. "Signal density" is the
#     window mean of the intensity segmentation sees (channel pick, inversion,
#     rolling ball), as a fraction of the channel's full scale -- never
#     rescaled per image, so slides acquired the same way compare. "Intensity
#     coherence" is (l1-l2)/(l1+l2) of the image's structure tensor summed
#     over the window, so orientation strength no longer has to come from the
#     segmented mask, which over-reads coverage by 20-30 points on the bio-*
#     phantoms. Prompted by PyTextureAnalysis (Kulkarni,
#     doi:10.5281/zenodo.7562833; GPL, no code taken).
#   - segmentation.flatten_background: the invert + rolling-ball step pulled
#     out of segment_internal so both paths share it. Behaviour unchanged.
#   - density_tile.py: signal_density and intensity_coherence channels; reads
#     a halo-padded tile and reports only its core (crop_*), so no filter sees
#     a tile edge as the end of the tissue; pixel mode samples every
#     pixel_step pixels so a whole slide fits in memory, normalises a window
#     hanging off the slide by its in-image part instead of zero padding, and
#     counts branch points by crossing number (it still used >= 3 neighbours).
#   - wfeatures / window_features.py: signal_density, signal_sd,
#     intensity_coherence, gradient_energy (raw channel, unmasked); the same
#     halo crop.
#
#   Requires the Java side of the same change: the density map's tiles used
#   to drop every window that straddled a seam and, unless the tile width was
#   a whole number of strides, slot most windows one cell off.

# 0.3.11 (2026-10-14):
#   - render.py: matplotlib.cm.get_cmap was removed in matplotlib 3.9, and the
#     bundled lock has pinned matplotlib-base 3.11.2 since the lock was
#     introduced, so every run that reached the straightness or GLCM heatmap
#     failed with "module 'matplotlib.cm' has no attribute 'get_cmap'". Found
#     by the first live run of the bundled lock in QuPath (the Python tests
#     run on the system matplotlib, which still has it). Now uses the
#     matplotlib.colormaps registry, present since 3.5.
#   Written on 2026-10-13 as 0.3.9 but never committed; 0.3.10 shipped first
#   without it, so it needs its own bump for installed copies to re-extract.

# 0.4.0 (2026-10-20): four measurements change meaning. Values are NOT
# comparable with runs made under 0.3.x.
#   - morphometrics.gap_analysis / per-window gaps: a gap is reported as its
#     WIDTH (twice the distance to the nearest fiber at a gap centre; the
#     diameter of the largest empty circle), where 0.3.x reported the radius.
#     Only gap centres inside the analysis zone count (0.3.x counted the empty
#     read margin around an annotation, which in "whole" mode was often the
#     largest "gap"), and distances are measured to every fiber, not only
#     those in the zone. A centre whose empty circle reaches the edge of the
#     array is dropped (its bounding fiber may be out of view; a fiber-free
#     tile reported 424 um "gaps"), no gap is NaN rather than 0, and the
#     annotation-level count is restricted to the owned core and reported as
#     morphometrics.gap_count so the Java tile merge can weight by it.
#   - analyze(zone_mask=...): the Java side now rasterises the analysis zone
#     from the whole annotation outline and passes it (run_fiber_analysis.py
#     zone_mask_path). A tile computing the band from its own part of the
#     outline missed band pixels whose nearest edge was in another tile
#     (0.9% of the zone on a 63-tile ellipse).
#   - result["region_pixels"]: the owned region's pixel count, so the tile
#     merge can recompute fiber_coverage_region_percent from totals.
#   - texture.py: background is a separate code dropped from the
#     co-occurrence matrix, so only fiber-fiber pairs count. 0.3.x read
#     background as gray level 0, and its pairs made contrast and entropy
#     track coverage. A window with no fiber-fiber pair is NaN.
#   - segmentation.threshold_scalar / segment_internal: fit_mask; the pipeline
#     fits Otsu / triangle on the analysis zone, not the whole read region,
#     so the margin read around an annotation no longer moves its threshold.
#     (Tiled annotation runs now get one zone-fitted threshold for the whole
#     annotation from the Java side, instead of one per tile.)
#   - per-window hdm: fiber in zone / zone pixels in the window, the same
#     ratio as the annotation-level hdm_coverage. 0.3.x divided by the window
#     area, so it was exactly fiber_coverage_percent / 100. density_tile.py
#     no longer writes hdm: with no zone it is always coverage / 100.
#   - windows.window_counts: box sums on the window lattice.
#   - scripts/calibrate_threshold.py (not fiberlib, ships beside it):
#     region_pixel_um + *_um inputs convert the filter sizes per region, so a
#     pool over images of different pixel sizes filters each at the same
#     physical scale. Used by every pooled threshold, including the run-wide
#     one annotation runs now fit and project calibration.

# 0.4.1 (2026-10-21):
#   - segmentation.apply_ridge_filter: responses on one absolute scale, 1.0 =
#     a full-contrast fiber at the smallest sigma. Frangi gets a fixed gamma
#     from a reference ridge (scikit-image picked it from each image),
#     Meijering is computed without scikit-image's per-image max division,
#     and all three are divided by their reference-ridge response.
#     segment_internal no longer min-max stretches the response per region,
#     and a Manual cut with a ridge filter is manual_response_threshold on
#     that scale. Calibrations and window classifiers made with a ridge filter
#     before this are refused (no "response_scale" in their record).
#   - segment_internal / calibrate_threshold: with Invert intensity AND a
#     ridge filter, the response was inverted a second time (the filter
#     already looks for dark ridges), so the mask picked the background
#     (Sato, Meijering) or everything (Frangi). Fixed.
#   - flatten_background: the rescale option is gone.

# 0.4.2 (2026-10-21):
#   - segmentation.resolve_threshold: the cut threshold_scalar applies, on its
#     own. segment_internal(return_threshold=True) returns it with the mask, so
#     the segmentation preview can say which value it cut at and whether the
#     run will cut at the same one.

# 0.4.3 (2026-10-25):
#   - texture.compute_glcm_window(per_distance=True) / analyze(glcm_per_distance=True),
#     off by default: with two or more GLCM distances, each
#     window also carries the value at each distance alone
#     (``per_window_by_distance``; windows.json ``texture_by_distance``), next
#     to the average over all of them, which is unchanged.
#   - Same results, less work, measured on a 7830 px PDAC_1 tile:
#     segmentation.pick_channel takes HSV V as the channel maximum instead of
#     converting the whole tile to HSV (24 s); compute_skeleton_tortuosity
#     reuses the pipeline's skeleton (8 s); the annotation and per-window gap
#     statistics share one distance transform (18 s); Radon and texture share
#     one value scalar.
#
# 0.4.4 (2026-10-26):
#   - Same results, less work, measured on the same PDAC_1 tile (105 s -> 88 s,
#     every windows.json and results.json value identical):
#     straightness._trace_links looks each skeleton pixel's neighbours up in an
#     8-bit mask built once with numpy instead of indexing the array per
#     neighbour; the annotation's straightness and mean curvature share one
#     trace_fibers pass (fibers=) instead of tracing the whole tile twice;
#     morphometrics.mean_curvature takes every path's step lengths in one numpy
#     call. Traced paths are identical, pixel for pixel and in order.
#
# 0.4.5 (2026-10-30):
#   - calibrate_threshold: pooled histogram of 65536 bins, not 4096. A pooled
#     Otsu or Triangle cut could land only on 16-count steps, about 16 possible
#     cuts on a retardance image spanning 200-470.
#   - segment_internal(return_threshold=True) also returns the scalar's peak,
#     and preview_segmentation reports it, so a response cut no pixel reaches
#     can be named.
#
# 0.4.6 (2026-10-30):
#   - GLCM levels can span a gray range (analyze(glcm_gray_min, glcm_gray_max),
#     texture.quantise(value_range)) instead of the full 0-65535. 0 for the
#     maximum keeps the full scale, and its values do not change.
#   - results.json texture block: gray_min, gray_max, levels_holding_99pct,
#     fiber_gray_p1, fiber_gray_p99, clipped_percent. On a 7830 px PDAC_1
#     tile, 5 of 16 levels held 99% of fiber pixels at full scale and 15 of 16
#     on the fibers' own 1st-99th percentile range; a default run's
#     windows.json is unchanged from 0.4.5.
#
# 0.4.7 (2026-10-31):
#   - texture.range_from_histogram and scripts/fit_glcm_range.py: an automatic
#     GLCM gray range fitted once on sampled fiber pixels (1st to 99th
#     percentile, mean +/- 3 SD, or minimum to maximum).
#
# 0.4.8 (2026-11-09):
#   - straightness: neighbour counts and crossing numbers come from one 8-bit
#     ring code per pixel and two 256-entry tables; trace_fibers builds the
#     code once; _trace_links converts flat indices to (y, x) in one numpy
#     call. Output is bit-identical (198,672 fibers and 729 window traces on a
#     7830 px PDAC_1 tile); the tile went 85.8 -> 81.6 s on Linux.

# 0.4.9 (2026-11-27):
#   - segmentation.load_existing_mask reads .png as well as .tif/.npy/.npz,
#     and with crop= cuts a region out of a mask of the WHOLE image saved at
#     any uniform scale (nearest neighbor). analyze() takes
#     existing_mask_full_w/h and analysis_downsample for it. A region-sized
#     mask (crop=None) is what Java writes for the pixel-classifier and
#     object-class sources. Issue #1.
#   - pipeline.py: morphometric heatmaps no longer depend on the fiber-mask
#     overlay switch; the per-window coverage gate also hides windows in
#     heatmaps built from integer counts; heatmap_property removed (every
#     enabled GLCM property was always rendered).
#   - wmodel.py: apply selects the model's own feature columns by name, so a
#     column excluded at training no longer refuses every image; training
#     records the full and excluded column lists.
#   - straightness.compute_skeleton_tortuosity: a fiber counts in every window
#     whose box holds its center (was: center // stride, one window, wrong
#     with overlap > 0). Unchanged at 0 % overlap.
#   - segmentation.load_existing_mask: any non-zero color channel is fiber;
#     alpha is ignored (was: first channel only).

# 0.4.10 (2026-12-20):
#   - segmentation.scale_to_unit / full_scale: a float image outside [0, 1] is
#     refused instead of being rescaled to its own min and max (an image's own
#     range gives each image its own meaning of a gray level). Integer images
#     were and are divided by their bit depth.
#   - segmentation.resolve_threshold: an Otsu / Triangle cut with under 1% of
#     the fitted pixels above it is logged as captured by bright outliers
#     (debris); the cut itself is unchanged.

# 0.4.11 (2026-12-21):
#   - segmentation.ignored_pixels and segment_internal(ignore_above=): pixels
#     above one fixed source-channel gray level (debris; 0 = off) leave an
#     Otsu / Triangle fit and are never fiber. pipeline.analyze also takes them
#     out of the analysis zone and records result["ignored_above"].
#   - calibrate_threshold.py leaves them out of the pooled histogram;
#     density_tile.py and wfeatures.window_features(ignored=) leave them out of
#     signal density and intensity coherence (mean over the kept pixels);
#     preview_segmentation.py, fit_glcm_range.py, window_features.py pass the
#     value on.

# 0.4.12 (2026-12-26):
#   - NEW checks.py: measures what the run checks need on the analyzed pixels:
#     a histogram of the values the threshold was applied to (zone minus ignored
#     pixels and never-imaged 16 x 16 blocks), zone pixels in never-imaged
#     blocks, and fiber pixels at the data type's maximum.
#   - segment_internal(details=): hands back the thresholded values and the cut.
#   - pipeline.analyze returns out["check_inputs"]; run_fiber_analysis.py sends
#     it as check_inputs_json. results.json and every result value are unchanged.

# 0.4.13 (2026-12-26) -- RESULTS CHANGE:
#   - Every angle runs counterclockwise from horizontal, 0-180 deg, as seen on
#     screen, as in Fiber Tracing (straightness.skeletonize_and_tangents and
#     compute_radon_scalar theta_star_deg). Through 0.4.12 they ran clockwise:
#     a fiber rising to the right at 30 deg read 150. An angle a from before
#     reads (180 - a) % 180 now. Order parameter, dispersion and every
#     angle-difference feature are unchanged.
#   - results.json and windows.json meta record "angle_convention".

# 0.4.14 (2026-12-26) -- RESULTS CHANGE:
#   - pipeline.analyze without a zone_mask: zone mode "whole" is the boundary
#     mask as drawn, holes left out (was: holes filled). The band modes still
#     fill holes. QuPath runs build the zone in Java (AnalysisZone), changed
#     the same way.
