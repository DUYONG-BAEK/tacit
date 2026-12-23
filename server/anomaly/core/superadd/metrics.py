# Copyright (C) 2026 Intel Corporation
# SPDX-License-Identifier: Apache-2.0

"""Evaluation metrics used by anomalib for SuperADD.

anomalib's default evaluator for every model computes:

- ``image_AUROC``: ``pred_score`` vs. ``gt_label``
- ``image_F1Score``: ``pred_label`` vs. ``gt_label``
- ``pixel_AUROC``: ``anomaly_map`` vs. ``gt_mask`` (only if masks are given)
- ``pixel_F1Score``: ``pred_mask`` vs. ``gt_mask`` (only if masks are given)

on the *post-processed* predictions. ``AUROC`` is copied from
``anomalib/metrics/auroc.py`` (without the plotting); ``F1Score`` is
``torchmetrics.classification.BinaryF1Score``, as in anomalib.

Added for the paper (arXiv:2605.14808, section 2.2.2):

- ``pixel_AUROC_0.05``: standardized partial area under the pixel ROC curve up
  to a false positive rate of 0.05 (:class:`PartialAUROC`). Computed on the raw
  anomaly maps when they are passed to :meth:`Evaluator.update`.

Added to save memory (``Evaluator(exact_pixel_curves=False)``): the pixel ROC
curves are built from counts per float16 value (:class:`Float16ROC`) instead of
storing every pixel score. Memory stays constant (two arrays of 65,536 counts per
curve) instead of growing with the number of pixels; the price is that scores
equal at float16 precision (about 3 significant digits) count as ties.
"""

import torch
from torchmetrics.classification import BinaryF1Score
from torchmetrics.classification.roc import BinaryROC
from torchmetrics.utilities.compute import auc

from .components import InferenceBatch


class AUROC(BinaryROC):
    """Area under the ROC curve (anomalib's ``_AUROC``)."""

    def compute(self) -> torch.Tensor:
        """First compute ROC curve, then compute area under the curve."""
        fpr, tpr, _thresholds = super().compute()
        return auc(fpr, tpr, reorder=True)

    def update(self, preds: torch.Tensor, target: torch.Tensor) -> None:
        """Update state with flattened predictions and targets."""
        super().update(preds.flatten(), target.flatten())


def standardized_partial_auc(fpr: torch.Tensor, tpr: torch.Tensor, max_fpr: float) -> torch.Tensor:
    """Standardized area under a ROC curve (``fpr`` ascending from 0 to 1) up to ``max_fpr``.

    The curve is cut at ``max_fpr`` with linear interpolation and the partial
    area ``A`` is standardized (McClish correction, as ``sklearn.metrics.
    roc_auc_score(max_fpr=...)``)::

        0.5 * (1 + (A - max_fpr**2 / 2) / (max_fpr - max_fpr**2 / 2))
    """
    stop = int(torch.searchsorted(fpr, torch.tensor(max_fpr, dtype=fpr.dtype, device=fpr.device), right=True))
    # fpr starts at 0 and ends at 1, so 0 < stop < len(fpr) and fpr[stop - 1] <= max_fpr < fpr[stop].
    weight = (max_fpr - fpr[stop - 1]) / (fpr[stop] - fpr[stop - 1])
    tpr_cut = tpr[stop - 1] + weight * (tpr[stop] - tpr[stop - 1])
    x = torch.cat([fpr[:stop], fpr.new_tensor([max_fpr])])
    y = torch.cat([tpr[:stop], tpr_cut.reshape(1)])
    partial_area = torch.trapezoid(y, x)
    min_area = max_fpr**2 / 2  # random detector (diagonal)
    return 0.5 * (1 + (partial_area - min_area) / (max_fpr - min_area))


class PartialAUROC(BinaryROC):
    """Standardized partial area under the ROC curve for ``fpr <= max_fpr``.

    The curve is cut at ``max_fpr`` with linear interpolation and the partial
    area ``A`` is standardized (McClish correction, as ``sklearn.metrics.
    roc_auc_score(max_fpr=...)``)::

        0.5 * (1 + (A - max_fpr**2 / 2) / (max_fpr - max_fpr**2 / 2))

    A perfect detector scores ``1`` and a random one ``0.5``. Scores are used
    as they are (no sigmoid for values outside ``[0, 1]``).

    Args:
        max_fpr (float): Largest false positive rate. Defaults to ``0.05``.
    """

    def __init__(self, max_fpr: float = 0.05) -> None:
        super().__init__()
        self.max_fpr = max_fpr

    def compute(self) -> torch.Tensor:
        """Compute the ROC curve, cut it at ``max_fpr``, integrate and standardize."""
        fpr, tpr, _thresholds = super().compute()
        return standardized_partial_auc(fpr, tpr, self.max_fpr)

    def update(self, preds: torch.Tensor, target: torch.Tensor) -> None:
        """Store flattened scores and targets as they are.

        ``BinaryROC.update`` applies a sigmoid to every batch that has a value
        outside ``[0, 1]``, which raw anomaly maps can have: batches would then
        be on different scales, and large values would saturate into ties.
        """
        self.preds.append(preds.detach().flatten().float())
        self.target.append(target.detach().flatten().long())


NUM_FLOAT16_VALUES = 2**16


def float16_bin(values: torch.Tensor) -> torch.Tensor:
    """Index in ``[0, 65536)`` of each value rounded to float16, increasing with the value.

    Non-negative float16 bit patterns, read as integers, increase with the
    value and negative ones decrease, so both halves are mapped in order.
    """
    bits = values.detach().to(torch.float16).view(torch.int16).long()
    return torch.where(bits >= 0, bits + NUM_FLOAT16_VALUES // 2, -1 - bits)


class Float16ROC:
    """ROC curve of pixel scores rounded to float16, from counts per value.

    Keeps the number of positive and negative pixels for each of the 65,536
    float16 values (on the device of the first batch), so memory does not grow
    with the number of pixels. Scores that are equal after rounding (about 3
    significant digits) are ties. Each distinct value is a threshold, as in
    :class:`~torchmetrics.classification.BinaryROC` without ``thresholds``.
    """

    def __init__(self) -> None:
        self.positives: torch.Tensor | None = None
        self.negatives: torch.Tensor | None = None

    def update(self, preds: torch.Tensor, target: torch.Tensor) -> None:
        """Count a batch of scores and ``0``/``1`` targets of the same shape."""
        bins = float16_bin(preds.flatten())
        target = target.flatten().to(bins.device).bool()
        if self.positives is None:
            self.positives = torch.zeros(NUM_FLOAT16_VALUES, dtype=torch.long, device=bins.device)
            self.negatives = torch.zeros_like(self.positives)
        self.positives += torch.bincount(bins[target], minlength=NUM_FLOAT16_VALUES)
        self.negatives += torch.bincount(bins[~target], minlength=NUM_FLOAT16_VALUES)

    def curve(self) -> tuple[torch.Tensor, torch.Tensor]:
        """Return ``(fpr, tpr)`` from ``(0, 0)`` to ``(1, 1)`` as float64 on the CPU."""
        used = (self.positives + self.negatives) > 0
        # Thresholds from the highest value down: cumulative counts above each one.
        tps = self.positives[used].flip(0).cumsum(0).cpu().double()
        fps = self.negatives[used].flip(0).cumsum(0).cpu().double()
        zero = tps.new_zeros(1)
        fpr = torch.cat([zero, fps / fps[-1].clamp(min=1)])
        tpr = torch.cat([zero, tps / tps[-1].clamp(min=1)])
        return fpr, tpr

    def auroc(self) -> torch.Tensor:
        """Area under the whole curve."""
        fpr, tpr = self.curve()
        return torch.trapezoid(tpr, fpr)

    def partial_auroc(self, max_fpr: float) -> torch.Tensor:
        """Standardized area up to ``max_fpr`` (see :func:`standardized_partial_auc`)."""
        fpr, tpr = self.curve()
        return standardized_partial_auc(fpr, tpr, max_fpr)


class Evaluator:
    """anomalib's default image- and pixel-level AUROC and F1 metrics, plus the paper's ``pixel_AUROC_0.05``.

    Example:
        >>> evaluator = Evaluator()
        >>> for images, gt_labels, gt_masks in test_batches:
        ...     evaluator.update(post_processor(model(images)), gt_labels, gt_masks)
        >>> evaluator.compute()
        {'image_AUROC': ..., 'image_F1Score': ..., 'pixel_AUROC': ..., 'pixel_F1Score': ..., 'pixel_AUROC_0.05': ...}

    Args:
        exact_pixel_curves (bool): Store every pixel score for the pixel ROC
            curves (anomalib). ``False`` counts the scores per float16 value
            (:class:`Float16ROC`): constant memory, scores equal at float16
            precision become ties. Defaults to ``True``.
    """

    def __init__(self, exact_pixel_curves: bool = True) -> None:
        self.image_auroc = AUROC()
        self.image_f1 = BinaryF1Score()
        self.pixel_f1 = BinaryF1Score()
        self.exact_pixel_curves = exact_pixel_curves
        if exact_pixel_curves:
            self.pixel_auroc = AUROC()
            self.pixel_auroc_005 = PartialAUROC(max_fpr=0.05)
        else:
            self.pixel_auroc = Float16ROC()
            self.pixel_auroc_005 = Float16ROC()
        self._has_masks = False

    def update(
        self,
        predictions: InferenceBatch,
        gt_label: torch.Tensor,
        gt_mask: torch.Tensor | None = None,
        raw_anomaly_map: torch.Tensor | None = None,
    ) -> None:
        """Add one batch.

        Args:
            predictions: Output of :class:`~superadd.post_processor.SuperADDPostProcessor`.
            gt_label: ``(B,)`` ground-truth labels, ``1`` = anomalous.
            gt_mask: Optional ``(B, H, W)`` ground-truth masks at the anomaly map size.
            raw_anomaly_map: Optional ``(B, H, W)`` raw model anomaly maps for
                ``pixel_AUROC_0.05``. Without it the normalized maps are used,
                whose clipping to ``[0, 1]`` creates ties.
        """
        gt_label = gt_label.int().cpu()
        self.image_auroc.update(predictions.pred_score.cpu(), gt_label)
        self.image_f1.update(predictions.pred_label.int().cpu(), gt_label)
        if gt_mask is not None:
            pixel_scores = predictions.anomaly_map if raw_anomaly_map is None else raw_anomaly_map
            if not self.exact_pixel_curves:  # counted on the device of the maps
                self.pixel_auroc.update(predictions.anomaly_map, gt_mask)
                self.pixel_auroc_005.update(pixel_scores, gt_mask)
            gt_mask = gt_mask.int().cpu()
            if self.exact_pixel_curves:
                self.pixel_auroc.update(predictions.anomaly_map.cpu(), gt_mask)
                self.pixel_auroc_005.update(pixel_scores.float().cpu(), gt_mask)
            self.pixel_f1.update(predictions.pred_mask.int().cpu().flatten(), gt_mask.flatten())
            self._has_masks = True

    def compute(self) -> dict[str, float]:
        """Return the metric values."""
        results = {
            "image_AUROC": self.image_auroc.compute().item(),
            "image_F1Score": self.image_f1.compute().item(),
        }
        if self._has_masks:
            if self.exact_pixel_curves:
                pixel_auroc, pixel_auroc_005 = self.pixel_auroc.compute(), self.pixel_auroc_005.compute()
            else:
                pixel_auroc, pixel_auroc_005 = self.pixel_auroc.auroc(), self.pixel_auroc_005.partial_auroc(0.05)
            results["pixel_AUROC"] = pixel_auroc.item()
            results["pixel_F1Score"] = self.pixel_f1.compute().item()
            results["pixel_AUROC_0.05"] = pixel_auroc_005.item()
        return results
