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


class PartialAUROC(BinaryROC):
    """Standardized partial area under the ROC curve for ``fpr <= max_fpr``.

    The curve is cut at ``max_fpr`` with linear interpolation and the partial
    area ``A`` is standardized (McClish correction, as ``sklearn.metrics.
    roc_auc_score(max_fpr=...)``)::

        0.5 * (1 + (A - max_fpr**2 / 2) / (max_fpr - max_fpr**2 / 2))

    A perfect detector scores ``1`` and a random one ``0.5``.

    Args:
        max_fpr (float): Largest false positive rate. Defaults to ``0.05``.
    """

    def __init__(self, max_fpr: float = 0.05) -> None:
        super().__init__()
        self.max_fpr = max_fpr

    def compute(self) -> torch.Tensor:
        """Compute the ROC curve, cut it at ``max_fpr``, integrate and standardize."""
        fpr, tpr, _thresholds = super().compute()
        stop = int(torch.searchsorted(fpr, torch.tensor(self.max_fpr, dtype=fpr.dtype), right=True))
        # fpr starts at 0 and ends at 1, so 0 < stop < len(fpr) and fpr[stop - 1] <= max_fpr < fpr[stop].
        weight = (self.max_fpr - fpr[stop - 1]) / (fpr[stop] - fpr[stop - 1])
        tpr_cut = tpr[stop - 1] + weight * (tpr[stop] - tpr[stop - 1])
        x = torch.cat([fpr[:stop], fpr.new_tensor([self.max_fpr])])
        y = torch.cat([tpr[:stop], tpr_cut.reshape(1)])
        partial_area = torch.trapezoid(y, x)
        min_area = self.max_fpr**2 / 2  # random detector (diagonal)
        return 0.5 * (1 + (partial_area - min_area) / (self.max_fpr - min_area))

    def update(self, preds: torch.Tensor, target: torch.Tensor) -> None:
        """Update state with flattened predictions and targets."""
        super().update(preds.flatten(), target.flatten())


class Evaluator:
    """anomalib's default image- and pixel-level AUROC and F1 metrics, plus the paper's ``pixel_AUROC_0.05``.

    Example:
        >>> evaluator = Evaluator()
        >>> for images, gt_labels, gt_masks in test_batches:
        ...     evaluator.update(post_processor(model(images)), gt_labels, gt_masks)
        >>> evaluator.compute()
        {'image_AUROC': ..., 'image_F1Score': ..., 'pixel_AUROC': ..., 'pixel_F1Score': ..., 'pixel_AUROC_0.05': ...}
    """

    def __init__(self) -> None:
        self.image_auroc = AUROC()
        self.image_f1 = BinaryF1Score()
        self.pixel_auroc = AUROC()
        self.pixel_f1 = BinaryF1Score()
        self.pixel_auroc_005 = PartialAUROC(max_fpr=0.05)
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
            gt_mask = gt_mask.int().cpu()
            self.pixel_auroc.update(predictions.anomaly_map.cpu(), gt_mask)
            self.pixel_f1.update(predictions.pred_mask.int().cpu().flatten(), gt_mask.flatten())
            pixel_scores = predictions.anomaly_map if raw_anomaly_map is None else raw_anomaly_map
            self.pixel_auroc_005.update(pixel_scores.float().cpu(), gt_mask)
            self._has_masks = True

    def compute(self) -> dict[str, float]:
        """Return the metric values."""
        results = {
            "image_AUROC": self.image_auroc.compute().item(),
            "image_F1Score": self.image_f1.compute().item(),
        }
        if self._has_masks:
            results["pixel_AUROC"] = self.pixel_auroc.compute().item()
            results["pixel_F1Score"] = self.pixel_f1.compute().item()
            results["pixel_AUROC_0.05"] = self.pixel_auroc_005.compute().item()
        return results
