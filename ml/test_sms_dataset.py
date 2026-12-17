import json
import os
import tempfile
import unittest

from sms_dataset import (
    collect_feedback_samples,
    deduplicate_samples,
    load_jsonl,
    merge_feedback_samples,
    normalize_sms_text,
    split_base_excluding_feedback,
)


class SmsDatasetTest(unittest.TestCase):
    def test_load_jsonl_skips_corrupt_and_invalid_rows(self):
        with tempfile.TemporaryDirectory() as temp_dir:
            path = os.path.join(temp_dir, "feedback.jsonl")
            with open(path, "w", encoding="utf-8") as output:
                output.write(json.dumps({"text": "正常短信", "label": 0}, ensure_ascii=False) + "\n")
                output.write("{broken json\n")
                output.write(json.dumps({"text": "bad label", "label": 8}) + "\n")
                output.write(json.dumps({"text": "垃圾短信", "label": 1}, ensure_ascii=False) + "\n")
            warnings = []
            self.assertEqual(
                [("正常短信", 0), ("垃圾短信", 1)],
                load_jsonl(path, warn=warnings.append),
            )
            self.assertEqual(2, len(warnings))

    def test_normalize_sms_text_uses_unicode_and_whitespace_normalization(self):
        self.assertEqual(normalize_sms_text("cafe\u0301  test"), normalize_sms_text("café\ntest"))

    def test_deduplicate_samples_excludes_contradictory_base_labels(self):
        samples, conflicts = deduplicate_samples([
            ("同一短信", 0),
            (" 同一短信 ", 0),
            ("冲突短信", 0),
            (" 冲突短信 ", 1),
            ("唯一垃圾", 1),
        ])
        self.assertEqual(1, conflicts)
        self.assertEqual([("同一短信", 0), ("唯一垃圾", 1)], samples)

    def test_collect_feedback_samples_deduplicates_and_excludes_conflicts(self):
        feedback, stats = collect_feedback_samples([
            [("互相矛盾", 0), ("重复反馈", 1)],
            [(" 互相矛盾 ", 1), (" 重复反馈 ", 1), ("新样本", 2)],
        ])
        self.assertNotIn(("互相矛盾", 0), feedback)
        self.assertNotIn((" 互相矛盾 ", 1), feedback)
        self.assertEqual(1, stats["conflicting_feedback"])
        self.assertEqual(2, stats["accepted_feedback"])
        self.assertEqual([("重复反馈", 1), ("新样本", 2)], feedback)

    def test_split_base_excluding_feedback_removes_overlaps_before_val_split(self):
        base = [
            ("旧标签是正常", 0),
            ("保留正常样本", 0),
            ("保留垃圾样本", 1),
        ]
        feedback = [(" 旧标签是正常 ", 1), ("新增验证码", 2)]
        remaining, overridden = split_base_excluding_feedback(base, feedback)
        self.assertEqual(1, overridden)
        self.assertEqual([("保留正常样本", 0), ("保留垃圾样本", 1)], remaining)

    def test_feedback_overrides_base_training_but_not_validation(self):
        base_train = [("旧标签是正常", 0), ("保留正常样本", 0)]
        validation = [("验证集样本", 0)]
        feedback = [[
            ("旧标签是正常", 1),
            ("新增验证码", 2),
            ("验证集样本", 1),
        ]]
        merged, stats = merge_feedback_samples(base_train, validation, feedback, extra_weight=2)
        self.assertNotIn(("旧标签是正常", 0), merged)
        self.assertEqual(2, merged.count(("旧标签是正常", 1)))
        self.assertEqual(2, merged.count(("新增验证码", 2)))
        self.assertNotIn(("验证集样本", 1), merged)
        self.assertIn(("保留正常样本", 0), merged)
        self.assertEqual(1, stats["overridden_base"])
        self.assertEqual(1, stats["validation_overlap"])

    def test_conflicting_feedback_across_exports_is_excluded(self):
        merged, stats = merge_feedback_samples(
            [("基础短信", 0)],
            [],
            [[("互相矛盾", 0)], [(" 互相矛盾 ", 1)], [("新样本", 2)]],
            extra_weight=1,
        )
        self.assertNotIn(("互相矛盾", 0), merged)
        self.assertNotIn((" 互相矛盾 ", 1), merged)
        self.assertIn(("新样本", 2), merged)
        self.assertEqual(1, stats["conflicting_feedback"])


if __name__ == "__main__":
    unittest.main()
