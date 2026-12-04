import hashlib
import http.client
import json
from pathlib import Path
import sys
import threading
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from ai_service.contract import ContractError, completed, validate_request
from ai_service.engine import metadata
from ai_service.http_server import AnalysisServer, ServiceState


def request(text="입력 😀\n메일: sample@example.invalid", **changes):
    value = dict(schemaVersion="1", requestId="request-1", contentId="content-1", scope="FULL",
                 text=text, textSha256=hashlib.sha256(text.encode("utf-8") if isinstance(text, str) else b"").hexdigest())
    value.update(changes)
    return value


class FakeEngine:
    metadata = metadata(tokenizer_version="test-only")

    def analyze(self, text):
        start = text.find("sample@example.invalid")
        return ([dict(type="EMAIL", start=start, end=start + len("sample@example.invalid"), confidence=.9)]
                if start >= 0 else []), 1


class ContractTests(unittest.TestCase):
    def test_loader_status_transitions_and_failure(self):
        state = ServiceState()
        self.assertEqual(state.status, "STARTING")
        state.load(FakeEngine)
        self.assertEqual(state.status, "UP")
        def fail():
            raise RuntimeError("private model path")
        state = ServiceState()
        state.load(fail)
        self.assertEqual(state.status, "DOWN")
        self.assertIsNone(state.engine)

    def test_hash_unicode_lf_nfd_and_zwsp_preserved(self):
        value = request("😀한글\nCafe\u0301\u00a0x\u200by\u2028z")
        self.assertIs(validate_request(value), value)
        value["text"] = value["text"].replace("\n", "\r\n")
        with self.assertRaises(ContractError) as error:
            validate_request(value)
        self.assertEqual(error.exception.code, "HASH_MISMATCH")

    def test_max_characters_are_codepoints_not_utf16(self):
        validate_request(request("😀" * 50_000))
        with self.assertRaises(ContractError) as error:
            validate_request(request("😀" * 50_001))
        self.assertEqual((error.exception.code, error.exception.http_status), ("TEXT_TOO_LONG", 413))

    def test_bad_contracts_and_unpaired_surrogate(self):
        cases = [[], {}, request(schemaVersion="2"), request(scope="OTHER"),
                 request(requestId=""), request(textSha256="A" * 64), request(extra=True),
                 request(text=3)]
        for value in cases:
            with self.subTest(value_type=type(value).__name__), self.assertRaises(ContractError):
                validate_request(value)
        value = request()
        value["text"] = "\ud800"
        with self.assertRaises(ContractError) as error:
            validate_request(value)
        self.assertEqual(error.exception.code, "INVALID_UNICODE")

    def test_offsets_and_exact_duplicate_policy(self):
        value = request("😀ABC")
        findings = [dict(type="EMAIL", start=1, end=4, confidence=.9)] * 2
        findings += [dict(type="PHONE", start=1, end=4, confidence=.8)]
        result = completed(value, {}, findings, 1)
        self.assertEqual(len(result["findings"]), 2)
        self.assertNotIn("text", result)
        self.assertNotIn("text", result["findings"][0])
        self.assertEqual(result["findings"][0]["start"], 1)
        self.assertEqual(result["coverage"]["processedCharacters"], 4)
        for bad in [dict(type="EMAIL", start=1, end=5, confidence=.9),
                    dict(type="EMAIL", start=1, end=4, confidence=float("nan")),
                    dict(type="EMAIL", start=True, end=4, confidence=.9)]:
            with self.assertRaises(ValueError):
                completed(value, {}, [bad], 1)

    def test_delta_complete_is_supplied_input_coverage(self):
        value = request(scope="DELTA")
        result = completed(value, {}, [], 1)
        self.assertTrue(result["coverage"]["complete"])
        self.assertEqual(result["coverage"]["processedCharacters"], len(value["text"]))


class HttpTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.state = ServiceState(FakeEngine())
        cls.server = AnalysisServer(("127.0.0.1", 0), cls.state)
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()
        cls.thread.join(3)

    def call(self, value=None, raw=None, method="POST", path="/v1/analyze", content_type="application/json"):
        connection = http.client.HTTPConnection("127.0.0.1", self.server.server_port, timeout=5)
        body = raw if raw is not None else json.dumps(value, ensure_ascii=True).encode("utf-8")
        connection.request(method, path, body=body if method == "POST" else None,
                           headers={"Content-Type": content_type})
        response = connection.getresponse()
        status, payload = response.status, response.read()
        connection.close()
        return status, payload

    def test_complete_no_raw_text_or_finding_value(self):
        code, raw = self.call(request())
        result = json.loads(raw)
        self.assertEqual((code, result["status"]), (200, "COMPLETED"))
        self.assertNotIn(b"sample@example.invalid", raw)
        self.assertEqual(set(result["findings"][0]), {"type", "start", "end", "confidence"})
        self.assertEqual(result["coordinateSystem"], "UNICODE_CODE_POINT")
        self.assertTrue(result["coverage"]["complete"])

    def test_error_codes(self):
        cases = [(request(textSha256="0" * 64), 400, "HASH_MISMATCH"),
                 (request("x" * 50_001), 413, "TEXT_TOO_LONG"),
                 ([], 400, "INVALID_REQUEST")]
        for value, status, code in cases:
            with self.subTest(code=code):
                actual, raw = self.call(value)
                result = json.loads(raw)
                self.assertEqual((actual, result["error"]["code"]), (status, code))
                self.assertFalse(result["coverage"]["complete"])
                self.assertEqual(result["findings"], [])
        for raw in [b"{", b' {"schemaVersion":"1","schemaVersion":"1"}', b"NaN", b"\xff"]:
            self.assertEqual(self.call(raw=raw)[0], 400)
        self.assertEqual(self.call(request(), content_type="text/plain")[0], 415)
        # Reject a declared oversized body before accepting it. Sending an
        # unread MiB concurrently with a close can reset Windows TCP sockets.
        connection = http.client.HTTPConnection("127.0.0.1", self.server.server_port, timeout=5)
        connection.putrequest("POST", "/v1/analyze")
        connection.putheader("Content-Type", "application/json")
        connection.putheader("Content-Length", "1048577")
        connection.endheaders()
        response = connection.getresponse()
        self.assertEqual(response.status, 413)
        response.read()
        connection.close()

    def test_busy_is_fail_closed(self):
        self.state.inference_lock.acquire()
        try:
            code, raw = self.call(request())
        finally:
            self.state.inference_lock.release()
        self.assertEqual((code, json.loads(raw)["error"]["code"]), (503, "BUSY"))

    def test_unavailable_and_internal_error_do_not_echo_exception(self):
        original = self.state.engine
        try:
            self.state.status = "STARTING"
            self.assertEqual(self.call(request())[0], 503)
            class Broken(FakeEngine):
                def analyze(self, text):
                    raise RuntimeError("SECRET-RAW-TEXT")
            self.state.engine, self.state.status = Broken(), "UP"
            code, raw = self.call(request())
            self.assertEqual(code, 500)
            self.assertNotIn(b"SECRET", raw)
            self.assertEqual(json.loads(raw)["error"]["code"], "INFERENCE_FAILED")
        finally:
            self.state.engine, self.state.status = original, "UP"

    def test_health_and_independent_html(self):
        code, raw = self.call(method="GET", path="/health")
        self.assertEqual((code, json.loads(raw)["status"]), (200, "UP"))
        self.assertEqual(set(json.loads(raw)), {"status", "model"})
        self.assertEqual(self.call(method="GET", path="/")[0], 200)
        self.assertEqual(self.call(method="GET", path="/app.js")[0], 200)
        self.assertEqual(self.call(method="GET", path="/style.css")[0], 200)
        self.assertEqual(self.call(method="GET", path="/missing")[0], 404)


if __name__ == "__main__":
    unittest.main()
