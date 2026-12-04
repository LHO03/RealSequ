from pathlib import Path
import sys
import unittest

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from ai_service.bio import decode_bio, offsets_for_source, window_tokens


def probabilities(labels, confidence=.9):
    matrix = np.full((len(labels), 11), (1 - confidence) / 10, np.float32)
    for row, label in zip(matrix, labels):
        row[label] = confidence
    return matrix


class BioTests(unittest.TestCase):
    def test_codepoints_emoji_combining_marks_no_normalization(self):
        text = "😀 e\u0301\n sample@example.invalid\u200b"
        start = text.index("sample")
        end = text.index("\u200b")
        result = decode_bio(text, [(start, end)], probabilities([9]))
        self.assertEqual((result[0]["start"], result[0]["end"]), (start, end))
        self.assertEqual(text[start:end], "sample@example.invalid")

    def test_orphan_i_whitespace_join_b_type_o_and_empty_boundaries(self):
        text = "ab cd!ef gh"
        result = decode_bio(text, [(0, 2), (3, 5), (6, 8), (8, 8), (9, 11)],
                            probabilities([10, 10, 10, 10, 7]))
        self.assertEqual([(e["type"], e["start"], e["end"]) for e in result],
                         [("EMAIL", 0, 5), ("EMAIL", 6, 8), ("PHONE", 9, 11)])
        self.assertEqual(len(decode_bio("abcd", [(0, 2), (2, 4)], probabilities([9, 9]))), 2)
        self.assertEqual(len(decode_bio("abcd", [(0, 2), (2, 4)], probabilities([9, 0]))), 1)

    def test_inclusive_threshold_selected_bio_probability_mean(self):
        matrix = probabilities([9, 10], confidence=.75)
        self.assertEqual(len(decode_bio("ab", [(0, 1), (1, 2)], matrix, .75)), 1)
        self.assertEqual(decode_bio("ab", [(0, 1), (1, 2)], matrix, .751), [])

    def test_windows_cover_all_tokens_and_empty_input(self):
        windows = window_tokens(list(range(800)), 1001, 1002)
        self.assertEqual([(a, b) for a, b, _ in windows], [(0, 254), (206, 460), (412, 666), (618, 800)])
        counts = np.zeros(800, np.int32)
        for start, end, sequence in windows:
            self.assertLessEqual(len(sequence), 256)
            counts[start:end] += 1
        self.assertTrue((counts > 0).all())
        self.assertEqual(window_tokens([], 1, 2), [(0, 0, [1, 2])])

    def test_window_probability_merge_decode_is_global(self):
        # An entity straddles a window edge; decoding window outputs separately
        # would split/duplicate it. Merge both probability contributions first.
        text = "a" * 300
        offsets = [(i, i + 1) for i in range(300)]
        labels = [0] * 300
        labels[250:260] = [9] + [10] * 9
        expected = probabilities(labels)
        sums, counts = np.zeros_like(expected), np.zeros(300, np.int32)
        for start, end, _ in window_tokens(list(range(300)), 1, 2):
            sums[start:end] += expected[start:end]
            counts[start:end] += 1
        result = decode_bio(text, offsets, sums / counts[:, None])
        self.assertEqual([(e["start"], e["end"]) for e in result], [(250, 260)])

    def test_invalid_offsets_and_nonfinite_probabilities_rejected(self):
        for offsets in [[(0, 4)], [(2, 3), (0, 1)], [(False, 1)]]:
            with self.assertRaises(ValueError):
                offsets_for_source("abc", offsets)
        with self.assertRaises(ValueError):
            decode_bio("a", [(0, 1)], np.full((1, 11), np.nan))


if __name__ == "__main__":
    unittest.main()
