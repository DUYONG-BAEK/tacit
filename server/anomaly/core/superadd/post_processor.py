# Copyright (C) 2026 Intel Corporation
# SPDX-License-Identifier: Apache-2.0

"""SuperADD post-processing: percentile thresholds, min-max normalization and mask post-processing.

Port of anomalib's ``SuperADDPostProcessor`` together with the parts of its base
class ``anomalib.post_processing.PostProcessor`` that it uses, without the
Lightning callback hooks. The Lightning hooks map to plain methods:

- ``on_validation_batch_end`` -> :meth:`SuperADDPostProcessor.update`
- ``on_validation_epoch_end`` -> :meth:`SuperADDPostProcessor.compute`
- ``forward`` -> :meth:`SuperADDPostProcessor.forward` (unchanged)

Thresholds follow the paper (arXiv:2605.14808, section 2.1.3)::

    threshold = percentile(anomaly map values of normal held-out images, 95) * gain

with a gain of ``1.4``, the middle of the range ``1.3`` to ``1.5`` given in the
paper. Scores and anomaly maps are then min-max normalized so that the
threshold maps to ``0.5`` and values are clipped to ``[0, 1]`` (anomalib, not
part of the paper).

The predicted mask is post-processed as in section 2.1.5 of the paper (see
:func:`paper_mask`): thresholding, multi-oriented linear closing, masking with
``0.8 x threshold`` and filling of closed regions.

anomalib's behavior: ``pixel_threshold_factor=1.421``,
``samples_per_batch=100000`` and ``closing_radius=None``.

The statistics are buffers, so they are saved by ``state_dict()``.
"""

import numpy as np
import torch
from scipy import ndimage
from torch import nn

from .components import InferenceBatch


def line_structuring_element(radius: int, angle_deg: float) -> np.ndarray:
    """Binary line of half-length ``radius`` through the center at ``angle_deg``.

    Args:
        radius (int): Half-length of the line in pixels. The element has size
            ``(2 * radius + 1, 2 * radius + 1)``.
        angle_deg (float): Orientation in degrees, ``0`` = horizontal.

    Returns:
        np.ndarray: Boolean structuring element, symmetric about its center.
    """
    angle = np.deg2rad(angle_deg)
    t = np.linspace(-1.0, 1.0, 4 * radius + 1)  # half-pixel steps: a connected line
    cols = radius + np.round(t * radius * np.cos(angle)).astype(int)
    rows = radius - np.round(t * radius * np.sin(angle)).astype(int)
    element = np.zeros((2 * radius + 1, 2 * radius + 1), dtype=bool)
    element[rows, cols] = True
    return element


def multi_oriented_closing(mask: np.ndarray, radius: int, n_angles: int) -> np.ndarray:
    """Closing with line elements at ``n_angles`` orientations, combined by OR.

    The orientations are evenly spaced in ``[0, 180)`` degrees. The mask is
    zero-padded by ``radius + 1`` pixels before the closings and the padding is
    removed afterwards.

    Args:
        mask (np.ndarray): Boolean mask ``(h, w)``.
        radius (int): Half-length of the line elements in pixels.
        n_angles (int): Number of orientations.

    Returns:
        np.ndarray: Boolean mask ``(h, w)``.
    """
    pad = radius + 1
    padded = np.pad(mask, pad, mode="constant", constant_values=False)
    closed = padded.copy()
    for i in range(n_angles):
        element = line_structuring_element(radius, 180.0 * i / n_angles)
        closed |= ndimage.binary_closing(padded, structure=element)
    return closed[pad:-pad, pad:-pad]


def paper_mask(
    anomaly_map: np.ndarray,
    threshold: float,
    radius: int = 26,
    n_angles: int = 16,
    lower_factor: float = 0.8,
) -> np.ndarray:
    """Binary mask post-processing of the paper (section 2.1.5, Figure 2).

    1. Threshold the anomaly map at ``threshold``.
    2. :func:`multi_oriented_closing` with ``radius`` and ``n_angles``.
    3. Logical AND with the anomaly map thresholded at ``lower_factor x threshold``.
    4. Fill closed regions (holes).

    Args:
        anomaly_map (np.ndarray): Raw (not normalized) anomaly map ``(h, w)``.
            The paper uses 1/4 of the original image resolution.
        threshold (float): Raw anomaly threshold.
        radius (int): Half-length of the line elements in pixels. Defaults to ``26``.
        n_angles (int): Number of orientations. Defaults to ``16``.
        lower_factor (float): Factor of the masking threshold. Defaults to ``0.8``.

    Returns:
        np.ndarray: Boolean mask ``(h, w)``.
    """
    closed = multi_oriented_closing(anomaly_map > threshold, radius, n_angles)
    closed &= anomaly_map > lower_factor * threshold
    return ndimage.binary_fill_holes(closed)


def _quantile(values: torch.Tensor, q: float) -> torch.Tensor:
    """``torch.quantile`` (linear interpolation) without its input size limit of 2**24."""
    if values.numel() <= 2**24:
        return torch.quantile(values, q)
    values = values.sort().values
    position = q * (values.numel() - 1)
    low = int(position)
    high = min(low + 1, values.numel() - 1)
    return values[low] + (values[high] - values[low]) * (position - low)


class SuperADDPostProcessor(nn.Module):
    """Percentile thresholds from normal validation data, then min-max normalization.

    Args:
        pixel_threshold_percentile (float): Percentile of validation anomaly map
            pixel scores used as the base pixel threshold. Defaults to ``95.0``.
        pixel_threshold_factor (float): Gain applied to the pixel percentile.
            Defaults to ``1.4`` (paper: ``1.3`` to ``1.5``; anomalib: ``1.421``).
        image_threshold_percentile (float): Percentile of validation image
            scores used as the base image threshold. Defaults to ``95.0``.
        image_threshold_factor (float): Factor applied to the image percentile.
            Defaults to ``1.0``.
        samples_per_batch (int | None): Maximum number of anomaly map pixels
            sampled per validation batch for the percentile estimate. ``None``
            (default, paper) uses all pixels. anomalib: ``100000``.
        image_sensitivity (float): Image-level sensitivity; the normalized image
            threshold is ``1 - image_sensitivity``. Defaults to ``0.5``.
        pixel_sensitivity (float): Pixel-level sensitivity; the normalized pixel
            threshold is ``1 - pixel_sensitivity``. Defaults to ``0.5``. Not
            used for ``pred_mask`` when ``closing_radius`` is set.
        closing_radius (int | None): Half-length in pixels of the line elements
            of the closing in :func:`paper_mask`. ``None`` disables the mask
            post-processing: ``pred_mask`` is then the plain thresholded map
            (anomalib). Defaults to ``26`` (paper, at 1/4 of the original image
            resolution).
        closing_angles (int): Number of closing orientations. Defaults to ``16``.
        closing_lower_factor (float): Factor of the masking threshold.
            Defaults to ``0.8``.

    Example:
        >>> post_processor = SuperADDPostProcessor()
        >>> for images in validation_batches:   # normal images only
        ...     post_processor.update(model(images))
        >>> post_processor.compute()
        >>> result = post_processor(model(test_images))
    """

    def __init__(
        self,
        pixel_threshold_percentile: float = 95.0,
        pixel_threshold_factor: float = 1.4,
        image_threshold_percentile: float = 95.0,
        image_threshold_factor: float = 1.0,
        samples_per_batch: int | None = None,
        image_sensitivity: float = 0.5,
        pixel_sensitivity: float = 0.5,
        closing_radius: int | None = 26,
        closing_angles: int = 16,
        closing_lower_factor: float = 0.8,
    ) -> None:
        super().__init__()
        self.pixel_threshold_percentile = pixel_threshold_percentile
        self.pixel_threshold_factor = pixel_threshold_factor
        self.image_threshold_percentile = image_threshold_percentile
        self.image_threshold_factor = image_threshold_factor
        self.samples_per_batch = samples_per_batch
        self.image_sensitivity = image_sensitivity
        self.pixel_sensitivity = pixel_sensitivity
        self.closing_radius = closing_radius
        self.closing_angles = closing_angles
        self.closing_lower_factor = closing_lower_factor

        self.register_buffer("_image_threshold", torch.tensor(float("nan")))
        self.register_buffer("_pixel_threshold", torch.tensor(float("nan")))
        self.register_buffer("image_min", torch.tensor(float("nan")))
        self.register_buffer("image_max", torch.tensor(float("nan")))
        self.register_buffer("pixel_min", torch.tensor(float("nan")))
        self.register_buffer("pixel_max", torch.tensor(float("nan")))

        self._image_threshold: torch.Tensor
        self._pixel_threshold: torch.Tensor
        self.image_min: torch.Tensor
        self.image_max: torch.Tensor
        self.pixel_min: torch.Tensor
        self.pixel_max: torch.Tensor

        self._reset_running_stats()

    def _reset_running_stats(self) -> None:
        # Running min/max (anomalib's ``MinMax`` metric) and percentile samples.
        self._image_running = [torch.tensor(float("inf")), torch.tensor(float("-inf"))]
        self._pixel_running = [torch.tensor(float("inf")), torch.tensor(float("-inf"))]
        self._pixel_score_samples: list[torch.Tensor] = []
        self._image_score_samples: list[torch.Tensor] = []

    @staticmethod
    def _update_min_max(running: list[torch.Tensor], values: torch.Tensor) -> None:
        running[0] = torch.min(running[0].to(values.device), torch.min(values))
        running[1] = torch.max(running[1].to(values.device), torch.max(values))

    @torch.no_grad()
    def update(self, predictions: InferenceBatch) -> None:
        """Collect statistics from the model output of a batch of *normal* validation images.

        Args:
            predictions (InferenceBatch): Raw (not post-processed) model output.
        """
        if predictions.pred_score is not None:
            self._update_min_max(self._image_running, predictions.pred_score)
            self._image_score_samples.append(predictions.pred_score.detach().flatten().float().cpu())
        if predictions.anomaly_map is not None:
            self._update_min_max(self._pixel_running, predictions.anomaly_map)
            pixel_scores = predictions.anomaly_map.detach().flatten().float()
            if self.samples_per_batch is not None and pixel_scores.numel() > self.samples_per_batch:
                indices = torch.randint(pixel_scores.numel(), (self.samples_per_batch,), device=pixel_scores.device)
                pixel_scores = pixel_scores[indices]
            self._pixel_score_samples.append(pixel_scores.cpu())

    @torch.no_grad()
    def compute(self) -> None:
        """Set the thresholds and normalization statistics from the collected data."""
        if self._image_score_samples:
            self.image_min.copy_(self._image_running[0])
            self.image_max.copy_(self._image_running[1])
            image_scores = torch.cat(self._image_score_samples)
            image_threshold = torch.quantile(image_scores, self.image_threshold_percentile / 100.0)
            self._image_threshold.copy_(image_threshold * self.image_threshold_factor)
        if self._pixel_score_samples:
            self.pixel_min.copy_(self._pixel_running[0])
            self.pixel_max.copy_(self._pixel_running[1])
            pixel_scores = torch.cat(self._pixel_score_samples)
            pixel_threshold = _quantile(pixel_scores, self.pixel_threshold_percentile / 100.0)
            self._pixel_threshold.copy_(pixel_threshold * self.pixel_threshold_factor)
        self._reset_running_stats()

    def forward(self, predictions: InferenceBatch) -> InferenceBatch:
        """Normalize scores and anomaly maps and apply the thresholds.

        Args:
            predictions (InferenceBatch): Raw model output.

        Returns:
            InferenceBatch: Normalized ``pred_score`` and ``anomaly_map`` in
                ``[0, 1]``, plus boolean ``pred_label`` and ``pred_mask``. With
                ``closing_radius`` set and a pixel threshold computed,
                ``pred_mask`` comes from :func:`paper_mask` on the raw map.
        """
        pred_score = self._normalize(predictions.pred_score, self.image_min, self.image_max, self.image_threshold)
        anomaly_map = self._normalize(predictions.anomaly_map, self.pixel_min, self.pixel_max, self.pixel_threshold)
        pred_mask = self._apply_threshold(anomaly_map, self.normalized_pixel_threshold)
        if self.closing_radius is not None and anomaly_map is not None and not torch.isnan(self.pixel_threshold):
            pred_mask = self._paper_mask(predictions.anomaly_map)
        return InferenceBatch(
            pred_label=self._apply_threshold(pred_score, self.normalized_image_threshold),
            pred_score=pred_score,
            pred_mask=pred_mask,
            anomaly_map=anomaly_map,
        )

    def _paper_mask(self, anomaly_maps: torch.Tensor) -> torch.Tensor:
        """Apply :func:`paper_mask` to each raw map of a ``(B, H, W)`` batch."""
        threshold = self.pixel_threshold.item()
        masks = [
            paper_mask(
                anomaly_map.detach().float().cpu().numpy(),
                threshold,
                self.closing_radius,
                self.closing_angles,
                self.closing_lower_factor,
            )
            for anomaly_map in anomaly_maps
        ]
        return torch.from_numpy(np.stack(masks)).to(anomaly_maps.device)

    @staticmethod
    def _apply_threshold(preds: torch.Tensor | None, threshold: torch.Tensor) -> torch.Tensor | None:
        if preds is None:
            return preds
        # Keep eager NaN behavior without introducing a data-dependent export guard.
        if not torch.compiler.is_compiling() and torch.isnan(threshold).item():
            return preds
        return preds > threshold

    @staticmethod
    def _normalize(
        preds: torch.Tensor | None,
        norm_min: torch.Tensor,
        norm_max: torch.Tensor,
        threshold: torch.Tensor,
    ) -> torch.Tensor | None:
        if preds is None:
            return preds

        threshold = torch.where(torch.isnan(threshold), (norm_max + norm_min) / 2, threshold)
        value_range = norm_max - norm_min
        zero_range = value_range == 0
        safe_range = torch.where(zero_range, torch.ones_like(value_range), value_range)
        normalized = (((preds - threshold) / safe_range) + 0.5).clamp(min=0, max=1)
        degenerate = torch.where(preds > threshold, 1.0, torch.where(preds < threshold, 0.0, 0.5))
        normalized = torch.where(zero_range, degenerate, normalized)
        has_range = ~torch.isnan(norm_min) & ~torch.isnan(norm_max)
        return torch.where(has_range, normalized, preds)

    @property
    def image_threshold(self) -> torch.Tensor:
        """Raw image-level threshold (falls back to the pixel threshold if unset)."""
        return torch.where(torch.isnan(self._image_threshold), self._pixel_threshold, self._image_threshold)

    @property
    def pixel_threshold(self) -> torch.Tensor:
        """Raw pixel-level threshold (falls back to the image threshold if unset)."""
        return torch.where(torch.isnan(self._pixel_threshold), self._image_threshold, self._pixel_threshold)

    @property
    def normalized_image_threshold(self) -> torch.Tensor:
        """Image threshold on the normalized scale: ``1 - image_sensitivity``."""
        return torch.tensor(1.0) - self.image_sensitivity

    @property
    def normalized_pixel_threshold(self) -> torch.Tensor:
        """Pixel threshold on the normalized scale: ``1 - pixel_sensitivity``."""
        return torch.tensor(1.0) - self.pixel_sensitivity
