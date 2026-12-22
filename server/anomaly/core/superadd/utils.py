# Copyright (C) 2026 Intel Corporation
# SPDX-License-Identifier: Apache-2.0

"""Pre-processing of anomalib's SuperADD Lightning module.

:func:`build_transform` matches ``SuperADD.configure_pre_processor``, with
two optional training augmentations:

- ``intensity_scale`` (paper, arXiv:2605.14808, section 2.1.3): the normalized
  pixel values are scaled by a random factor, see :class:`RandomIntensityScale`.
- ``augmentations`` (anomalib): applied where anomalib's datamodules apply
  ``train_augmentations``, to the ``[0, 1]`` image before resizing and
  normalization.
"""

import torch
from torch import nn
from torchvision.transforms import v2

IMAGENET_MEAN = [0.485, 0.456, 0.406]
IMAGENET_STD = [0.229, 0.224, 0.225]


class RandomIntensityScale(nn.Module):
    """Multiply the image by a factor drawn uniformly from ``[low, high]``.

    The paper applies it after ImageNet normalization, with ``[0.8, 1.2]``, to
    simulate varying integration times. One factor is drawn per call (image).

    Args:
        low (float): Smallest factor.
        high (float): Largest factor.
    """

    def __init__(self, low: float, high: float) -> None:
        super().__init__()
        if low > high:
            msg = f"`low` must not exceed `high`, got {low} > {high}."
            raise ValueError(msg)
        self.low = low
        self.high = high

    def forward(self, image: torch.Tensor) -> torch.Tensor:
        """Return ``image`` times a random factor."""
        factor = torch.empty(1).uniform_(self.low, self.high).item()
        return image * factor


def build_transform(
    image_size: tuple[int, int] = (448, 448),
    center_crop_size: tuple[int, int] | None = None,
    augmentations: v2.Transform | None = None,
    intensity_scale: tuple[float, float] | None = None,
) -> v2.Compose:
    """Build the SuperADD input transform for a PIL image or uint8 tensor.

    Args:
        image_size: ``(height, width)`` to resize to. Each side must be at
            least ``patch_size`` of the model.
        center_crop_size: Optional ``(height, width)`` center crop after resizing.
        augmentations: Optional augmentation (e.g. ``v2.ColorJitter``) applied
            to the ``[0, 1]`` image before resizing. Use it for training images
            only.
        intensity_scale: Optional ``(low, high)``: scale the normalized image by
            a random factor in this range (paper: ``(0.8, 1.2)``). Use it for
            training images only.

    Returns:
        v2.Compose: Transform producing a normalized float tensor ``(3, h, w)``.
    """
    if center_crop_size is not None and (center_crop_size[0] > image_size[0] or center_crop_size[1] > image_size[1]):
        msg = f"Center crop size {center_crop_size} cannot be larger than image size {image_size}."
        raise ValueError(msg)

    transforms = [
        v2.ToImage(),
        v2.ToDtype(torch.float32, scale=True),
    ]
    if augmentations is not None:
        transforms.append(augmentations)
    transforms.append(v2.Resize(image_size, antialias=True))
    if center_crop_size is not None:
        transforms.append(v2.CenterCrop(center_crop_size))
    transforms.append(v2.Normalize(mean=IMAGENET_MEAN, std=IMAGENET_STD))
    if intensity_scale is not None:
        transforms.append(RandomIntensityScale(*intensity_scale))
    return v2.Compose(transforms)
