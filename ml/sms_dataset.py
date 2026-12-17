"""Pure-Python helpers for loading and merging manually labeled SMS data."""

import json
import unicodedata
from collections import defaultdict
from typing import Callable, Iterable


VALID_LABELS = {0, 1, 2}


def normalize_sms_text(text: str) -> str:
    """Use the same whitespace and Unicode normalization as the Android feedback store."""
    return " ".join(unicodedata.normalize("NFC", str(text)).strip().split())


def load_jsonl(path: str, warn: Callable[[str], None] | None = print) -> list[tuple[str, int]]:
    """Load valid feedback rows and skip malformed/unsupported records individually."""
    rows: list[tuple[str, int]] = []
    with open(path, "r", encoding="utf-8") as source:
        for line_number, raw_line in enumerate(source, start=1):
            line = raw_line.strip()
            if not line:
                continue
            try:
                record = json.loads(line)
            except (json.JSONDecodeError, TypeError) as error:
                if warn:
                    warn(f"{path}:{line_number}: skipped malformed JSON ({error})")
                continue
            if not isinstance(record, dict):
                if warn:
                    warn(f"{path}:{line_number}: skipped non-object JSON record")
                continue
            text = str(record.get("text", "")).strip()
            raw_label = record.get("label", -1)
            try:
                label = int(raw_label)
            except (TypeError, ValueError, OverflowError):
                label = -1
            if not text or isinstance(raw_label, bool) or label not in VALID_LABELS:
                if warn:
                    warn(f"{path}:{line_number}: skipped record with empty text or invalid label")
                continue
            rows.append((text, label))
    return rows


def deduplicate_samples(samples: Iterable[tuple[str, int]]) -> tuple[list[tuple[str, int]], int]:
    """Keep one row per normalized text; drop base-dataset texts with conflicting labels."""
    labels_by_text: dict[str, set[int]] = defaultdict(set)
    first_text: dict[str, str] = {}
    for text, label in samples:
        key = normalize_sms_text(text)
        if not key or label not in VALID_LABELS:
            continue
        labels_by_text[key].add(label)
        first_text.setdefault(key, text)
    conflicts = {key for key, labels in labels_by_text.items() if len(labels) > 1}
    deduplicated = [
        (first_text[key], next(iter(labels)))
        for key, labels in labels_by_text.items()
        if len(labels) == 1
    ]
    return deduplicated, len(conflicts)


def collect_feedback_samples(
    feedback_datasets: Iterable[Iterable[tuple[str, int]]],
) -> tuple[list[tuple[str, int]], dict[str, int]]:
    """Deduplicate feedback exports and drop texts with contradictory labels."""
    feedback_by_text: dict[str, tuple[str, int]] = {}
    conflicting_feedback: set[str] = set()

    for dataset in feedback_datasets:
        for text, label in dataset:
            key = normalize_sms_text(text)
            if not key or label not in VALID_LABELS:
                continue
            previous = feedback_by_text.get(key)
            if previous is not None and previous[1] != label:
                conflicting_feedback.add(key)
            elif previous is None:
                feedback_by_text[key] = (text, label)

    for key in conflicting_feedback:
        feedback_by_text.pop(key, None)

    return list(feedback_by_text.values()), {
        "conflicting_feedback": len(conflicting_feedback),
        "accepted_feedback": len(feedback_by_text),
    }


def split_base_excluding_feedback(
    base_samples: Iterable[tuple[str, int]],
    feedback_samples: Iterable[tuple[str, int]],
) -> tuple[list[tuple[str, int]], int]:
    """Remove base rows whose normalized text appears in feedback before splitting validation.

    This ensures human-labeled corrections always enter training and override old base labels
    without leaking into the held-out validation pool.
    """
    feedback_keys = {normalize_sms_text(text) for text, _ in feedback_samples}
    non_overlapping: list[tuple[str, int]] = []
    overridden = 0
    for row in base_samples:
        if normalize_sms_text(row[0]) in feedback_keys:
            overridden += 1
        else:
            non_overlapping.append(row)
    return non_overlapping, overridden


def merge_feedback_samples(
    base_training: list[tuple[str, int]],
    validation: list[tuple[str, int]],
    feedback_datasets: Iterable[Iterable[tuple[str, int]]],
    extra_weight: int = 1,
) -> tuple[list[tuple[str, int]], dict[str, int]]:
    """Apply human labels as authoritative training labels without validation leakage.

    A feedback label replaces any base-training row with the same normalized message body.
    Feedback matching validation data is excluded so the held-out validation set remains clean.
    Conflicting labels across feedback files are excluded rather than training contradictory rows.
    """
    validation_keys = {normalize_sms_text(text) for text, _ in validation}
    collected, collect_stats = collect_feedback_samples(feedback_datasets)
    accepted_feedback: list[tuple[str, int]] = []
    validation_overlap = 0
    for text, label in collected:
        if normalize_sms_text(text) in validation_keys:
            validation_overlap += 1
        else:
            accepted_feedback.append((text, label))

    override_keys = {normalize_sms_text(text) for text, _ in accepted_feedback}
    kept_base = [
        row for row in base_training if normalize_sms_text(row[0]) not in override_keys
    ]
    overridden_base = len(base_training) - len(kept_base)
    weighted_feedback = accepted_feedback * max(1, int(extra_weight))
    return kept_base + weighted_feedback, {
        "validation_overlap": validation_overlap,
        "conflicting_feedback": collect_stats["conflicting_feedback"],
        "overridden_base": overridden_base,
        "accepted_feedback": len(accepted_feedback),
    }
