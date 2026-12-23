# SuperADD (standalone)

SuperADD from anomalib (`src/anomalib/models/image/super_add`), extracted so it
runs as plain PyTorch, with no anomalib or Lightning installed. The defaults
follow the paper (see [Paper settings](#paper-settings)); anomalib's behavior
stays available as options (`--preset anomalib`).

Paper: [SuperADD](https://arxiv.org/abs/2605.14808). Original code:
[LukasRoom/SuperADD](https://github.com/LukasRoom/SuperADD). License: Apache-2.0
(same as anomalib).

## Contents

| File                         | Taken from (anomalib)                                                                                                                                                          |
| ---------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `superadd/torch_model.py`    | `models/image/super_add/torch_model.py`; imports changed, `fp16_embedding_store` and `output_size` added, paper defaults                                                         |
| `superadd/components.py`     | `InferenceBatch` (`data/dataclasses/torch/base.py`), `DynamicBufferMixin` (`models/components/base/dynamic_buffer.py`), `GaussianBlur2d` (`models/components/filters/blur.py`) |
| `superadd/post_processor.py` | `models/image/super_add/post_processor.py` plus the normalization of `post_processing/post_processor.py`, without the Lightning hooks; the paper's mask post-processing added |
| `superadd/metrics.py`        | The default evaluator: `AUROC` (`metrics/auroc.py`) and `F1Score` (torchmetrics `BinaryF1Score`), image and pixel level; the paper's `pixel_AUROC_0.05` added                 |
| `superadd/visualization/`    | `visualization/image/functional.py` (unchanged) and `item_visualizer.py` (imports changed), with the `ImageVisualizer` defaults                                                |
| `superadd/utils.py`          | Pre-processing of `SuperADD.configure_pre_processor`, with anomalib's optional training augmentations and the paper's intensity scaling                                        |
| `example.py`                 | The training, calibration, test loop that Lightning and `Engine` run, with `--preset paper` (default) and `--preset anomalib`                                                  |

With `--preset anomalib --val-dir ...`, the same backbone weights and seed (and
without `--fp16-features`; with `--brightness`, also `--workers 0`, since worker
processes draw the augmentation from their own generators), these give exactly
the same results as anomalib:
pre-processed images and masks (also with brightness augmentation), memory
bank, raw and normalized scores and anomaly maps, thresholds, labels and masks,
metric values (plus `pixel_AUROC_0.05`) and visualization images. In your own
code, pass the anomalib values listed in [Paper settings](#paper-settings).

### Paper settings

Defaults taken from the paper ([arXiv:2605.14808](https://arxiv.org/abs/2605.14808))
only. The anomalib column gives the option value that restores anomalib's
behavior; `--preset anomalib` sets all of them.

| Paper (section)                                                                                                         | Option (`example.py`)          | Library                                                          | anomalib                  |
| ----------------------------------------------------------------------------------------------------------------------- | ------------------------------ | ---------------------------------------------------------------- | ------------------------- |
| Images downscaled by 0.625 (2.1.3)                                                                                      | `--scale 0.625`                | `build_transform(image_size)`                                    | `--image-size 448 448`    |
| Patches of 640 px with a minimum overlap of 128 px (2.1.2)                                                              | `--patch-size 640 --patch-overlap 128` | `SuperADDModel(patch_size=640, patch_overlap=128)`       | `448`, `16`               |
| Normalized pixel values scaled by a random factor in [0.8, 1.2] (2.1.3)                                                 | `--intensity-scale 0.8 1.2`    | `build_transform(..., intensity_scale=(0.8, 1.2))`               | off (`--brightness` instead) |
| No Gaussian blur of the anomaly map (2.1.4: distance maps averaged, nothing else)                                       | `--blur-sigma 0`               | `SuperADDModel(gaussian_blur_sigma=0.0)`                         | `4`                       |
| Anomaly map upscaled to 1/4 of the original resolution (2.1.4)                                                          | `--map-downscale 4`            | `model(images, output_size=(H // 4, W // 4))`                    | `0` (input resolution)    |
| Threshold from 1/s of the training images, not used for the memory bank (2.1.3)                                        | `--threshold-split S`          | (data split, `example.py`)                                       | `--val-dir`               |
| Threshold = 95th percentile of the anomaly map values x gain 1.3 to 1.5 (2.1.3)                                         | `--threshold-factor 1.4`       | `SuperADDPostProcessor(pixel_threshold_factor=1.4, samples_per_batch=None)` | `1.421`, `100000` |
| Threshold, closing with 16 line elements of radius 26 px at 0-180 deg combined by OR, zero padding 26 + 1, AND with the map at 0.8 x threshold, filling of closed regions (2.1.5) | `--closing-radius 26` | `SuperADDPostProcessor(closing_radius=26, closing_angles=16, closing_lower_factor=0.8)` | `0` (`None`) |
| Pixel F1 and AU-ROC_0.05 (2.2.2)                                                                                        | in `metrics.json`              | `Evaluator`: `pixel_F1Score`, `pixel_AUROC_0.05`                 | `pixel_AUROC_0.05` added  |

Exception: the memory bank subsampling is anomalib's, not the procedure of
section 2.1.3. The paper describes: compute the distances to the k = 100
nearest neighbors, set tau to the mean of all these distances, score each
feature by the number of neighbors closer than tau, sort ascending and keep
the first n, on random subsets. Implemented as written, this keeps the sparse
features first, and in a dense region (such as a uniform background) every
feature has the maximum score, so the region can lose all its prototypes; the
normal background then gets the highest anomaly scores. On MVTec AD 2 `vial`
(huge_plus, all other paper settings, seed 0):

| Subsampling                 | image AUROC | pixel AUROC | pixel F1 | pixel AUROC_0.05 |
| --------------------------- | ----------- | ----------- | -------- | ---------------- |
| Paper, as written (removed) | 0.645       | 0.414       | 0.000    | 0.498            |
| anomalib (used)             | 0.992       | 0.976       | 0.609    | 0.822            |

anomalib keeps each feature with probability `1 / (neighbors within r + 1)`
and grows `r` until at most n remain, so every region keeps prototypes in
proportion to its extent. Turning off the intensity scaling instead did not
change the paper-subsampling result (pixel AUROC 0.414).

Not given in the paper, chosen here:

- `S` of the threshold split: default 5 (every 5th training image, sorted by
  file name); try others with `--threshold-split`.
- Gain: 1.4, the middle of the paper's range.
- Line elements: 1 px thick, half-length 26 px from the center.
- Filling: holes of the mask (background regions not connected to the border).
- AU-ROC_0.05: standardized partial area under the pixel ROC curve up to FPR
  0.05 (McClish correction, as `sklearn.metrics.roc_auc_score(max_fpr=0.05)`:
  random = 0.5, perfect = 1), on the raw (not normalized) anomaly maps, used
  as they are: torchmetrics' `BinaryROC` would apply a sigmoid to each batch
  with a value outside [0, 1], so `PartialAUROC` stores the scores itself. With
  it, the large-backbone results on MVTec AD 2 `test_public` are within 4
  points of the paper's Table 1 in every category (mean 83.7 vs. 83.9).
- The image-level score, image threshold and min-max normalization are
  anomalib's; the paper has no image-level output.

### Speed and memory (not in the paper)

Set by `--preset paper`; `--preset anomalib` keeps anomalib's behavior. Check
the first three against your own results: they change the numbers slightly.

| Setting                                                                                                                                        | Option (`example.py`)                    | Library                                          | anomalib preset         |
| ---------------------------------------------------------------------------------------------------------------------------------------------- | ---------------------------------------- | ------------------------------------------------ | ----------------------- |
| Backbone in bfloat16 autocast; features cast back to float32, distances stay float32. Faster on GPUs with bfloat16 tensor cores (Ampere or newer) | `--backbone-bf16`                        | `SuperADDModel(backbone_bf16=True)`              | `--no-backbone-bf16`    |
| 50,000 features per layer in the memory bank (the paper gives no value): half the nearest-neighbor search at test time                        | `--memory-bank-size 50000`               | `SuperADDModel(max_database_size=50000)`         | `100000`                |
| Pixel ROC curves from counts per float16 value: constant memory instead of every pixel score; scores equal at float16 precision become ties     | `--no-exact-metrics`                     | `Evaluator(exact_pixel_curves=False)`            | `--exact-metrics`       |
| Images read by worker processes, test predictions post-processed, visualized and saved by worker processes while the GPU runs (same results)   | `--workers 4` (default for both presets) | -                                                | same                    |
| Training features in one buffer per layer, reserved before the first batch is stored (same results, no concatenation copy)                     | always                                   | `model.reserve_embedding_store(num_images)`      | same                    |

The buffer size comes from the data at run time: the number of training images
times the tokens per image and the feature size of the first batch's backbone
output. It is printed (`Reserving ... GB for the training features`), with a
warning if it exceeds the available memory.

On the synthetic test set (small backbone, random weights) the float16 pixel
curves differ from the exact ones by less than 1e-6 on raw maps. With
`--workers`, the summed post-processing and visualization times in
`timings.json` overlap with inference; `test: waiting for workers` is the time
the main process waited for them.

#### Measured on MVTec AD 2 `walnuts`

Same machine as in [Experiments](#experiments-mvtec-ad-2) (RTX 5070 Ti 16 GB,
30 GB RAM + 15 GB swap). `--preset paper` with the large backbone, `--seed 0`,
`--fp16-features`; 345 training images for the memory bank, 87 for the
threshold, 150 test images; images 1280 x 1536, anomaly maps 512 x 612.
Before: commit `85a98fa` (backbone in float32, 100,000 features per layer,
exact pixel curves, everything in the main process). After: commit `c3594ef`
with its defaults (bfloat16 backbone, 50,000 features, float16 pixel curves,
`--workers 4`).

| Step (ms/image unless noted)                   | Before  | After                                |
| ---------------------------------------------- | ------- | ------------------------------------ |
| Train: image loading                           | 128     | 1 (read ahead by the workers)        |
| Train: feature extraction                      | 852     | 304                                  |
| Train: memory bank subsampling                 | 61.7 s  | 59.0 s                               |
| Threshold: inference                           | 1353    | 543                                  |
| Test: inference                                | 1352    | 544                                  |
| Test: post-processing                          | 380     | 381 in the workers                   |
| Test: visualization and saving                 | 162     | 163 in the workers                   |
| Test: waiting for the workers                  | -       | 0.5 s in total                       |
| Test: metric computation                       | 6.7 s   | 0.0 s                                |
| **Total**                                      | 843.8 s | **301.6 s**                          |

| Metric           | Before | After  |
| ---------------- | ------ | ------ |
| image AUROC      | 0.9013 | 0.9187 |
| image F1         | 0.8316 | 0.8541 |
| pixel AUROC      | 0.9784 | 0.9767 |
| pixel F1         | 0.7631 | 0.7675 |
| pixel AUROC_0.05 | 0.9153 | 0.9105 |

- Speed: the backbone in bfloat16 is about 2.8 times faster
  (feature extraction), test inference about 2.5 times (backbone and the
  smaller memory bank). Image loading, post-processing and saving now overlap
  with the GPU, which stayed at 100 % for almost the whole run; before, its
  utilization dropped to 0-30 % while the CPU loaded or post-processed.
- Memory (after): 21.7 GB reserved for the training features; available RAM
  went from 28.6 GB at the start to a minimum of 6.3 GB at the end of feature
  extraction (about 22.3 GB used), and stayed above that while subsampling
  (16.6 GB available 30 s later), with no swapping (swap used 1442 to 1443 MB).
  Without the buffer, this run needed an estimated 27.1 GB. Shared memory
  peaked at 257 MB, GPU memory at 8.8 GB. The before run logged only vmstat's
  `free` (0.3 GB at the lowest), which leaves out reclaimable cache, so the two
  RAM figures are not directly comparable.
- Metrics: several settings changed between the two runs; their single
  effects are in the next table.

Single settings, same commit (`c3594ef`) and command, one run after another
with the options below added (the after run above is `new`):

| Run        | Options added                                                                  | Backbone | Memory bank | Total   | Feature extraction | Test inference | pixel F1 | pixel AUROC | pixel AUROC_0.05 | image AUROC | Min. available RAM |
| ---------- | ------------------------------------------------------------------------------ | -------- | ----------- | ------- | ------------------ | -------------- | -------- | ----------- | ---------------- | ----------- | ------------------ |
| `old`      | `--workers 0 --no-backbone-bf16 --memory-bank-size 100000 --exact-metrics`     | float32  | 100,000     | 832.6 s | 852 ms             | 1351 ms        | 0.7631   | 0.9784      | 0.9153           | 0.9013      | 6.5 GB             |
| `new_fp32` | `--no-backbone-bf16`                                                           | float32  | 50,000      | 620.2 s | 855 ms             | 1102 ms        | 0.7673   | 0.9775      | 0.9105           | 0.9139      | 6.5 GB             |
| `new_100k` | `--memory-bank-size 100000`                                                    | bfloat16 | 100,000     | 360.9 s | 304 ms             | 795 ms         | 0.7646   | 0.9785      | 0.9130           | 0.9104      | 6.3 GB             |
| `new`      | (none)                                                                         | bfloat16 | 50,000      | 301.6 s | 304 ms             | 544 ms         | 0.7675   | 0.9767      | 0.9105           | 0.9187      | 6.3 GB             |

- `old` gives the before run's metrics exactly: the pre-allocated buffers
  change nothing, and the before run's pixel AUROC_0.05 was not affected by
  the sigmoid that `PartialAUROC` now avoids.
- Time saved from `old` to `new` (531 s): bfloat16 319 s (`new_fp32` to
  `new`), the workers and float16 curves about 153 s (image loading 69 s,
  post-processing and saving 81 s, metric computation 7 s), the smaller memory
  bank 59 s (`new_100k` to `new`). The nearest-neighbor search against 100,000
  features per layer takes about 500 ms per test image.
- bfloat16 (`new` vs. `new_fp32`): no change beyond the fourth decimal in the
  pixel metrics (pixel F1 +0.0002, pixel AUROC_0.05 0.0000, pixel AUROC
  -0.0008).
- 50,000 instead of 100,000 features (`new` vs. `new_100k`): pixel
  AUROC_0.05 -0.0025, pixel AUROC -0.0018, pixel F1 +0.0029. Keep 100,000 if
  the paper's metric matters more than 59 s here.
- image AUROC varies by about 0.01 between runs (150 test images). One
  category, one seed: differences below about 0.003 are not established.
- RAM: in every run the lowest available RAM came at the end of feature
  extraction, not during subsampling (no concatenation copy). The workers
  added no measurable RAM (`old` and `new_fp32` both 6.5 GB); shared memory
  rose from 32 MB to 257 MB. Swap did not grow (about 1440 MB throughout).
- GPU: the machine has two GPUs and these runs logged both (`nvidia-smi`
  without `--id`), so the per-run mean utilization from the logs (38, 48 and
  46 %) includes the idle GPU; on the GPU used it was about twice that
  (about 76 % for `old`, 96 % for `new_fp32`, 92 % for `new_100k`). The 30 s
  rows (every 6th line) show only GPU 0. The commands below log only GPU 0.

Commands of the after run, from the folder with `mvtec_ad_2/`. Monitoring,
every 5 s (GPU utilization and memory; CPU; available RAM, swap used and shared
memory in MB):

```bash
mkdir -p ~/results/profile/new
```

```bash
nvidia-smi --id=0 --query-gpu=timestamp,utilization.gpu,memory.used --format=csv,noheader,nounits -l 5 > ~/results/profile/new/gpu.csv & echo $! > ~/results/profile/gpu.pid
```

```bash
vmstat -t 5 > ~/results/profile/new/vmstat.log & echo $! > ~/results/profile/vmstat.pid
```

```bash
while true; do awk -v t="$(date +%T)" '/^MemAvailable:/ {a = $2} /^SwapTotal:/ {st = $2} /^SwapFree:/ {sf = $2} /^Shmem:/ {sh = $2} END {printf "%s avail=%d swap_used=%d shmem=%d\n", t, a / 1024, (st - sf) / 1024, sh / 1024}' /proc/meminfo; sleep 5; done > ~/results/profile/new/mem.log & echo $! > ~/results/profile/mem.pid
```

Run (each output line timestamped):

```bash
docker run --rm --gpus '"device=0"' --shm-size 2g -e PYTHONUNBUFFERED=1 \
  -v ./mvtec_ad_2/walnuts:/data:ro \
  -v ~/.cache/huggingface:/root/.cache/huggingface \
  -v ~/results/profile/new:/results \
  superadd python example.py \
    --train-dir /data/train/good \
    --test-dir /data/test_public --mask-dir /data/test_public/ground_truth \
    --output /results --seed 0 --fp16-features --backbone vit_large_patch16_dinov3 \
  2>&1 | while IFS= read -r line; do echo "$(date +%T) $line"; done | tee ~/results/profile/new/log.txt
```

```bash
kill $(cat ~/results/profile/gpu.pid) $(cat ~/results/profile/vmstat.pid) $(cat ~/results/profile/mem.pid)
```

Summaries (step times and metrics; GPU, RAM and CPU every 30 s with mean and
extreme values):

```bash
grep -E "Reserving|memory is available|\[time\]|\(post-processing|[0-9] (image|pixel)_" ~/results/profile/new/log.txt; sed -n '/ step  *seconds/,/ total /p' ~/results/profile/new/log.txt
```

```bash
awk -F', ' '{n++; s += $2; if ($3 > m) m = $3} NR % 6 == 1 {split($1, t, " "); print t[2], $2 "%", $3 "MiB"} END {printf "mean utilization %.0f%%, max memory %d MiB\n", s / n, m}' ~/results/profile/new/gpu.csv
```

```bash
awk '{split($2, a, "="); split($3, w, "="); split($4, h, "="); if (NR == 1) {w0 = w[2]; mw = w[2]} if (NR == 1 || a[2] < mn) {mn = a[2]; mt = $1} if (w[2] > mw) mw = w[2]; if (h[2] > mh) mh = h[2]} NR % 6 == 1 {print} END {print "min available", mn, "MB at", mt, "| swap used: start", w0, "max", mw, "MB | max shmem", mh, "MB"}' ~/results/profile/new/mem.log
```

```bash
awk '$1 ~ /^[0-9]+$/ {n++; s += $13 + $14; if (n % 6 == 1) print $NF, "cpu=" $13 + $14 "%", "iowait=" $16 "%", "si=" $7, "so=" $8} END {printf "mean cpu %.0f%%\n", s / n}' ~/results/profile/new/vmstat.log
```

The before run used the same `nvidia-smi` and `vmstat` monitoring (no
`mem.log`), and the same `docker run` without `--shm-size 2g -e
PYTHONUNBUFFERED=1`. The recorded runs used `nvidia-smi` without `--id=0`.

For the single-setting runs, the monitoring ran once into
`~/results/profile/monitor/` for all three, each `docker run` wrote to
`~/results/profile/<run>` with the options of the table added after
`--backbone vit_large_patch16_dinov3`, and the logs were cut per run by the
first and last time stamp of its `log.txt`:

```bash
for N in old new_fp32 new_100k; do
  L=~/results/profile/$N/log.txt; M=~/results/profile/monitor
  s=$(head -1 $L | cut -c1-8); e=$(tail -1 $L | cut -c1-8)
  echo "===== $N ($s - $e)"
  awk -F', ' -v s=$s -v e=$e '{t = substr($1, 12, 8)} t >= s && t <= e {n++; u += $2; if ($3 > m) m = $3} END {printf "GPU: mean utilization %.0f%%, max memory %d MiB\n", u / n, m}' $M/gpu.csv
  awk -v s=$s -v e=$e '$1 >= s && $1 <= e {split($2, a, "="); split($3, w, "="); split($4, h, "="); if (!n++ || a[2] < mn) {mn = a[2]; mt = $1}; if (w[2] > mw) mw = w[2]; if (h[2] > mh) mh = h[2]} END {print "RAM: min available", mn, "MB at", mt, "| max swap used", mw, "MB | max shmem", mh, "MB"}' $M/mem.log
  awk -v s=$s -v e=$e '$1 ~ /^[0-9]+$/ && $NF >= s && $NF <= e {n++; c += $13 + $14; si += $7; so += $8} END {printf "CPU: mean %.0f%% | swap in/out samples summed: %d / %d\n", c / n, si, so}' $M/vmstat.log
done
```

### Scope

The goal is to use anomalib's SuperADD on its own. Included is what anomalib's
SuperADD uses or what its documentation tells users to do; anomalib's general
framework features are left out.

| Item                                                                                                                                  | Status   | Reason                                                                                                                                                                    |
| ------------------------------------------------------------------------------------------------------------------------------------- | -------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Model, post-processing, default metrics, visualization, pre-processing                                                                | included | What SuperADD runs in anomalib (`--preset anomalib`)                                                                                                                      |
| Brightness augmentation of training images (`--brightness`)                                                                           | included | anomalib's SuperADD README recommends it to replicate the paper                                                                                                           |
| Seed (`--seed`)                                                                                                                       | included | Subsampling, pixel sampling and augmentation are random; anomalib seeds them via `seed_everything`                                                                        |
| Model settings in the checkpoint, testing from a checkpoint without training (`--checkpoint`)                                         | included | anomalib stores the model's hyperparameters in its checkpoints and predicts from one with `Engine.predict(ckpt_path=...)`                                                 |
| `--scale`, `--fp16-features`, skipping `--mask-dir` in the test list, `Dockerfile`                                                    | added    | Not in anomalib; off by default or only replace what anomalib's dataset classes and README do by hand                                                                     |
| `--backbone-bf16`, `--memory-bank-size`, `--no-exact-metrics`, `--workers`, pre-allocated feature buffers                             | added    | Speed and memory; see [Speed and memory](#speed-and-memory-not-in-the-paper)                                                                                              |
| Post-processor switches (`enable_normalization`, `enable_thresholding`, `enable_threshold_matching`)                                  | left out | With normalization off, anomalib compares raw scores with the normalized threshold 0.5; threshold matching never applies to SuperADD. Use the model output for raw scores |
| Whole model in float16 (`precision="float16"`)                                                                                        | left out | Squared feature norms overflow float16 (see Experiments)                                                                                                                  |
| Other metrics (AUPRO, AUPR, PIMO, ...), logging, dataset classes, general augmentation pipeline, ONNX/OpenVINO export, `anomalib` CLI | left out | General anomalib framework, not specific to SuperADD                                                                                                                      |

The model averages the per-layer distances as the paper and anomalib do,
including the domination by the last layer described in Experiments.

## Setup

```bash
uv venv && uv pip install -r requirements.txt
```

The DINOv3 weights are downloaded from the Hugging Face Hub by `timm` on first
use.

## Usage

```bash
uv run python example.py --train-dir data/train/good --test-dir data/test --mask-dir data/ground_truth --output results
```

This uses the paper's settings: 4 of 5 training images build the memory bank,
the 5th image of each group sets the threshold (`--threshold-split 5`). With
`--val-dir data/validation/good` all training images build the memory bank
and the threshold comes from the validation images instead. For anomalib's
behavior add `--preset anomalib --val-dir data/validation/good`. Single options
(`--patch-size`, `--closing-radius`, ...) override the preset; see
[Paper settings](#paper-settings).

The test folder uses the MVTec AD layout: images in `test/good` are normal,
other subfolders are anomalous, and masks are `<mask-dir>/<subfolder>/<stem>_mask.png`.
`--mask-dir` is optional; without it only image-level metrics are computed.
Images inside `--mask-dir` are skipped as test images, so the mask folder may
lie inside the test folder.

`--scale 0.625` (paper default) resizes by a factor while keeping the aspect
ratio of the training images (rounded to a multiple of 16); `--image-size H W`
resizes to a fixed size instead.

`--intensity-scale 0.8 1.2` (paper default) multiplies each normalized
training image by a random factor in `[0.8, 1.2]`, without clipping.
`--brightness 0.2` is anomalib's variant: it scales the `[0, 1]` image before
resizing and normalization and clips to `[0, 1]`. Threshold and test images
are not augmented.

`--seed 0` makes runs repeatable: without it, the random subsets of the
subsampling, the pixel sampling of the threshold (anomalib) and the
augmentation differ from run to run.

`--checkpoint results/superadd_checkpoint.pt` skips training and calibration
and only tests, with the memory bank, thresholds and settings (backbone,
`--patch-size`, `--patch-overlap`, image size, anomaly map size, blur,
closing radius) of that run; `--train-dir` and `--val-dir` are then not
needed, and these settings on the command line are ignored. Use another
`--output` folder to keep the earlier results. Checkpoints written before the
paper options were added are tested with anomalib's behavior (blur 4, no
closing, maps at the input resolution); checkpoints without settings cannot be
used.

```bash
uv run python example.py --checkpoint results/superadd_checkpoint.pt --test-dir data/test --mask-dir data/ground_truth --output results_test
```

Outputs in `results/`:

- `scores.csv`: normalized score (`0`-`1`, threshold `0.5`), predicted and true label per image
- `images/`: visualizations (image, ground-truth mask, anomaly heatmap, predicted mask contour)
- `metrics.json`: `image_AUROC`, `image_F1Score`, `pixel_AUROC`, `pixel_F1Score`, `pixel_AUROC_0.05`; the pixel metrics at the anomaly map size
- `timings.json`: wall-clock time per step (model and checkpoint load, image loading, feature extraction, memory bank subsampling, threshold, inference, post-processing, mask loading, evaluation, visualization and saving, metric computation, total) with the number of images and ms per image; the same table is printed at the end, and each main step prints a `[time]` line when it ends. On CUDA the device is synchronized around each step. The first model load includes the weight download, and the first inference batch includes CUDA warm-up
- `superadd_checkpoint.pt`: memory bank, post-processor statistics and settings (`config`: backbone, patch size and overlap, image size, map size, blur, closing radius)

Run `python example.py --help` for the backbone, image size and patch options.

### MVTec AD 2 with Docker

Needs Docker, an NVIDIA driver and the NVIDIA Container Toolkit. Build the
image from this folder:

```bash
docker build -t superadd .
```

```bash
docker run --rm --gpus '"device=0"' superadd python -c "import torch; print(torch.cuda.is_available())"
```

If this prints `False`, the host driver is probably older than the CUDA version
of the PyPI `torch` wheel: add the matching PyTorch index to the `pip install`
line of the `Dockerfile`, e.g. `--extra-index-url https://download.pytorch.org/whl/cu128`.

Run one category (`can`, `fabric`, `fruit_jelly`, `rice`, `sheet_metal`, `vial`,
`wallplugs`, `walnuts`). The dataset path is an example; use the folder that
holds `train/`, `validation/` and `test_public/`:

```bash
docker run --rm --gpus '"device=0"' --shm-size 2g \
  -v ~/datasets/mvtec_ad_2/can:/data:ro \
  -v ~/.cache/huggingface:/root/.cache/huggingface \
  -v ~/results/can:/results \
  superadd python example.py \
    --train-dir /data/train/good \
    --test-dir /data/test_public --mask-dir /data/test_public/ground_truth \
    --output /results --backbone vit_small_patch16_dinov3 --fp16-features
```

This first run uses a small backbone to check the setup; all other settings
are the paper's. `--shm-size 2g` is needed for `--workers`: the image batches
pass from the worker processes through shared memory, and Docker gives 64 MB by
default. For the paper's backbone, drop `--backbone` (default
`vit_huge_plus_patch16_dinov3`).
The Hugging Face cache mount keeps the downloaded weights between runs; if the
download is refused (401/403), add `-e HF_TOKEN=<token>`.
`test_private` and `test_private_mixed` have no masks and are not used.

#### Memory

The CPU RAM needed while building the memory bank is the limit: all training
features are kept until they are subsampled. Estimate:
`train images x tokens per image x 4 layers x feature dim x 4 bytes`
(2 bytes with `--fp16-features`), plus the working memory of the subsampling.
`example.py` prints this size before storing the first features. Before the
features were kept in pre-allocated buffers, one more layer's worth was needed
for concatenating them; the figures below include it.
Tokens per image = (H / 16) x (W / 16); feature dim = 384 (small), 768 (base),
1024 (large), 1280 (huge_plus).

For MVTec AD 2 `can` at `--scale 0.625` with huge_plus this gives about
29 + 7 GB in float32, too much for a 30 GB machine, so use `--fp16-features`
(about 15 + 4 GB). GPU memory stays around 7-8 GB and does not grow with the
number of test images. Measurements and the reasoning behind `--fp16-features`
are in [Experiments](#experiments-mvtec-ad-2).

### In your own code

```python
import torch
from superadd import Evaluator, SuperADDModel, SuperADDPostProcessor, build_transform, visualize_prediction

model = SuperADDModel(backbone="vit_huge_plus_patch16_dinov3").cuda()  # paper defaults
post_processor = SuperADDPostProcessor().cuda()       # threshold x 1.4, closing, filling
transform = build_transform((640, 1392))              # PIL image -> normalized tensor, each side >= patch_size
train_transform = build_transform((640, 1392), intensity_scale=(0.8, 1.2))
map_size = (256, 558)                                 # 1/4 of the original image size (H, W)

with torch.no_grad():
    model.train()
    for images in train_batches:                    # normal images (train_transform), (B, 3, H, W)
        model(images.cuda())                        # collects features
    model.subsample_embedding()                     # builds the memory bank (only once)
    model.eval()

    for images in threshold_batches:                # held-out normal images
        post_processor.update(model(images.cuda(), output_size=map_size))
    post_processor.compute()                        # thresholds + min/max

    raw = model(test_images.cuda(), output_size=map_size)
    result = post_processor(raw)
    result.pred_score, result.pred_label            # (B,)      in [0, 1], bool
    result.anomaly_map, result.pred_mask            # (B, H, W) in [0, 1], bool (post-processed mask)

image = visualize_prediction("test.png", result.anomaly_map[0], result.pred_mask[0])

evaluator = Evaluator()
evaluator.update(result, gt_label, gt_mask, raw_anomaly_map=raw.anomaly_map)  # gt_mask optional, (B, H, W)
evaluator.compute()                                 # {"image_AUROC": ..., "pixel_AUROC_0.05": ...}
```

To reload a checkpoint written by `example.py`:

```python
ckpt = torch.load("results/superadd_checkpoint.pt", map_location="cpu")
config = ckpt["config"]
model = SuperADDModel(
    config["backbone"],
    patch_size=config["patch_size"],
    patch_overlap=config["patch_overlap"],
    gaussian_blur_sigma=config["blur_sigma"],
)
model.load_state_dict(ckpt["model"], strict=False)  # memory bank only
model.eval()
post_processor = SuperADDPostProcessor(closing_radius=config["closing_radius"] or None)
post_processor.load_state_dict(ckpt["post_processor"])
transform = build_transform(tuple(config["image_size"]))
map_size = None if config["map_size"] is None else tuple(config["map_size"])  # model(images, output_size=map_size)
```

## Experiments (MVTec AD 2)

Runs of `example.py` on one machine, made before the paper settings were
added: everything below uses anomalib's behavior (today `--preset anomalib
--val-dir .../validation/good` plus the options named). These are not the
paper's numbers: the paper also uses the mask post-processing and the other
settings of [Paper settings](#paper-settings); runs with those are in
[Paper settings](#paper-settings) and
[Speed and memory](#measured-on-mvtec-ad-2-walnuts).

**Setup:** NVIDIA GeForce RTX 5070 Ti 16 GB (one of two used), 30 GB RAM +
15 GB swap, driver 620.70.06, Docker image from this folder (`python:3.12-slim`,
PyPI packages). Data: training on `train/good`, calibration on
`validation/good`, evaluation on `test_public` (`good` and `bad` with masks).

### Results per category

huge_plus backbone, `--scale 0.625 --patch-size 640 --patch-overlap 128
--brightness 0.2 --seed 0 --fp16-features`.

| Category    | Training images | Image size (W x H) | Input (H x W) | Features in RAM (estimate) | image AUROC | image F1 | pixel AUROC | pixel F1 |
| ----------- | --------------- | ------------------ | ------------- | -------------------------- | ----------- | -------- | ----------- | -------- |
| can         | 412             | 2232 x 1024        | 640 x 1392    | 14.7 GB                    | 0.526       | 0.522    | 0.715       | 0.000    |
| fruit_jelly | 263             | 2100 x 1520        | 944 x 1312    | 13.0 GB                    | 0.898       | 0.750    | 0.916       | 0.419    |
| vial        | 291             | 1400 x 1900        | 1184 x 880    | 12.1 GB                    | 0.989       | 0.966    | 0.978       | 0.479    |

- With the same code and settings, `fruit_jelly` and `vial` reach image AUROC
  0.90 and 0.99: the results near 0.5 below are specific to `can`.
- Features in RAM: the estimate of [Memory](#memory) in float16, before
  subsampling.
- Testing `vial` again from its checkpoint (`--checkpoint`, no training) gave
  the same `metrics.json`.

### Results: `can`

Only the last run uses the paper's brightness augmentation.

| Backbone  | Input (H x W)            | Patch / overlap | `--fp16-features` | Augmentation (seed)      | image AUROC | image F1 | pixel AUROC | pixel F1 |
| --------- | ------------------------ | --------------- | ----------------- | ------------------------ | ----------- | -------- | ----------- | -------- |
| small     | 448 x 448                | 448 / 16        | no                | none                     | 0.539       | 0.570    | 0.657       | 0.000    |
| small     | 640 x 1392 (scale 0.625) | 640 / 128       | no                | none                     | 0.524       | 0.525    | 0.799       | 0.002    |
| huge_plus | 640 x 1392 (scale 0.625) | 640 / 128       | yes               | none                     | 0.487       | 0.600    | 0.740       | 0.000    |
| huge_plus | 640 x 1392 (scale 0.625) | 640 / 128       | yes               | `--brightness 0.2` (`0`) | 0.526       | 0.522    | 0.715       | 0.000    |

small = `vit_small_patch16_dinov3`, huge_plus = `vit_huge_plus_patch16_dinov3`.
Higher resolution raised pixel AUROC; the huge_plus backbone did not improve on
small here, and image AUROC stayed near 0.5 in all runs. Runs without a seed
vary from run to run, so differences of a few hundredths are not meaningful.

### Lighting conditions (`can`)

All training and validation images of `can` are `regular`; `test_public` has
six conditions with 12 good and 15 bad images each. Image AUROC per condition
from `scores.csv` (normalized scores), huge_plus runs above:

| Condition    | no augmentation | `--brightness 0.2` |
| ------------ | --------------- | ------------------ |
| regular      | 0.567           | 0.539              |
| underexposed | 0.561           | 0.606              |
| overexposed  | 0.328           | 0.556              |
| shift_1      | 0.428           | 0.717              |
| shift_2      | 0.500           | 0.500              |
| shift_3      | 0.500           | 0.500              |

- Brightness augmentation helped where the change is in brightness: the mean
  normalized score of good `overexposed` images fell from 0.605 to 0.161
  (`regular`: 0.212 and 0.168).
- All 54 `shift_2` and `shift_3` images, good and bad, get the maximum
  normalized score 1.0 in both runs: they are outside the training
  distribution in a way that brightness augmentation does not cover.
- Even within `regular`, image AUROC is only about 0.55. With 12 and 15
  images per condition, the standard error is about 0.1.

### Per-layer diagnosis (`can`)

Distance maps of each layer from the memory bank of the `--brightness 0.2`
run, with raw (not normalized) scores; pixel AUROC on maps downscaled by 4:

| Layer | Mean, good pixels | Mean, defect pixels | Defect / good | Share of the averaged map |
| ----- | ----------------- | ------------------- | ------------- | ------------------------- |
| 7     | 0.0198            | 0.0327              | 1.654         | 1.3%                      |
| 15    | 0.0796            | 0.1238              | 1.556         | 5.3%                      |
| 23    | 0.2007            | 0.3055              | 1.522         | 13.3%                     |
| 31    | 1.2038            | 1.4550              | 1.209         | 80.0%                     |

| Map                                                     | image AUROC | pixel AUROC | image AUROC, `regular` only |
| ------------------------------------------------------- | ----------- | ----------- | --------------------------- |
| Layer 7 only                                            | 0.534       | 0.835       | 0.556                       |
| Layer 31 only                                           | 0.528       | 0.676       | 0.539                       |
| Mean of all layers (anomalib, this code)                | 0.522       | 0.715       | 0.522                       |
| Mean of layers 7, 15, 23                                | 0.558       | 0.802       | 0.628                       |
| Mean of all layers, each divided by its validation mean | 0.526       | 0.804       | 0.561                       |

- Layer 31 has the largest distances, so it makes up 80% of the averaged map,
  but it separates defects worst. Balancing the layers raises pixel AUROC from
  0.715 to about 0.80.
- No layer combination lifts image AUROC clearly above 0.5, also within
  `regular`: the low image AUROC is not caused by the layer averaging.
- The code keeps anomalib's averaging. Choosing layers on `test_public`
  results would tune the method on its own test set.

### Memory during the huge_plus run (`can`)

Snapshot taken once during training, not the peak:

|                                         | Measured                                                                                 | Estimate                                |
| --------------------------------------- | ---------------------------------------------------------------------------------------- | --------------------------------------- |
| RAM (`free -g`, whole machine)          | 22 GB used of 30 GB (about 3 GB were in use before the run), 7 GB available, swap unused | features 15 GB + 4 GB while subsampling |
| GPU memory (`nvidia-smi`, this process) | 7.2 GB of 16 GB                                                                          | 7-8 GB                                  |

### Why `--fp16-features`

**Problem.** Building the memory bank keeps all training features on the CPU.
For huge_plus on `can` at scale 0.625 that is about 29 GB in float32, plus
about 7 GB while subsampling: more than the 30 GB of RAM.

**Options considered.**

- Fewer training images: fits, but trains on less data.
- Smaller backbone (base, large): fits, but is not the paper's setting.
- Whole model in float16 (like anomalib's `precision="float16"`): halves RAM
  and GPU memory, but the distance computation `x^2 + y^2 - 2xy` is then done
  in float16.
- Store only the training features in float16, compute in float32.

**Measurement 1: feature magnitudes.** Maximum per layer over 8 `can`
training images with huge_plus at 640 x 1392 (float16 maximum: 65,504):

| Layer | max \|x\|       | max \|\|x\|\|^2   |
| ----- | --------------- | ----------------- |
| 7     | 226 - 259       | 67,580 - 82,799   |
| 15    | 386 - 425       | 253,162 - 294,920 |
| 23    | 494 - 543       | 1.25e6 - 1.80e6   |
| 31    | 12,781 - 13,270 | 2.46e8 - 2.57e8   |

Squared norms exceed the float16 range in every layer, so a float16 distance
computation overflows: the whole-model float16 option is ruled out. Single
values stay below 65,504 (at most about 13,000, in layer 31, where a few
channels are much larger than the rest), so storing features in float16 does
not overflow. It rounds them: by up to 4 for values between 8,192 and 16,384,
which only occurs in layer 31.

**Measurement 2: effect of float16 storage.** Memory bank from 20 training
images (all features kept, no random subsampling), once in float32 and once
rounded to float16; test features stay float32, as with `--fp16-features`.
On 5 `test_public/bad` images:

| Image           | score (float32) | score (float16 storage) | max \|map diff\| / map range | mean \|map diff\| / map range |
| --------------- | --------------- | ----------------------- | ---------------------------- | ----------------------------- |
| 000_overexposed | 0.73143         | 0.73147                 | 3.1e-4                       | 4.7e-5                        |
| 000_regular     | 0.72671         | 0.72670                 | 3.2e-4                       | 4.8e-5                        |
| 000_shift_1     | 0.78751         | 0.78755                 | 3.5e-4                       | 4.6e-5                        |
| 000_shift_2     | 1.01938         | 1.01938                 | 2.9e-4                       | 3.3e-5                        |
| 000_shift_3     | 1.02994         | 1.02994                 | 2.8e-4                       | 3.3e-5                        |

**Decision.** Store training features in float16 and cast them back to float32
for subsampling and the memory bank (`--fp16-features`). It halves the feature
RAM and changes scores by at most 4e-5 in the test above. It is off by default,
so without it results stay identical to anomalib (`--preset anomalib`). A feature value above the
float16 range raises an error instead of being stored as infinity.

## Notes (from the anomalib README)

- Each side of the input image must be at least `patch_size`. `patch_size` and
  `patch_overlap` must be multiples of the backbone's patch size (16).
- To match the paper: scale MVTec AD 2 images by 0.625 while keeping the aspect
  ratio, and use `patch_size=640` and `patch_overlap=128` (now the defaults).
  This uses a lot of memory.
- The mask post-processing and the maps at 1/4 of the original resolution,
  which the anomalib README lists as not implemented, are implemented here
  (see [Paper settings](#paper-settings)).
