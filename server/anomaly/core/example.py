# Copyright (C) 2026 Intel Corporation
# SPDX-License-Identifier: Apache-2.0

"""Train SuperADD on normal images, then predict, visualize and evaluate test images.

The test folder follows the MVTec AD layout: images in a ``good`` subfolder are
normal, all others anomalous. Ground-truth masks (optional, ``--mask-dir``) are
looked up as ``<mask-dir>/<subfolder>/<image stem>_mask.png``. Images inside
``--mask-dir`` are not used as test images, so the mask folder may lie inside
the test folder (as ``test_public/ground_truth`` does in MVTec AD 2).

The defaults follow the paper (arXiv:2605.14808, ``--preset paper``): images
scaled by 0.625, 640 px patches with 128 px overlap, intensity scaling of the
normalized training images in [0.8, 1.2], the threshold from 1/S of the
training images (95th percentile x 1.4), anomaly maps at 1/4 of the original
resolution and the mask post-processing of section 2.1.5. The memory bank
subsampling is anomalib's. ``--preset anomalib`` restores anomalib's settings;
single options override either preset.

For speed and memory, ``--preset paper`` also runs the backbone in bfloat16,
keeps 50,000 features per layer in the memory bank (anomalib: 100,000; the paper
gives no value) and counts pixel scores per float16 value for the pixel ROC
curves. Images are read and test predictions post-processed and saved by
``--workers`` processes, alongside the GPU.

Example (one MVTec AD 2 category):
    python example.py --train-dir can/train/good \
        --test-dir can/test_public --mask-dir can/test_public/ground_truth --output results
"""

import argparse
import csv
import json
import logging
import multiprocessing
import time
from collections import deque
from collections.abc import Iterator
from concurrent.futures import Future, ProcessPoolExecutor
from contextlib import contextmanager
from pathlib import Path

import numpy as np
import torch
from PIL import Image
from superadd import (
    Evaluator,
    InferenceBatch,
    SuperADDModel,
    SuperADDPostProcessor,
    build_transform,
    visualize_prediction,
)
from torchvision.transforms import v2

IMAGE_SUFFIXES = {".png", ".jpg", ".jpeg", ".bmp", ".tif", ".tiff"}

# Values of options left unset on the command line.
PRESETS = {
    "paper": {
        "image_size": None,
        "scale": 0.625,
        "patch_size": 640,
        "patch_overlap": 128,
        "intensity_scale": [0.8, 1.2],
        "blur_sigma": 0.0,
        "threshold_factor": 1.4,
        "pixel_samples": None,
        "map_downscale": 4,
        "closing_radius": 26,
        "backbone_bf16": True,
        "memory_bank_size": 50000,
        "exact_metrics": False,
    },
    "anomalib": {
        "image_size": [448, 448],
        "scale": None,
        "patch_size": 448,
        "patch_overlap": 16,
        "intensity_scale": None,
        "blur_sigma": 4.0,
        "threshold_factor": 1.421,
        "pixel_samples": 100000,
        "map_downscale": 0,
        "closing_radius": 0,
        "backbone_bf16": False,
        "memory_bank_size": 100000,
        "exact_metrics": True,
    },
}
# Checkpoints written before the paper options were added used anomalib's behavior.
LEGACY_CHECKPOINT_CONFIG = {"blur_sigma": 4.0, "closing_radius": 0, "map_size": None, "backbone_bf16": False}


class Timer:
    """Wall-clock time per step, accumulated over calls.

    CUDA work runs asynchronously, so the device is synchronized at the start
    and end of each timed step: GPU time is counted in the step that queued it.
    """

    def __init__(self, device: torch.device) -> None:
        self.device = device
        self.steps: dict[str, list[float]] = {}  # name -> [seconds, images]

    def add(self, name: str, seconds: float, images: int = 0) -> None:
        """Add ``seconds`` (and the number of images processed) to step ``name``."""
        step = self.steps.setdefault(name, [0.0, 0])
        step[0] += seconds
        step[1] += images

    def _sync(self) -> None:
        if self.device.type == "cuda":
            torch.cuda.synchronize(self.device)

    @contextmanager
    def __call__(self, name: str, images: int = 0, log: bool = False) -> Iterator[None]:
        """Time the enclosed block as (part of) step ``name``; print it if ``log``."""
        self._sync()
        start = time.perf_counter()
        yield
        self._sync()
        seconds = time.perf_counter() - start
        self.add(name, seconds, images)
        if log:
            print(f"[time] {name}: {seconds:.1f} s")

    def log(self, name: str) -> None:
        """Print the accumulated time of step ``name``."""
        seconds, images = self.steps[name]
        per_image = f" ({images} images, {seconds / images * 1000:.0f} ms/image)" if images else ""
        print(f"[time] {name}: {seconds:.1f} s{per_image}")

    def summary(self) -> dict[str, dict[str, float]]:
        """Return ``{step: {"seconds", "images", "ms_per_image"}}`` and print it as a table."""
        result = {}
        print(f"{'step':40s}{'seconds':>10s}{'images':>8s}{'ms/image':>10s}")
        for name, (seconds, images) in self.steps.items():
            ms_per_image = round(seconds / images * 1000, 1) if images else None
            result[name] = {"seconds": round(seconds, 3), "images": images, "ms_per_image": ms_per_image}
            per_image = f"{ms_per_image:10.0f}" if images else " " * 10
            print(f"{name:40s}{seconds:10.1f}{images or '':>8}{per_image}")
        return result


def list_images(folder: Path) -> list[Path]:
    """Return all image files below ``folder``, sorted."""
    return sorted(p for p in folder.rglob("*") if p.suffix.lower() in IMAGE_SUFFIXES)


class ImageDataset(torch.utils.data.Dataset):
    """Images read from ``paths`` and pre-processed with ``transform``."""

    def __init__(self, paths: list[Path], transform) -> None:
        self.paths = paths
        self.transform = transform

    def __len__(self) -> int:
        return len(self.paths)

    def __getitem__(self, index: int) -> torch.Tensor:
        return self.transform(Image.open(self.paths[index]).convert("RGB"))


def batches(paths: list[Path], transform, batch_size: int, timer: Timer, step: str, workers: int, seed: int | None):  # noqa: ANN001, ANN201
    """Yield ``(paths, image_batch)`` tuples; the time spent waiting for images is timed as ``step``.

    With ``workers > 0``, ``workers`` processes read and pre-process the next
    images while the current batch runs on the GPU. Random augmentations then
    draw from per-process generators seeded from ``seed`` (other random
    numbers are not affected); with ``workers = 0`` they draw from torch's
    global generator.
    """
    if workers == 0:
        for i in range(0, len(paths), batch_size):
            start = time.perf_counter()
            chunk = paths[i : i + batch_size]
            images = torch.stack([transform(Image.open(p).convert("RGB")) for p in chunk])
            timer.add(step, time.perf_counter() - start, len(chunk))
            yield chunk, images
        return
    generator = torch.Generator()
    if seed is not None:
        generator.manual_seed(seed)
    else:
        generator.seed()
    loader = torch.utils.data.DataLoader(
        ImageDataset(paths, transform), batch_size=batch_size, num_workers=workers, generator=generator
    )
    iterator = iter(loader)
    for i in range(0, len(paths), batch_size):
        start = time.perf_counter()
        images = next(iterator)
        chunk = paths[i : i + batch_size]
        timer.add(step, time.perf_counter() - start, len(chunk))
        yield chunk, images


# Post-processor of a worker process, set by _init_worker.
_worker_post_processor: SuperADDPostProcessor | None = None


def _init_worker(post_processor: SuperADDPostProcessor) -> None:
    global _worker_post_processor
    torch.set_num_threads(1)  # the workers already run in parallel
    _worker_post_processor = post_processor


def finish_item(
    raw_score: float,
    raw_map: np.ndarray,
    path: Path,
    gt_mask: np.ndarray | None,
    out_path: Path,
    post_processor: SuperADDPostProcessor | None = None,
) -> tuple[float, bool, np.ndarray, np.ndarray, float, float]:
    """Post-process one raw prediction, then save its visualization to ``out_path``.

    Runs in a worker process (with its own post-processor copy) or, when
    ``post_processor`` is given, in the calling process. Arrays are NumPy so
    that they pass between processes by pipe, not by shared memory.

    Returns:
        ``(pred_score, pred_label, anomaly_map, pred_mask, post-processing
        seconds, visualization and saving seconds)``.
    """
    post_processor = post_processor or _worker_post_processor
    start = time.perf_counter()
    result = post_processor(
        InferenceBatch(pred_score=torch.tensor([raw_score]), anomaly_map=torch.from_numpy(raw_map)[None])
    )
    post_seconds = time.perf_counter() - start
    start = time.perf_counter()
    image = visualize_prediction(
        path, result.anomaly_map[0], result.pred_mask[0], None if gt_mask is None else torch.from_numpy(gt_mask)
    )
    out_path.parent.mkdir(parents=True, exist_ok=True)
    image.save(out_path)
    save_seconds = time.perf_counter() - start
    anomaly_map, pred_mask = result.anomaly_map[0].numpy(), result.pred_mask[0].numpy()
    return result.pred_score.item(), bool(result.pred_label.item()), anomaly_map, pred_mask, post_seconds, save_seconds


def load_gt_mask(path: Path, test_dir: Path, mask_dir: Path, size: tuple[int, int]) -> torch.Tensor:
    """Load the ground-truth mask of ``path`` resized to ``size``; all zeros for normal images."""
    relative = path.relative_to(test_dir)
    if relative.parts[0] == "good":
        return torch.zeros(size, dtype=torch.int)
    mask = Image.open(mask_dir / relative.parent / f"{path.stem}_mask.png").convert("L")
    mask = v2.functional.resize(v2.functional.to_image(mask), list(size), interpolation=v2.InterpolationMode.NEAREST)
    return (mask[0] > 0).int()


def fit(
    model: SuperADDModel,
    post_processor: SuperADDPostProcessor,
    train_paths: list[Path],
    val_paths: list[Path],
    train_transform: v2.Compose,
    transform: v2.Compose,
    batch_size: int,
    device: torch.device,
    map_size: tuple[int, int] | None,
    timer: Timer,
    workers: int,
    seed: int | None,
) -> None:
    """Build the memory bank from training images, then calibrate the post-processor on held-out normal images."""
    # 1) Training: collect features of normal images, then build the memory bank.
    model.train()
    # One buffer per layer, sized from len(train_paths) and the first batch's features (no concatenation copy).
    model.reserve_embedding_store(len(train_paths))
    for paths, images in batches(train_paths, train_transform, batch_size, timer, "train: image loading", workers, seed):
        with timer("train: feature extraction", len(paths)):
            model(images.to(device))
    timer.log("train: image loading")
    timer.log("train: feature extraction")
    with timer("train: memory bank subsampling", log=True):
        model.subsample_embedding()
    model.eval()

    # 2) Calibration on held-out normal images: thresholds and normalization statistics.
    for paths, images in batches(val_paths, transform, batch_size, timer, "threshold: image loading", workers, seed):
        with timer("threshold: inference", len(paths)):
            post_processor.update(model(images.to(device), output_size=map_size))
    with timer("threshold: compute"):
        post_processor.compute()
    timer.log("threshold: image loading")
    timer.log("threshold: inference")


def main() -> None:
    """Train, calibrate, predict, visualize, evaluate and save the results."""
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument(
        "--preset",
        choices=sorted(PRESETS),
        default="paper",
        help="Defaults of the options below that are not given: the paper's settings or anomalib's.",
    )
    parser.add_argument("--train-dir", type=Path, help="Normal (good) training images. Not used with --checkpoint.")
    parser.add_argument(
        "--threshold-split",
        type=int,
        default=5,
        metavar="S",
        help="Reserve every S-th training image (1/S of them) for the threshold and normalization statistics; the "
        "rest builds the memory bank (paper, section 2.1.3; the paper does not give S, try e.g. 4, 5, 8 or 10). "
        "Not used with --val-dir. Default: 5.",
    )
    parser.add_argument(
        "--val-dir",
        type=Path,
        help="Instead of --threshold-split: separate normal images for the threshold (e.g. MVTec AD 2 "
        "validation/good); all training images then build the memory bank.",
    )
    parser.add_argument("--test-dir", type=Path, required=True, help="Test images (MVTec AD layout).")
    parser.add_argument("--mask-dir", type=Path, help="Ground-truth masks; enables pixel metrics.")
    parser.add_argument("--output", type=Path, default=Path("results"))
    parser.add_argument("--backbone", default="vit_huge_plus_patch16_dinov3")
    parser.add_argument(
        "--image-size", type=int, nargs=2, metavar=("H", "W"), help="Resize to this size. anomalib: 448 448."
    )
    parser.add_argument(
        "--scale",
        type=float,
        help="Instead of --image-size: resize by this factor, keeping the aspect ratio of the first training "
        "image (rounded to a multiple of the backbone patch size). Paper: 0.625.",
    )
    parser.add_argument("--patch-size", type=int, help="Paper: 640, anomalib: 448.")
    parser.add_argument("--patch-overlap", type=int, help="Minimum patch overlap. Paper: 128, anomalib: 16.")
    parser.add_argument(
        "--blur-sigma", type=float, help="Gaussian blur of the anomaly map (not in the paper). Paper: 0, anomalib: 4."
    )
    parser.add_argument(
        "--threshold-factor",
        type=float,
        help="Gain on the 95th percentile. Paper: 1.3 to 1.5 (here 1.4), anomalib: 1.421.",
    )
    parser.add_argument(
        "--map-downscale",
        type=int,
        metavar="D",
        help="Anomaly maps at 1/D of the original image resolution; 0: at the model input resolution. "
        "Paper: 4, anomalib: 0.",
    )
    parser.add_argument(
        "--closing-radius",
        type=int,
        help="Mask post-processing of the paper (section 2.1.5) with line elements of this half-length in pixels "
        "of the anomaly map; 0: plain thresholding. Paper: 26, anomalib: 0.",
    )
    parser.add_argument(
        "--backbone-bf16",
        action=argparse.BooleanOptionalAction,
        help="Run the backbone in bfloat16 (distances stay float32; not in the paper). Paper preset: on, anomalib: "
        "off. Needs a GPU with bfloat16 support (NVIDIA Ampere or newer) to be faster.",
    )
    parser.add_argument(
        "--memory-bank-size",
        type=int,
        help="Features kept per layer in the memory bank (the paper gives no value). Paper preset: 50000, "
        "anomalib: 100000.",
    )
    parser.add_argument(
        "--exact-metrics",
        action=argparse.BooleanOptionalAction,
        help="Store every pixel score for the pixel ROC curves (anomalib). --no-exact-metrics counts scores per "
        "float16 value: constant memory, scores equal at float16 precision are ties. Paper preset: off, "
        "anomalib: on.",
    )
    parser.add_argument(
        "--workers",
        type=int,
        default=4,
        help="Processes that read images and post-process, visualize and save test predictions while the GPU "
        "runs; 0: all in the main process, one after another. Default: 4. In Docker, give the container "
        "--shm-size 2g (image batches pass through shared memory).",
    )
    parser.add_argument("--batch-size", type=int, default=1)
    parser.add_argument(
        "--fp16-features",
        action="store_true",
        help="Keep training features in float16 on the CPU (half the RAM; distances stay float32).",
    )
    parser.add_argument("--device", default="cuda" if torch.cuda.is_available() else "cpu")
    parser.add_argument(
        "--intensity-scale",
        type=float,
        nargs=2,
        metavar=("LOW", "HIGH"),
        help="Scale the normalized training images by a random factor in [LOW, HIGH] (paper, section 2.1.3: "
        "0.8 1.2; 1 1 turns it off). Held-out and test images are not augmented.",
    )
    parser.add_argument(
        "--brightness",
        type=float,
        default=0.0,
        help="anomalib's brightness augmentation: scale the [0, 1] training images by a factor in [1 - b, 1 + b] "
        "before normalization, as anomalib's SuperADD README recommends. Default: 0 (off).",
    )
    parser.add_argument("--seed", type=int, help="Seed for reproducible subsampling, sampling and augmentation.")
    parser.add_argument(
        "--checkpoint",
        type=Path,
        help="superadd_checkpoint.pt of an earlier run: skip training and calibration and only test. The settings "
        "stored in it (backbone, patch, image and map size, blur, closing) replace the command-line values.",
    )
    args = parser.parse_args()
    logging.basicConfig(level=logging.INFO, format="%(message)s")  # e.g. the memory reserved for training features
    timer = Timer(torch.device(args.device))
    total_start = time.perf_counter()
    if args.image_size is not None and args.scale is not None:
        parser.error("give either --image-size or --scale, not both.")
    preset = dict(PRESETS[args.preset])
    if args.image_size is not None or args.scale is not None:
        del preset["image_size"], preset["scale"]
    for key, value in preset.items():
        if getattr(args, key, None) is None:
            setattr(args, key, value)
    if args.threshold_split < 2:
        parser.error("--threshold-split must be at least 2.")

    checkpoint = None
    if args.checkpoint is not None:
        with timer("checkpoint load", log=True):
            checkpoint = torch.load(args.checkpoint, map_location="cpu")
        for key, value in {**LEGACY_CHECKPOINT_CONFIG, **checkpoint["config"]}.items():
            setattr(args, key, value)
        args.scale = None  # image_size in the checkpoint already has the scale applied
    elif args.train_dir is None:
        parser.error("--train-dir is required unless --checkpoint is given.")
    if args.seed is not None:
        torch.manual_seed(args.seed)

    train_paths = list_images(args.train_dir) if checkpoint is None else []
    test_paths = list_images(args.test_dir)
    if args.mask_dir is not None:
        mask_dir = args.mask_dir.resolve()
        test_paths = [p for p in test_paths if not p.resolve().is_relative_to(mask_dir)]

    device = torch.device(args.device)
    with timer("model load", log=True):  # includes the weight download on the first run
        model = SuperADDModel(
            backbone=args.backbone,
            patch_size=args.patch_size,
            patch_overlap=args.patch_overlap,
            gaussian_blur_sigma=args.blur_sigma,
            fp16_embedding_store=args.fp16_features,
            backbone_bf16=args.backbone_bf16,
            max_database_size=args.memory_bank_size,
        ).to(device)

    if checkpoint is None:
        width, height = Image.open(train_paths[0]).size
        image_size = tuple(args.image_size) if args.image_size is not None else None
        if args.scale is not None:
            step = model.backbone.model_patch_size
            image_size = tuple(max(step, round(side * args.scale / step) * step) for side in (height, width))
        map_size = None if args.map_downscale == 0 else (height // args.map_downscale, width // args.map_downscale)
    else:
        image_size = tuple(args.image_size)
        map_size = None if args.map_size is None else tuple(args.map_size)
    if min(image_size) < args.patch_size:
        parser.error(f"image size {image_size} must be at least --patch-size {args.patch_size} on each side.")
    print(f"image_size (H, W) = {image_size}, anomaly map size (H, W) = {map_size or image_size}")
    transform = build_transform(image_size)
    augmentations = None
    if args.brightness > 0:
        augmentations = v2.ColorJitter(brightness=(1 - args.brightness, 1 + args.brightness))
    train_transform = build_transform(image_size, augmentations=augmentations, intensity_scale=args.intensity_scale)
    post_processor = SuperADDPostProcessor(
        pixel_threshold_factor=args.threshold_factor,
        samples_per_batch=args.pixel_samples,
        closing_radius=args.closing_radius or None,
    ).to(device)
    evaluator = Evaluator(exact_pixel_curves=args.exact_metrics)

    args.output.mkdir(parents=True, exist_ok=True)
    with torch.no_grad():
        if checkpoint is not None:
            model.load_state_dict(checkpoint["model"], strict=False)  # memory bank only
            model.eval()
            post_processor.load_state_dict(checkpoint["post_processor"])
        else:
            if args.val_dir is not None:
                val_paths = list_images(args.val_dir)
            else:
                val_paths = train_paths[:: args.threshold_split]
                train_paths = [p for i, p in enumerate(train_paths) if i % args.threshold_split != 0]
            print(f"{len(train_paths)} images for the memory bank, {len(val_paths)} for the threshold")
            fit(
                model,
                post_processor,
                train_paths,
                val_paths,
                train_transform,
                transform,
                args.batch_size,
                device,
                map_size,
                timer,
                args.workers,
                args.seed,
            )
            config = {
                "backbone": args.backbone,
                "patch_size": args.patch_size,
                "patch_overlap": args.patch_overlap,
                "image_size": list(image_size),
                "map_size": None if map_size is None else list(map_size),
                "blur_sigma": args.blur_sigma,
                "closing_radius": args.closing_radius,
                "backbone_bf16": args.backbone_bf16,
            }
            with timer("checkpoint save", log=True):
                torch.save(
                    {
                        "model": {"memory_bank": model.memory_bank.cpu()},
                        "post_processor": post_processor.state_dict(),
                        "config": config,
                    },
                    args.output / "superadd_checkpoint.pt",
                )

        # 3) Test: post-process, visualize and evaluate each image. With --workers, post-processing,
        # visualization and saving run in worker processes while the GPU predicts the next images.
        post_processor.cpu()
        pool = None
        if args.workers > 0:
            pool = ProcessPoolExecutor(
                args.workers,
                mp_context=multiprocessing.get_context("spawn"),  # no fork of a process that uses CUDA
                initializer=_init_worker,
                initargs=(post_processor,),
            )
        pending: deque[tuple[Path, int, np.ndarray | None, Future | tuple]] = deque()

        def handle(path: Path, gt_label: int, gt_mask: np.ndarray | None, output: tuple) -> None:
            score, label, anomaly_map, pred_mask, post_seconds, save_seconds = output
            timer.add("test: post-processing", post_seconds, 1)
            timer.add("test: visualization and saving", save_seconds, 1)
            writer.writerow([str(path), f"{score:.6f}", int(label), gt_label])
            with timer("test: evaluation update", 1):
                result = InferenceBatch(
                    pred_score=torch.tensor([score]),
                    pred_label=torch.tensor([label]),
                    anomaly_map=torch.from_numpy(anomaly_map)[None],
                    pred_mask=torch.from_numpy(pred_mask)[None],
                )
                evaluator.update(
                    result,
                    torch.tensor([gt_label]),
                    None if gt_mask is None else torch.from_numpy(gt_mask)[None],
                    raw_anomaly_map=raw_maps.pop(path),
                )

        def drain(limit: int) -> None:
            """Handle finished items in order until at most ``limit`` are pending."""
            while pending and (len(pending) > limit or not isinstance(pending[0][3], Future) or pending[0][3].done()):
                path, gt_label, gt_mask, output = pending.popleft()
                if isinstance(output, Future):
                    start = time.perf_counter()
                    output = output.result()
                    timer.add("test: waiting for workers", time.perf_counter() - start)
                handle(path, gt_label, gt_mask, output)

        raw_maps: dict[Path, torch.Tensor] = {}  # raw maps for pixel_AUROC_0.05 until the item is handled
        with (args.output / "scores.csv").open("w", newline="") as f:
            writer = csv.writer(f)
            writer.writerow(["image", "pred_score", "pred_label", "gt_label"])
            test_batches = batches(
                test_paths, transform, args.batch_size, timer, "test: image loading", args.workers, args.seed
            )
            for paths, images in test_batches:
                with timer("test: inference", len(paths)):
                    raw = model(images.to(device), output_size=map_size)
                    raw_scores, raw_anomaly_maps = raw.pred_score.float().cpu(), raw.anomaly_map.float().cpu()
                gt_mask = None
                if args.mask_dir is not None:
                    mask_size = map_size or image_size
                    with timer("test: mask loading", len(paths)):
                        gt_mask = torch.stack([load_gt_mask(p, args.test_dir, args.mask_dir, mask_size) for p in paths])
                for i, path in enumerate(paths):
                    gt_label = int(path.relative_to(args.test_dir).parts[0] != "good")
                    item_mask = None if gt_mask is None else gt_mask[i].numpy()
                    out_path = (args.output / "images" / path.relative_to(args.test_dir)).with_suffix(".png")
                    raw_maps[path] = raw_anomaly_maps[i : i + 1]
                    item = (raw_scores[i].item(), raw_anomaly_maps[i].numpy(), path, item_mask, out_path)
                    if pool is None:
                        output = finish_item(*item, post_processor=post_processor)
                    else:
                        output = pool.submit(finish_item, *item)
                    pending.append((path, gt_label, item_mask, output))
                drain(limit=2 * args.workers)  # bounds the number of maps held in memory
            drain(limit=0)
        if pool is not None:
            pool.shutdown()
    for step in ("test: image loading", "test: inference", "test: post-processing", "test: waiting for workers"):
        if step in timer.steps:
            timer.log(step)
    if args.workers > 0:
        print("(post-processing and visualization times are summed over the worker processes, which run in parallel "
              "with inference)")

    with timer("test: metric computation", log=True):
        metrics = evaluator.compute()
    (args.output / "metrics.json").write_text(json.dumps(metrics, indent=2))
    for name, value in metrics.items():
        print(f"{name}: {value:.4f}")

    timer.add("total", time.perf_counter() - total_start)
    timings = timer.summary()
    (args.output / "timings.json").write_text(json.dumps(timings, indent=2))
    print(f"Saved results to {args.output}")


if __name__ == "__main__":
    main()
