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

Example (one MVTec AD 2 category):
    python example.py --train-dir can/train/good \
        --test-dir can/test_public --mask-dir can/test_public/ground_truth --output results
"""

import argparse
import csv
import json
import time
from collections.abc import Iterator
from contextlib import contextmanager
from pathlib import Path

import torch
from PIL import Image
from superadd import Evaluator, SuperADDModel, SuperADDPostProcessor, build_transform, visualize_prediction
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
    },
}
# Checkpoints written before the paper options were added used anomalib's behavior.
LEGACY_CHECKPOINT_CONFIG = {"blur_sigma": 4.0, "closing_radius": 0, "map_size": None}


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
        per_image = f", {seconds / images * 1000:.0f} ms/image" if images else ""
        print(f"[time] {name}: {seconds:.1f} s ({images} images{per_image})")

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


def batches(paths: list[Path], transform, batch_size: int, timer: Timer, step: str):  # noqa: ANN001, ANN201
    """Yield ``(paths, image_batch)`` tuples; reading and pre-processing is timed as ``step``."""
    for i in range(0, len(paths), batch_size):
        start = time.perf_counter()
        chunk = paths[i : i + batch_size]
        images = torch.stack([transform(Image.open(p).convert("RGB")) for p in chunk])
        timer.add(step, time.perf_counter() - start, len(chunk))
        yield chunk, images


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
) -> None:
    """Build the memory bank from training images, then calibrate the post-processor on held-out normal images."""
    # 1) Training: collect features of normal images, then build the memory bank.
    model.train()
    for paths, images in batches(train_paths, train_transform, batch_size, timer, "train: image loading"):
        with timer("train: feature extraction", len(paths)):
            model(images.to(device))
    timer.log("train: image loading")
    timer.log("train: feature extraction")
    with timer("train: memory bank subsampling", log=True):
        model.subsample_embedding()
    model.eval()

    # 2) Calibration on held-out normal images: thresholds and normalization statistics.
    for paths, images in batches(val_paths, transform, batch_size, timer, "threshold: image loading"):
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
    evaluator = Evaluator()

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
            )
            config = {
                "backbone": args.backbone,
                "patch_size": args.patch_size,
                "patch_overlap": args.patch_overlap,
                "image_size": list(image_size),
                "map_size": None if map_size is None else list(map_size),
                "blur_sigma": args.blur_sigma,
                "closing_radius": args.closing_radius,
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

        # 3) Test: post-process, visualize and evaluate each image.
        with (args.output / "scores.csv").open("w", newline="") as f:
            writer = csv.writer(f)
            writer.writerow(["image", "pred_score", "pred_label", "gt_label"])
            for paths, images in batches(test_paths, transform, args.batch_size, timer, "test: image loading"):
                with timer("test: inference", len(paths)):
                    raw = model(images.to(device), output_size=map_size)
                with timer("test: post-processing", len(paths)):
                    result = post_processor(raw)
                gt_label = torch.tensor([int(p.relative_to(args.test_dir).parts[0] != "good") for p in paths])
                gt_mask = None
                if args.mask_dir is not None:
                    mask_size = map_size or image_size
                    with timer("test: mask loading", len(paths)):
                        gt_mask = torch.stack([load_gt_mask(p, args.test_dir, args.mask_dir, mask_size) for p in paths])
                with timer("test: evaluation update", len(paths)):
                    evaluator.update(result, gt_label, gt_mask, raw_anomaly_map=raw.anomaly_map)

                saving_start = time.perf_counter()
                for i, path in enumerate(paths):
                    score, label = result.pred_score[i].item(), int(result.pred_label[i])
                    writer.writerow([str(path), f"{score:.6f}", label, int(gt_label[i])])
                    image = visualize_prediction(
                        path,
                        result.anomaly_map[i],
                        result.pred_mask[i],
                        None if gt_mask is None else gt_mask[i],
                    )
                    out_path = args.output / "images" / path.relative_to(args.test_dir)
                    out_path.parent.mkdir(parents=True, exist_ok=True)
                    image.save(out_path.with_suffix(".png"))
                timer.add("test: visualization and saving", time.perf_counter() - saving_start, len(paths))
    for step in ("test: image loading", "test: inference", "test: post-processing"):
        timer.log(step)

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
