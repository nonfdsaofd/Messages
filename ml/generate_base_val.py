#!/usr/bin/env python3
"""Generate a compact, stratified, read-only validation set asset (base_val.jsonl)
for on-device residual classifier drift checking and automatic alpha selection.
"""

import json
import os
import random
import re
import unicodedata
from collections import Counter

BASE_PATH = "ml/datasets/base_dataset.jsonl"
FEEDBACK_PATH = "ml/datasets/sanitized_feedback.jsonl"
OUTPUT_PATH = "app/src/main/assets/base_val.jsonl"
TOTAL_SAMPLES = 1000
SEED = 2026


def normalize_text(text: str) -> str:
    return unicodedata.normalize("NFC", re.sub(r"\s+", " ", text.strip()))


def load_jsonl(path: str):
    if not os.path.exists(path):
        return []
    rows = []
    with open(path, "r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line:
                continue
            obj = json.loads(line)
            txt = str(obj.get("text", "")).strip()
            lbl = int(obj.get("label", -1))
            if txt and lbl in (0, 1, 2):
                rows.append((normalize_text(txt), txt, lbl))
    return rows


def main():
    feedback_keys = {k for k, _, _ in load_jsonl(FEEDBACK_PATH)}

    raw_base = load_jsonl(BASE_PATH)
    label_sets = {}
    for k, _, y in raw_base:
        label_sets.setdefault(k, set()).add(y)

    by_class = {0: [], 1: [], 2: []}
    seen = set()
    for k, txt, y in raw_base:
        if len(label_sets[k]) != 1 or k in seen or k in feedback_keys:
            continue
        seen.add(k)
        by_class[y].append((txt, y))

    total_available = sum(len(v) for v in by_class.values())
    if total_available == 0:
        raise SystemExit("No valid base samples available to build base_val.jsonl")

    rng = random.Random(SEED)
    selected = []
    remaining = TOTAL_SAMPLES
    for c in (0, 1, 2):
        pool = by_class[c]
        rng.shuffle(pool)
        if c < 2:
            take = min(len(pool), max(1, round(TOTAL_SAMPLES * len(pool) / total_available)))
        else:
            take = min(len(pool), remaining)
        selected.extend(pool[:take])
        remaining -= take

    os.makedirs(os.path.dirname(OUTPUT_PATH), exist_ok=True)
    with open(OUTPUT_PATH, "w", encoding="utf-8") as f:
        for txt, y in selected:
            f.write(json.dumps({"text": txt, "label": y}, ensure_ascii=False) + "\n")

    size_kb = os.path.getsize(OUTPUT_PATH) / 1024.0
    print(f"Generated {OUTPUT_PATH}: n={len(selected)}, counts={dict(Counter(y for _, y in selected))}, raw={size_kb:.1f} KB")


if __name__ == "__main__":
    main()
