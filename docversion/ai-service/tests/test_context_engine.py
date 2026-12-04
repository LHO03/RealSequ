import hashlib
import http.client
import json
from pathlib import Path
import sys
import tempfile
import threading
from types import SimpleNamespace
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from ai_service.context_engine import LABELS, ContextEngine, _decode, _windows, inspect_artifact
from ai_service.contract import CONTEXT_TYPES, ContractError, completed
from ai_service.http_server import AnalysisServer, ServiceState


def row(label, probability):
    values = [0.0] * len(LABELS)
    values[label] = probability
    values[0 if label else 1] = 1.0 - probability
    return values


class ContextContractTests(unittest.TestCase):
    def test_unicode_offsets_and_actual_selected_probabilities(self):
        findings = _decode("😀가나", [(1, 2), (2, 3)],
                           [row(1, .8), row(2, .7)])
        self.assertEqual(len(findings), 1)
        self.assertEqual((findings[0]["type"], findings[0]["start"], findings[0]["end"]),
                         ("NAME", 1, 3))
        self.assertAlmostEqual(findings[0]["confidence"], .75)
        self.assertEqual(_decode("가", [(0, 1)], [row(1, .51)])[0]["confidence"], .51)

    def test_model_specific_finding_types(self):
        request = dict(text="😀가나", requestId="one", textSha256="0" * 64)
        finding = dict(type="NAME", start=1, end=3, confidence=.75)
        with self.assertRaises(ValueError):
            completed(request, {}, [finding], 1)
        result = completed(request, {}, [finding], 1, CONTEXT_TYPES)
        self.assertEqual(result["findings"], [finding])
        self.assertTrue(result["coverage"]["complete"])

    def test_saved_best_metadata_and_sha_are_checked(self):
        with tempfile.TemporaryDirectory() as temp:
            folder = Path(temp)
            tokenizer = folder / "tokenizer"
            tokenizer.mkdir()
            (folder / "model.safetensors").write_bytes(b"fixture weights")
            sha = hashlib.sha256(b"fixture weights").hexdigest()
            config = dict(model_type="bert", architectures=["BertForTokenClassification"],
                          id2label={str(i): name for i, name in enumerate(LABELS)},
                          label2id={name: i for i, name in enumerate(LABELS)},
                          dtype="float32", max_position_embeddings=512)
            meta = dict(model_key="mbert", model_id="google-bert/bert-base-multilingual-cased",
                        revision="a" * 40, labels=list(LABELS), trial=dict(max_length=512))
            adapter = dict(key="mbert", model_id=meta["model_id"], revision=meta["revision"],
                           special_token_layout="CLS-X-SEP", token_type_ids="all_zero",
                           offset_backend="checkpoint_fast_tokenizer")
            for path, value in ((folder / "config.json", config),
                                (folder / "training_metadata.json", meta),
                                (tokenizer / "adapter.json", adapter)):
                path.write_text(json.dumps(value), encoding="utf-8")
            for name in ("special_tokens_map.json", "tokenizer_config.json", "tokenizer.json"):
                (tokenizer / name).write_text("{}", encoding="utf-8")
            self.assertEqual(inspect_artifact(folder, sha)["checkpoint_sha"], sha)
            with self.assertRaisesRegex(ValueError, "SHA-256"):
                inspect_artifact(folder, "0" * 64)
            config["id2label"]["1"] = "B-SSN"
            (folder / "config.json").write_text(json.dumps(config), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "13-label"):
                inspect_artifact(folder, sha)

    def test_windows_cover_every_token_and_fail_before_truncation_at_cap(self):
        ids = list(range(957))
        windows = _windows(ids, 1000, 1001, max_length=512, overlap=64)
        self.assertEqual([(a, b) for a, b, _ in windows],
                         [(0, 510), (446, 956), (892, 957)])
        self.assertTrue(all(len(sequence) <= 512 for _, _, sequence in windows))
        covered = set()
        for start, stop, sequence in windows:
            self.assertEqual(sequence, [1000] + ids[start:stop] + [1001])
            covered.update(range(start, stop))
        self.assertEqual(covered, set(range(len(ids))))
        self.assertEqual(_windows([], 1000, 1001), [(0, 0, [1000, 1001])])
        with self.assertRaises(ContractError) as error:
            _windows(ids, 1000, 1001, max_windows=2)
        self.assertEqual((error.exception.code, error.exception.http_status),
                         ("MODEL_INPUT_TOO_LONG", 413))

    def test_boundary_entity_is_decoded_once_after_overlapping_windows(self):
        try:
            import torch
        except ImportError:
            self.skipTest("PyTorch is not installed")

        class Tokenizer:
            pad_token_id = 0

            def __call__(self, text, **kwargs):
                return dict(input_ids=[ord(ch) for ch in text],
                            offset_mapping=[(i, i + 1) for i in range(len(text))])

        class FakeModel:
            calls = 0

            def __call__(self, input_ids, **kwargs):
                self.calls += 1
                logits = torch.zeros((*input_ids.shape, len(LABELS)))
                logits[:, :, 0] = 5.0
                for token, label in ((ord("X"), 1), (ord("Y"), 2)):
                    positions = input_ids == token
                    logits[:, :, 0][positions] = 0.0
                    logits[:, :, label][positions] = 10.0
                return SimpleNamespace(logits=logits)

        engine = ContextEngine.__new__(ContextEngine)
        engine.key, engine.max_length, engine.batch_windows = "mbert", 512, 2
        engine.cls, engine.sep = 1000, 1001
        engine.tokenizer, engine.model = Tokenizer(), FakeModel()
        engine.device = torch.device("cpu")
        text = "a" * 508 + "XY" + "a" * 10
        findings, windows = engine.analyze(text)
        self.assertEqual(windows, 2)
        self.assertEqual(engine.model.calls, 1)
        self.assertEqual(len(findings), 1)
        self.assertEqual((findings[0]["type"], findings[0]["start"], findings[0]["end"]),
                         ("NAME", 508, 510))
        self.assertGreater(findings[0]["confidence"], .99)
        self.assertIs(type(findings[0]["confidence"]), float)
        result = completed(dict(text=text, requestId="one", textSha256="0" * 64),
                           {}, findings, windows, CONTEXT_TYPES)
        self.assertTrue(result["coverage"]["complete"])
        self.assertEqual(result["coverage"]["windows"], 2)
        json.dumps(result, allow_nan=False)

    def test_uncovered_source_character_fails_before_model_forward(self):
        try:
            import torch
        except ImportError:
            self.skipTest("PyTorch is not installed")

        class DroppingTokenizer:
            def __call__(self, text, **kwargs):
                return dict(input_ids=[1] * (len(text) - 1),
                            offset_mapping=[(i, i + 1) for i in range(len(text) - 1)])

        engine = ContextEngine.__new__(ContextEngine)
        engine.key = "mbert"
        engine.tokenizer = DroppingTokenizer()
        with self.assertRaises(ContractError) as error:
            engine.analyze("가나다")
        self.assertEqual((error.exception.code, error.exception.http_status),
                         ("TOKENIZATION_INCOMPLETE", 422))

    def test_starting_context_does_not_report_kf_identity(self):
        from ai_service.context_engine import pending_metadata
        state = ServiceState(pending_metadata=pending_metadata())
        self.assertEqual(state.status, "STARTING")
        self.assertEqual(state.model_metadata()["modelId"], "context-pii-v2")
        self.assertEqual(state.model_metadata()["threshold"], 0.0)

    def test_context_http_success_and_long_input_failure(self):
        class FakeContext:
            types = CONTEXT_TYPES
            metadata = dict(modelId="test-context", revision="a" * 40,
                            checkpointSha256="b" * 64, threshold=0.0,
                            tokenizerVersion="test")

            def analyze(self, text):
                if len(text) > 2:
                    raise ContractError("MODEL_INPUT_TOO_LONG", "No text was truncated.", 413)
                return [dict(type="NAME", start=0, end=len(text), confidence=.75)], 1

        server = AnalysisServer(("127.0.0.1", 0), ServiceState(FakeContext()))
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            for text, expected_status in (("가나", 200), ("가나다", 413)):
                payload = dict(schemaVersion="1", requestId="one", contentId="one",
                               textSha256=hashlib.sha256(text.encode()).hexdigest(),
                               text=text, scope="FULL")
                connection = http.client.HTTPConnection("127.0.0.1", server.server_port, timeout=5)
                connection.request("POST", "/v1/analyze", body=json.dumps(payload).encode(),
                                   headers={"Content-Type": "application/json"})
                response = connection.getresponse()
                raw = response.read()
                self.assertEqual(response.status, expected_status)
                connection.close()
                self.assertNotIn(text.encode(), raw)
                result = json.loads(raw)
                if expected_status == 200:
                    self.assertEqual(result["findings"][0]["type"], "NAME")
                    self.assertEqual(result["model"]["threshold"], 0.0)
                else:
                    self.assertEqual(result["error"]["code"], "MODEL_INPUT_TOO_LONG")
                    self.assertFalse(result["coverage"]["complete"])
                    self.assertEqual(result["coverage"]["processedCharacters"], 0)
        finally:
            server.shutdown()
            server.server_close()
            thread.join(3)


if __name__ == "__main__":
    unittest.main()
